//! Agent turn orchestration for the console (`/control/sessions`).
//!
//! Desktop session turns run on the `bicycle-llm` [`Agent`] loop (plain-chat or
//! tool-envelope mode according to the session's `AgentProfile`) backed by an
//! HTTP [`RouterProvider`] targeting the local Router `/v1` API. This gives PC
//! conversations the small-model context stack (watermark compaction, evidence
//! cards, gated recall and provenance-preserving digests) while keeping native
//! streaming, placement reporting, single-flight locking and SQLite persistence
//! intact.

use std::{collections::HashMap, sync::Arc};
use std::{
    hash::{Hash, Hasher},
    time::Instant,
};

use bicycle_llm::{
    Agent, AgentEvent, AgentOptions, ContextBudget, NoTools, agent::store::AgentStore,
};
use bicycle_protocol::{openai, v1::ErrorCode};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::{
    config::AgentConfig,
    provider::{MainCallStats, RouterProvider, SamplingOverrides},
    store::{MessageMeta, MessageStatus, SessionError, SessionStore, StoredMessage},
};

/// Dependencies for orchestrating one conversation turn.
#[derive(Clone)]
pub struct ConversationContext {
    pub config: Arc<AgentConfig>,
    pub sessions: Arc<SessionStore>,
    pub runtimes: SessionRuntimes,
}

/// Body of `POST /control/sessions/{id}/messages`.
#[derive(Debug, Clone, Deserialize)]
pub struct SendMessageBody {
    pub content: String,
    /// Overrides the session's model for this turn (and stores it).
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub max_tokens: Option<u32>,
    #[serde(default)]
    pub temperature: Option<f32>,
    #[serde(default)]
    pub top_p: Option<f32>,
    #[serde(default)]
    pub top_k: Option<u32>,
    #[serde(default)]
    pub repeat_penalty: Option<f32>,
    #[serde(default)]
    pub seed: Option<u64>,
}

/// One persisted tool step on an assistant message. `ok = None` only appears
/// while a turn is in flight; stored traces always carry the final outcome.
#[derive(Debug, Clone, Serialize)]
pub struct ToolTraceEntry {
    pub name: String,
    pub arguments: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ok: Option<bool>,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub output: String,
}

/// Step name used in the trace for model-call retry records (not a tool).
const RETRY_STEP_NAME: &str = "自动重试";
/// Step name used in the trace when verification failure escalates SLM -> LLM.
const ESCALATION_STEP_NAME: &str = "模型升级";

/// Update the running tool trace and map an agent event to a stream frame.
fn map_agent_event(
    event: AgentEvent,
    emitted: &mut String,
    tool_trace: &mut Vec<ToolTraceEntry>,
) -> Option<SessionEvent> {
    match event {
        AgentEvent::TokenDelta { text } => {
            emitted.push_str(&text);
            Some(SessionEvent::Token { text })
        }
        AgentEvent::ToolStarted { name, arguments } => {
            tool_trace.push(ToolTraceEntry {
                name: name.clone(),
                arguments: arguments.clone(),
                ok: None,
                output: String::new(),
            });
            Some(SessionEvent::ToolCall { name, arguments })
        }
        AgentEvent::ToolFinished { name, ok, output } => {
            if let Some(entry) = tool_trace
                .iter_mut()
                .rev()
                .find(|entry| entry.ok.is_none() && entry.name == name)
            {
                entry.ok = Some(ok);
                entry.output = output.clone();
            }
            Some(SessionEvent::ToolResult { name, ok, output })
        }
        AgentEvent::Escalating {
            from_model,
            to_model,
            reason,
        } => {
            let arguments = serde_json::json!({
                "from_model": from_model,
                "to_model": to_model,
            });
            tool_trace.push(ToolTraceEntry {
                name: ESCALATION_STEP_NAME.to_owned(),
                arguments: arguments.clone(),
                ok: Some(true),
                output: reason.clone(),
            });
            Some(SessionEvent::Escalating {
                from_model,
                to_model,
                reason,
            })
        }
        AgentEvent::Retrying {
            retry,
            max_retries,
            delay_ms,
            reason,
        } => {
            tool_trace.push(ToolTraceEntry {
                name: RETRY_STEP_NAME.to_owned(),
                arguments: serde_json::json!({
                    "retry": retry,
                    "max_retries": max_retries,
                    "delay_ms": delay_ms,
                }),
                ok: Some(true),
                output: reason.clone(),
            });
            Some(SessionEvent::Retrying {
                retry,
                max_retries,
                delay_ms,
                reason,
            })
        }
        _ => None,
    }
}

fn tool_trace_json(trace: &[ToolTraceEntry]) -> Option<String> {
    if trace.is_empty() {
        None
    } else {
        serde_json::to_string(trace).ok()
    }
}

/// One frame of the native session stream (`data: {...}`).
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum SessionEvent {
    Started {
        request_id: String,
        device_id: String,
        model_id: String,
        prompt_tokens: u32,
        kv_reused: bool,
    },
    Token {
        text: String,
    },
    ToolCall {
        name: String,
        arguments: Value,
    },
    ToolResult {
        name: String,
        ok: bool,
        output: String,
    },
    Retrying {
        retry: usize,
        max_retries: usize,
        delay_ms: u64,
        reason: String,
    },
    Escalating {
        from_model: String,
        to_model: String,
        reason: String,
    },
    Finished {
        prompt_tokens: u32,
        completion_tokens: u32,
        finish_reason: String,
    },
    Error {
        code: i32,
        message: String,
    },
    Saved {
        user_message_id: Option<i64>,
        assistant_message_id: Option<i64>,
    },
}

/// Why a console message turn could not start.
#[derive(Debug, thiserror::Error)]
pub enum SendMessageError {
    #[error("content is required")]
    EmptyContent,
    #[error("model_id is required")]
    ModelRequired,
    #[error("session {0:?} not found")]
    SessionNotFound(String),
    #[error("another request is already running for this session")]
    SessionBusy,
    #[error(transparent)]
    Store(#[from] SessionError),
    #[error("workspace error: {0}")]
    Workspace(String),
}

/// Persists the user message and assistant reply of one console turn through
/// the Agent's own `agent.db` store.
struct TurnRecorder {
    sessions: Arc<SessionStore>,
    session_id: String,
    model: String,
    device_id: String,
    user_text: Option<String>,
    user_saved: bool,
    assistant_saved: bool,
    user_id: Option<i64>,
    assistant_id: Option<i64>,
    tool_trace: Option<String>,
}

impl TurnRecorder {
    fn new(
        sessions: Arc<SessionStore>,
        session_id: String,
        model: String,
        device_id: String,
        user_text: Option<String>,
    ) -> Self {
        Self {
            sessions,
            session_id,
            model,
            device_id,
            user_text,
            user_saved: false,
            assistant_saved: false,
            user_id: None,
            assistant_id: None,
            tool_trace: None,
        }
    }

    fn set_device(&mut self, device_id: &str) {
        self.device_id = device_id.to_owned();
    }

    fn set_tool_trace(&mut self, trace: Option<String>) {
        self.tool_trace = trace;
    }

    async fn begin(&mut self) -> Option<i64> {
        if self.user_saved {
            return self.user_id;
        }
        self.user_saved = true;
        let user_text = self.user_text.clone()?;
        let meta = MessageMeta {
            model_id: Some(self.model.clone()),
            device_id: Some(self.device_id.clone()),
            ..MessageMeta::default()
        };
        let result = match self
            .sessions
            .ensure(&self.session_id, &self.model, &user_text)
            .await
        {
            Ok(()) => {
                self.sessions
                    .append_with(
                        &self.session_id,
                        "user",
                        &user_text,
                        MessageStatus::Complete,
                        &meta,
                    )
                    .await
            }
            Err(err) => Err(err),
        };
        match result {
            Ok(id) => self.user_id = id,
            Err(err) => tracing::warn!(%err, "failed to persist the user message"),
        }
        self.user_id
    }

    async fn finish(
        &mut self,
        text: &str,
        status: MessageStatus,
        finish_reason: &str,
        usage: Option<openai::Usage>,
        error: Option<&str>,
    ) -> Option<i64> {
        self.begin().await;
        if self.assistant_saved {
            return self.assistant_id;
        }
        if text.is_empty() && error.is_none() && self.tool_trace.is_none() {
            return None;
        }
        self.assistant_saved = true;
        let meta = MessageMeta {
            model_id: Some(self.model.clone()),
            device_id: Some(self.device_id.clone()),
            prompt_tokens: usage.as_ref().map(|u| u.prompt_tokens),
            completion_tokens: usage.as_ref().map(|u| u.completion_tokens),
            finish_reason: Some(finish_reason.to_owned()),
            error: error.map(str::to_owned),
            tool_trace: self.tool_trace.clone(),
        };
        match self
            .sessions
            .append_with(&self.session_id, "assistant", text, status, &meta)
            .await
        {
            Ok(id) => self.assistant_id = id,
            Err(err) => tracing::warn!(%err, "failed to persist the assistant reply"),
        }
        self.assistant_id
    }
}

/// Validate and start a turn, returning the domain event stream.
///
/// The spawned task holds the session single-flight guard until the turn
/// finishes and persists user/assistant messages via [`TurnRecorder`].
/// Dropping the returned SSE receiver (client disconnect / network drop) does
/// NOT cancel the turn: the agent runs to completion and persists the full
/// reply so a reconnecting client can reload it. Explicit cancellation goes
/// through [`SessionRuntimes::cancel_turn`] (`POST /control/sessions/{id}/stop`).
pub async fn send_message_stream(
    ctx: &ConversationContext,
    id: &str,
    body: &SendMessageBody,
) -> Result<mpsc::Receiver<SessionEvent>, SendMessageError> {
    if body.content.trim().is_empty() {
        return Err(SendMessageError::EmptyContent);
    }
    // The agent runs in a spawned task; keep the HTTP correlation id with the
    // Router `/v1` model calls it performs.
    let trace_id = crate::trace::current();
    let trace_id = if trace_id.trim().is_empty() {
        bicycle_protocol::session::new_request_id()
    } else {
        trace_id
    };
    let session = ctx
        .sessions
        .get(id)
        .await?
        .ok_or_else(|| SendMessageError::SessionNotFound(id.to_owned()))?;
    let profile = AgentStore::new(ctx.sessions.pool())
        .effective(session.agent_id.as_deref())
        .await
        .unwrap_or_else(|err| {
            tracing::warn!(%err, "falling back to default agent profile");
            bicycle_llm::agent::profile::AgentProfile::fallback()
        });
    // Model precedence: explicit request override, session model, then profile.
    // `"auto"` is resolved here for Agent-owned SLM cascade, otherwise Router
    // `/v1` resolves it through `[routing]`.
    let requested_model = body
        .model_id
        .clone()
        .map(|m| m.trim().to_owned())
        .filter(|m| !m.is_empty())
        .or_else(|| (!session.model_id.trim().is_empty()).then(|| session.model_id.clone()))
        .or_else(|| profile.model_id.clone().filter(|m| !m.trim().is_empty()))
        .ok_or(SendMessageError::ModelRequired)?;
    let cascade_cfg = &ctx.config;
    let (model_id, escalation_target) =
        if requested_model == "auto" && cascade_cfg.cascade_enabled() {
            (
                cascade_cfg.slm_model.trim().to_owned(),
                Some(cascade_cfg.escalation_model.trim().to_owned()),
            )
        } else if cascade_cfg.cascade_enabled()
            && requested_model.trim() == cascade_cfg.slm_model.trim()
        {
            (
                requested_model.clone(),
                Some(cascade_cfg.escalation_model.trim().to_owned()),
            )
        } else {
            (requested_model.clone(), None)
        };
    let escalation_target = escalation_target.filter(|target| target != &model_id);

    let Some(session_guard) = ctx.runtimes.try_lock(id).await else {
        return Err(SendMessageError::SessionBusy);
    };
    // Registered only after acquiring the single-flight guard so a rejected
    // concurrent request can never overwrite a running turn's cancel token.
    let turn_guard = ctx.runtimes.register_turn(id);
    let cancel_token = turn_guard.token.clone();

    // Resolve the session workspace sandbox for file tools.
    let extra_roots = crate::workspace::workspace_roots(&ctx.config, &ctx.sessions).await;
    let workspace_root = bicycle_llm::workspace::resolve_workspace(
        &ctx.config.data_dir.join("workspace"),
        &extra_roots,
        &session.workspace,
    )
    .map_err(|err| SendMessageError::Workspace(err.to_string()))?;

    let max_tokens = body
        .max_tokens
        .unwrap_or(ctx.config.default_max_tokens)
        .max(1);
    let window_tokens = ctx.config.default_ctx.max(1024) as usize;
    let budget = ContextBudget::new(
        window_tokens,
        max_tokens.min((window_tokens / 2) as u32).max(64) as usize,
    );
    let temperature = body.temperature.unwrap_or(ctx.config.sampling.temperature);
    let retry_policy = bicycle_llm::RetryPolicy {
        max_retries: ctx.config.retry.max_retries.min(10),
        base_delay_ms: ctx.config.retry.base_delay_ms.max(1),
        max_delay_ms: ctx
            .config
            .retry
            .max_delay_ms
            .max(ctx.config.retry.base_delay_ms.max(1)),
    };

    // Fingerprint excludes per-turn sampling so temperature tweaks reuse context.
    let fingerprint = serde_json::json!({
        "model": model_id,
        "workspace": workspace_root.to_string_lossy(),
        "profile": profile.id,
        "system": profile.system_prompt,
        "rounds": profile.max_tool_rounds,
        "allowed": profile.allowed_tools,
        "denied": profile.denied_tools,
        "window": window_tokens,
        "agents_md": workspace_rules_digest(&workspace_root),
    })
    .to_string();

    // Load durable complete history for cache reconciliation / cold hydration.
    let complete_history: Vec<_> = ctx
        .sessions
        .messages(id)
        .await?
        .into_iter()
        .filter(|m| m.status == MessageStatus::Complete)
        .collect();
    let db_tail = complete_history.last().map(|m| (m.id, m.created_at));
    let db_count = complete_history.len();
    let db_hash = history_hash(&complete_history);

    let overrides = SamplingOverrides {
        temperature: body.temperature,
        top_p: body.top_p,
        top_k: body.top_k,
        max_tokens: body.max_tokens,
        repeat_penalty: body.repeat_penalty,
        seed: body.seed,
    };

    let (agent_event_tx, agent_event_rx) = mpsc::unbounded_channel();
    let (notice_tx, notice_rx) = mpsc::unbounded_channel();
    let stats = Arc::new(std::sync::Mutex::new(MainCallStats::default()));

    // Reuse the cached agent when config and durable history match exactly;
    // otherwise build a fresh agent hydrated from durable messages.
    let cached = ctx.runtimes.take_agent(id).await;
    let mut agent = match cached {
        Some(entry)
            if entry.fingerprint == fingerprint
                && entry.synced_count == db_count
                && entry.synced_tail == db_tail
                && entry.history_hash == db_hash =>
        {
            let mut agent = entry.agent;
            agent
                .provider_mut()
                .rebind(notice_tx, Arc::clone(&stats), overrides);
            agent.set_events(agent_event_tx);
            agent.options_mut().temperature = temperature;
            agent.options_mut().max_output_tokens = max_tokens;
            agent.options_mut().budget = budget;
            agent.options_mut().finalize_after_tools = true;
            agent.options_mut().retry = retry_policy;
            agent.options_mut().escalation = escalation_policy(escalation_target.as_deref());
            agent
        }
        _ => {
            let provider = RouterProvider::new(
                ctx.config.clone(),
                model_id.clone(),
                id.to_owned(),
                overrides,
                notice_tx,
                Arc::clone(&stats),
            );
            let workspace = bicycle_llm::workspace::Workspace::open(workspace_root)
                .map_err(|err| SendMessageError::Workspace(err.to_string()))?;
            let mut options = AgentOptions {
                budget,
                max_output_tokens: max_tokens,
                temperature,
                ..AgentOptions::default()
            };
            options.apply_profile(&profile);
            options.stream_tokens = true;
            options.finalize_after_tools = true;
            options.retry = retry_policy;
            options.escalation = escalation_policy(escalation_target.as_deref());
            let mut agent = Agent::new(provider, workspace, options).with_events(agent_event_tx);
            let history_messages: Vec<bicycle_llm::Message> = complete_history
                .iter()
                .map(|m| match m.role.as_str() {
                    "user" => bicycle_llm::Message::user(m.content.clone()),
                    _ => bicycle_llm::Message::assistant(m.content.clone()),
                })
                .collect();
            agent.restore_history(&history_messages);
            agent
        }
    };

    // Save the user message after agent memory is prepared so a failed
    // reconciliation never duplicates it.
    let mut recorder = TurnRecorder::new(
        ctx.sessions.clone(),
        id.to_owned(),
        model_id.clone(),
        String::new(),
        Some(body.content.clone()),
    );
    let user_message_id = recorder.begin().await;

    let prompt = body.content.clone();
    let sessions = ctx.sessions.clone();
    let runtimes = ctx.runtimes.clone();
    let session_id = id.to_owned();
    let (tx, rx) = mpsc::channel::<SessionEvent>(64);

    // `/init` slash command: scan the workspace and create/refresh AGENTS.md
    // without running a multi-round tool loop. Rules apply to this session
    // immediately and the exchange is persisted like a normal turn.
    if let Some(force) = bicycle_llm::agent::init::parse_init_command(&body.content) {
        let mut init_fingerprint: Value =
            serde_json::from_str(&fingerprint).unwrap_or_else(|_| serde_json::json!({}));
        tokio::spawn(crate::trace::scope(trace_id, async move {
            let _session_guard = session_guard;
            let _turn_guard = turn_guard;
            let init_result = {
                let init_fut = agent.init_agents_md(&prompt, force);
                tokio::pin!(init_fut);
                tokio::select! {
                    res = &mut init_fut => Some(res),
                    _ = tx.closed() => None,
                    _ = cancel_token.cancelled() => None,
                }
            };
            match init_result {
                Some(Ok(report)) => {
                    let delivered = if report.text.is_empty() {
                        true
                    } else {
                        send_event(
                            &tx,
                            SessionEvent::Token {
                                text: report.text.clone(),
                            },
                        )
                        .await
                    };
                    let prompt_tokens = report.usage.prompt_tokens;
                    let completion_tokens = report.usage.completion_tokens;
                    let usage = openai::usage(prompt_tokens, completion_tokens);
                    let assistant_id = recorder
                        .finish(
                            &report.text,
                            MessageStatus::Complete,
                            "stop",
                            Some(usage),
                            None,
                        )
                        .await;
                    if delivered {
                        let _ = send_event(
                            &tx,
                            SessionEvent::Finished {
                                prompt_tokens,
                                completion_tokens,
                                finish_reason: "stop".to_owned(),
                            },
                        )
                        .await;
                    }
                    send_saved(&tx, user_message_id, assistant_id).await;

                    let root = agent.workspace().root().to_path_buf();
                    if let Ok(all) = sessions.messages(&session_id).await {
                        let complete: Vec<_> = all
                            .into_iter()
                            .filter(|m| m.status == MessageStatus::Complete)
                            .collect();
                        let tail = complete.last().map(|m| (m.id, m.created_at));
                        let hash = history_hash(&complete);
                        init_fingerprint["agents_md"] = Value::from(workspace_rules_digest(&root));
                        runtimes
                            .put_agent(
                                session_id,
                                CachedSession {
                                    fingerprint: init_fingerprint.to_string(),
                                    synced_count: complete.len(),
                                    synced_tail: tail,
                                    history_hash: hash,
                                    agent,
                                    last_used: Instant::now(),
                                },
                            )
                            .await;
                    }
                }
                Some(Err(err)) => {
                    recorder.set_device("");
                    let assistant_id = recorder
                        .finish("", MessageStatus::Error, "error", None, Some(&err))
                        .await;
                    let _ = send_event(
                        &tx,
                        SessionEvent::Error {
                            code: ErrorCode::Internal as i32,
                            message: err,
                        },
                    )
                    .await;
                    send_saved(&tx, user_message_id, assistant_id).await;
                }
                None => {
                    // Client disconnected while `/init` was running: drop the
                    // agent without caching partial state; user message stays.
                    return;
                }
            }
            drop(tx);
        }));
        return Ok(rx);
    }

    tokio::spawn(crate::trace::scope(trace_id, async move {
        // Keep the session single-flight until the turn finishes.
        let _session_guard = session_guard;
        let _turn_guard = turn_guard;
        let cancel_fut = cancel_token.cancelled();
        tokio::pin!(cancel_fut);
        let mut agent_event_rx = agent_event_rx;
        let mut notice_rx = notice_rx;
        let mut emitted = String::new();
        let mut tool_trace: Vec<ToolTraceEntry> = Vec::new();
        let mut last_device = String::new();
        let mut prompt_tokens = 0u32;
        let mut started_sent = false;

        let mut run_result = None;
        let mut client_gone = false;
        let mut cancelled_by_user = false;
        {
            let run_fut = agent.run(&prompt);
            tokio::pin!(run_fut);
            loop {
                tokio::select! {
                    biased;
                    Some(notice) = notice_rx.recv() => {
                        last_device = notice.device_id.clone();
                        prompt_tokens = notice.prompt_tokens;
                        if started_sent {
                            continue;
                        }
                        started_sent = true;
                        if !client_gone
                            && !send_event(&tx, SessionEvent::Started {
                                request_id: notice.request_id,
                                device_id: notice.device_id,
                                model_id: notice.model_id,
                                prompt_tokens: notice.prompt_tokens,
                                kv_reused: false,
                            }).await
                        {
                            client_gone = true;
                        }
                    }
                    Some(event) = agent_event_rx.recv() => {
                        if let Some(frame) = map_agent_event(event, &mut emitted, &mut tool_trace)
                            && !client_gone
                            && !send_event(&tx, frame).await
                        {
                            // Keep running the turn to completion: dropping
                            // `run_fut` here used to throw away finished tool
                            // calls and persist a truncated `Partial` (`./`)
                            // with no error reason. The client can reload the
                            // full answer from the session store afterwards.
                            client_gone = true;
                        }
                    }
                    result = &mut run_fut => {
                        run_result = Some(result);
                        break;
                    }
                    _ = &mut cancel_fut => {
                        // Explicit user stop: drop `run_fut` (cancels in-flight
                        // model call / tool loop) and persist partial progress.
                        cancelled_by_user = true;
                        break;
                    }
                }
            }

            // Drain trailing agent events emitted just before completion.
            while let Ok(event) = agent_event_rx.try_recv() {
                let frame = map_agent_event(event, &mut emitted, &mut tool_trace);
                if !client_gone && let Some(frame) = frame {
                    let _ = tx.send(frame).await;
                }
            }
        }

        recorder.set_tool_trace(tool_trace_json(&tool_trace));

        let Some(result) = run_result else {
            // Explicit stop only (SSE disconnect no longer reaches here).
            debug_assert!(cancelled_by_user);
            if !emitted.is_empty() || !tool_trace.is_empty() {
                recorder
                    .finish(&emitted, MessageStatus::Partial, "cancelled", None, None)
                    .await;
            }
            if !client_gone {
                let _ = send_event(
                    &tx,
                    SessionEvent::Finished {
                        prompt_tokens,
                        completion_tokens: 0,
                        finish_reason: "cancelled".to_owned(),
                    },
                )
                .await;
            }
            return;
        };

        match result {
            Ok(outcome) => {
                let st = stats.lock().map(|s| s.clone()).unwrap_or_default();
                if !st.device_id.is_empty() {
                    last_device = st.device_id;
                }
                if st.prompt_tokens > 0 {
                    prompt_tokens = st.prompt_tokens;
                }
                let completion_tokens = st.completion_tokens;
                let finish_reason = if st.finish_reason.is_empty() {
                    match outcome.finish {
                        bicycle_llm::FinishReason::Length => "length",
                        _ => "stop",
                    }
                    .to_owned()
                } else {
                    st.finish_reason
                };
                recorder.set_device(&last_device);
                let usage = openai::usage(prompt_tokens, completion_tokens);
                let assistant_id = recorder
                    .finish(
                        &outcome.text,
                        MessageStatus::Complete,
                        &finish_reason,
                        Some(usage),
                        None,
                    )
                    .await;
                if !client_gone {
                    let _ = send_event(
                        &tx,
                        SessionEvent::Finished {
                            prompt_tokens,
                            completion_tokens,
                            finish_reason,
                        },
                    )
                    .await;
                    send_saved(&tx, user_message_id, assistant_id).await;
                }

                // Put the consolidated agent back into the session cache with
                // a fresh durable-history watermark for next-turn matching.
                if let Ok(all) = sessions.messages(&session_id).await {
                    let complete: Vec<_> = all
                        .into_iter()
                        .filter(|m| m.status == MessageStatus::Complete)
                        .collect();
                    let tail = complete.last().map(|m| (m.id, m.created_at));
                    let hash = history_hash(&complete);
                    runtimes
                        .put_agent(
                            session_id,
                            CachedSession {
                                fingerprint,
                                synced_count: complete.len(),
                                synced_tail: tail,
                                history_hash: hash,
                                agent,
                                last_used: Instant::now(),
                            },
                        )
                        .await;
                }
            }
            Err(err) => {
                let message = err.to_string();
                recorder.set_device(&last_device);
                let assistant_id = recorder
                    .finish(
                        &emitted,
                        MessageStatus::Error,
                        "error",
                        None,
                        Some(&message),
                    )
                    .await;
                if !client_gone {
                    let _ = send_event(
                        &tx,
                        SessionEvent::Error {
                            code: ErrorCode::Internal as i32,
                            message,
                        },
                    )
                    .await;
                    send_saved(&tx, user_message_id, assistant_id).await;
                }
            }
        }
        // Dropping `tx` closes the channel; the HTTP adapter appends `[DONE]`.
        drop(tx);
    }));

    Ok(rx)
}

fn escalation_policy(target: Option<&str>) -> bicycle_llm::EscalationPolicy {
    bicycle_llm::EscalationPolicy {
        targets: target.into_iter().map(str::to_owned).collect(),
        ..bicycle_llm::EscalationPolicy::default()
    }
}

struct CachedSession {
    fingerprint: String,
    synced_count: usize,
    synced_tail: Option<(i64, i64)>,
    history_hash: u64,
    agent: Agent<RouterProvider, NoTools>,
    last_used: Instant,
}

fn workspace_rules_digest(root: &std::path::Path) -> u64 {
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    for name in ["AGENTS.md", "AGENT.md", ".bicycleignore"] {
        name.hash(&mut hasher);
        if let Ok(text) = std::fs::read_to_string(root.join(name)) {
            text.hash(&mut hasher);
        }
    }
    hasher.finish()
}

fn history_hash(messages: &[StoredMessage]) -> u64 {
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    for m in messages {
        m.id.hash(&mut hasher);
        m.role.hash(&mut hasher);
        m.content.hash(&mut hasher);
    }
    hasher.finish()
}

async fn send_event(tx: &mpsc::Sender<SessionEvent>, event: SessionEvent) -> bool {
    tx.send(event).await.is_ok()
}

async fn send_saved(
    tx: &mpsc::Sender<SessionEvent>,
    user_message_id: Option<i64>,
    assistant_message_id: Option<i64>,
) {
    let _ = send_event(
        tx,
        SessionEvent::Saved {
            user_message_id,
            assistant_message_id,
        },
    )
    .await;
}

/// One single-flight lock per session, shared across HTTP handlers.
///
/// A phone has a single KV slot, so two generations of the same conversation
/// must never run at once. Locks live as long as the router process; deleting
/// a session only forgets its placement, not the lock.
#[derive(Clone, Default)]
pub struct SessionRuntimes {
    inner: Arc<tokio::sync::Mutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>>,
    agents: Arc<tokio::sync::Mutex<HashMap<String, CachedSession>>>,
    turns: Arc<std::sync::Mutex<HashMap<String, CancellationToken>>>,
}

/// Keeps a running turn's cancel token registered; removes it on drop once the
/// single-flight session guard is released (or just before it drops).
struct TurnCancelGuard {
    runtimes: SessionRuntimes,
    session_id: String,
    token: CancellationToken,
}

impl Drop for TurnCancelGuard {
    fn drop(&mut self) {
        if let Ok(mut map) = self.runtimes.turns.lock() {
            map.remove(&self.session_id);
        }
    }
}

impl std::fmt::Debug for SessionRuntimes {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionRuntimes").finish_non_exhaustive()
    }
}

impl SessionRuntimes {
    fn register_turn(&self, session_id: &str) -> TurnCancelGuard {
        let token = CancellationToken::new();
        if let Ok(mut map) = self.turns.lock() {
            map.insert(session_id.to_owned(), token.clone());
        }
        TurnCancelGuard {
            runtimes: self.clone(),
            session_id: session_id.to_owned(),
            token,
        }
    }

    /// Signal the running turn of `session_id` to stop. Returns `false` when
    /// no turn is currently running for that session.
    pub fn cancel_turn(&self, session_id: &str) -> bool {
        let token = self
            .turns
            .lock()
            .ok()
            .and_then(|map| map.get(session_id).cloned());
        match token {
            Some(token) => {
                token.cancel();
                true
            }
            None => false,
        }
    }
}

impl SessionRuntimes {
    /// Max cached live session agents kept in memory across turns.
    const MAX_CACHED_AGENTS: usize = 32;

    async fn take_agent(&self, session_id: &str) -> Option<CachedSession> {
        self.agents.lock().await.remove(session_id)
    }

    async fn put_agent(&self, session_id: String, mut entry: CachedSession) {
        let mut map = self.agents.lock().await;
        entry.last_used = Instant::now();
        if map.len() >= Self::MAX_CACHED_AGENTS
            && !map.contains_key(&session_id)
            && let Some(oldest_key) = map
                .iter()
                .min_by_key(|(_, v)| v.last_used)
                .map(|(k, _)| k.clone())
        {
            map.remove(&oldest_key);
        }
        map.insert(session_id, entry);
    }

    /// Drop a cached in-memory agent (session deleted or profile changed).
    pub async fn forget_agent(&self, session_id: &str) {
        self.agents.lock().await.remove(session_id);
    }

    /// Take the session's lock when it is free; `None` means a generation is
    /// already running for that session.
    pub async fn try_lock(&self, session_id: &str) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let lock = {
            let mut map = self.inner.lock().await;
            map.entry(session_id.to_owned()).or_default().clone()
        };
        lock.try_lock_owned().ok()
    }

    /// Wait up to `timeout` for the session's lock; `None` on timeout.
    pub async fn lock_timeout(
        &self,
        session_id: &str,
        timeout: std::time::Duration,
    ) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let lock = {
            let mut map = self.inner.lock().await;
            map.entry(session_id.to_owned()).or_default().clone()
        };
        tokio::time::timeout(timeout, lock.lock_owned()).await.ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn retry_events_are_streamed_and_recorded_in_tool_trace() {
        let mut emitted = String::new();
        let mut trace = Vec::new();
        let mapped = map_agent_event(
            AgentEvent::Retrying {
                retry: 1,
                max_retries: 3,
                delay_ms: 1000,
                reason: "the worker did not answer in time".to_owned(),
            },
            &mut emitted,
            &mut trace,
        );
        assert!(matches!(
            mapped,
            Some(SessionEvent::Retrying {
                retry: 1,
                max_retries: 3,
                ..
            })
        ));
        assert_eq!(trace.len(), 1);
        assert_eq!(trace[0].name, RETRY_STEP_NAME);
        let json = tool_trace_json(&trace).unwrap();
        assert!(json.contains("\"自动重试\""));
        assert!(emitted.is_empty());
    }

    #[tokio::test]
    async fn session_locks_are_single_flight() {
        let runtimes = SessionRuntimes::default();
        let first = runtimes.try_lock("s1").await.expect("first lock");
        assert!(
            runtimes.try_lock("s1").await.is_none(),
            "one generation per session"
        );
        assert!(
            runtimes.try_lock("s2").await.is_some(),
            "sessions are independent"
        );
        drop(first);
        assert!(
            runtimes.try_lock("s1").await.is_some(),
            "released after the guard drops"
        );
    }

    #[test]
    fn turn_cancel_tokens_cancel_and_clean_up_on_drop() {
        let runtimes = SessionRuntimes::default();
        assert!(!runtimes.cancel_turn("s1"), "nothing running yet");
        let guard = runtimes.register_turn("s1");
        assert!(runtimes.cancel_turn("s1"));
        assert!(guard.token.is_cancelled());
        drop(guard);
        assert!(
            !runtimes.cancel_turn("s1"),
            "token unregistered after turn ends"
        );
    }

    #[tokio::test]
    async fn session_lock_timeout_queues_then_expires() {
        let runtimes = SessionRuntimes::default();
        let first = runtimes.try_lock("q1").await.expect("first lock");
        assert!(
            runtimes
                .lock_timeout("q1", std::time::Duration::from_millis(20))
                .await
                .is_none(),
            "busy session times out while held"
        );

        let waiter_runtimes = runtimes.clone();
        let waiter = tokio::spawn(async move {
            waiter_runtimes
                .lock_timeout("q1", std::time::Duration::from_secs(5))
                .await
                .is_some()
        });
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        assert!(
            !waiter.is_finished(),
            "waiter queues instead of failing fast"
        );
        drop(first);
        assert!(waiter.await.unwrap(), "waiter acquires after release");
    }
}
