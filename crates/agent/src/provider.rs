//! HTTP provider connecting the Agent loop to the local Router `/v1` API.
//!
//! This replaces the old in-process `WorkerChatProvider`: model calls are plain
//! OpenAI-compatible `/v1/chat/completions` requests over loopback HTTP. The
//! provider carries `x-request-id` for end-to-end trace correlation,
//! `x-bicycle-affinity` for scheduler/KV affinity without Router session
//! persistence, and an optional interior grammar header for tool envelopes.

use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use base64::Engine as _;
use bicycle_llm::provider::{
    ChatProvider, Completion, CompletionRequest, CompletionStream, FinishReason, ProviderError,
    StreamEvent, Usage,
};
use bicycle_protocol::openai;
use futures_util::StreamExt;
use serde_json::{Value, json};
use tokio::sync::mpsc;

use crate::config::AgentConfig;

pub const AFFINITY_HEADER: &str = "x-bicycle-affinity";
pub const GRAMMAR_HEADER: &str = "x-bicycle-grammar-gbnf";
pub const DEVICE_ID_HEADER: &str = "x-bicycle-device-id";
pub const MODEL_ID_HEADER: &str = "x-bicycle-model-id";
pub const REQUEST_ID_HEADER: &str = "x-bicycle-request-id";

/// Placement facts reported by the Router response headers.
#[derive(Debug, Clone)]
pub struct PlacementNotice {
    pub request_id: String,
    pub device_id: String,
    pub model_id: String,
    pub prompt_tokens: u32,
}

/// Token counters of the most recent streamed (user-answer) model call.
#[derive(Debug, Clone, Default)]
pub struct MainCallStats {
    pub prompt_tokens: u32,
    pub completion_tokens: u32,
    pub finish_reason: String,
    pub device_id: String,
}

/// Per-turn sampling overrides from the console composer.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct SamplingOverrides {
    pub temperature: Option<f32>,
    pub top_p: Option<f32>,
    pub top_k: Option<u32>,
    pub max_tokens: Option<u32>,
    pub repeat_penalty: Option<f32>,
    pub seed: Option<u64>,
}

/// A `bicycle-llm` provider backed by HTTP calls to the local Router `/v1`.
pub struct RouterProvider {
    config: Arc<AgentConfig>,
    client: reqwest::Client,
    model_id: String,
    session_id: String,
    overrides: SamplingOverrides,
    /// Reports Router placement to the session event pump (never blocks).
    notice_tx: Arc<Mutex<Option<mpsc::UnboundedSender<PlacementNotice>>>>,
    /// Token usage of the last streamed model call (drives `finished` SSE).
    stats: Arc<Mutex<MainCallStats>>,
}

impl RouterProvider {
    pub fn new(
        config: Arc<AgentConfig>,
        model_id: String,
        session_id: String,
        overrides: SamplingOverrides,
        notice_tx: mpsc::UnboundedSender<PlacementNotice>,
        stats: Arc<Mutex<MainCallStats>>,
    ) -> Self {
        let timeout = Duration::from_secs(config.timeout_secs.max(1));
        let client = reqwest::Client::builder()
            .timeout(timeout)
            .build()
            .unwrap_or_else(|err| {
                tracing::warn!(%err, "failed to build Agent HTTP client; using defaults");
                reqwest::Client::new()
            });
        Self {
            config,
            client,
            model_id,
            session_id,
            overrides,
            notice_tx: Arc::new(Mutex::new(Some(notice_tx))),
            stats,
        }
    }

    /// Attach a reused session provider to a new turn's channels, sampling
    /// overrides and reset token stats so the new turn reports fresh usage.
    pub fn rebind(
        &mut self,
        notice_tx: mpsc::UnboundedSender<PlacementNotice>,
        stats: Arc<Mutex<MainCallStats>>,
        overrides: SamplingOverrides,
    ) {
        if let Ok(mut slot) = self.notice_tx.lock() {
            *slot = Some(notice_tx);
        }
        self.stats = stats;
        if let Ok(mut guard) = self.stats.lock() {
            *guard = MainCallStats::default();
        }
        self.overrides = overrides;
    }

    fn chat_url(&self) -> String {
        let base = self.config.router_url.trim().trim_end_matches('/');
        let root = if base.ends_with("/v1") {
            base.to_owned()
        } else {
            format!("{base}/v1")
        };
        format!("{root}/chat/completions")
    }

    fn request_body(&self, request: &CompletionRequest, main_turn: bool, stream: bool) -> Value {
        let overrides = self.overrides;
        let fallback_max_tokens = self.config.default_max_tokens.max(1);
        let max_tokens = if main_turn {
            request.max_tokens.max(1)
        } else {
            request
                .max_tokens
                .min(overrides.max_tokens.unwrap_or(fallback_max_tokens))
                .max(1)
        };
        let model_id = if request.model.trim().is_empty() {
            self.model_id.clone()
        } else {
            request.model.clone()
        };
        let messages: Vec<Value> = request
            .messages
            .iter()
            .map(|m| json!({ "role": m.role.as_str(), "content": m.content }))
            .collect();
        let mut body = json!({
            "model": model_id,
            "messages": messages,
            "max_tokens": max_tokens,
            "temperature": request.temperature,
            "stream": stream,
        });
        if let Some(top_p) = overrides.top_p {
            body["top_p"] = json!(top_p);
        }
        if let Some(seed) = overrides.seed {
            body["seed"] = json!(seed);
        }
        if !request.stop.is_empty() {
            body["stop"] = json!(request.stop);
        }
        if stream {
            body["stream_options"] = json!({ "include_usage": true });
        }
        body
    }

    fn apply_headers(
        &self,
        builder: reqwest::RequestBuilder,
        grammar: Option<&str>,
    ) -> reqwest::RequestBuilder {
        let mut builder = builder
            .header("content-type", "application/json")
            .header(AFFINITY_HEADER, &self.session_id);
        if !self.config.router_api_key.trim().is_empty() {
            builder = builder.header(
                "authorization",
                format!("Bearer {}", self.config.router_api_key.trim()),
            );
        }
        let trace_id = crate::trace::current();
        let trace_id = if trace_id.trim().is_empty() {
            bicycle_protocol::session::new_request_id()
        } else {
            trace_id
        };
        builder = builder.header("x-request-id", trace_id);
        if let Some(grammar) = grammar.filter(|g| !g.trim().is_empty()) {
            let encoded = base64::engine::general_purpose::STANDARD.encode(grammar.as_bytes());
            builder = builder.header(GRAMMAR_HEADER, encoded);
        }
        builder
    }

    fn record_placement(&self, response: &reqwest::Response, fallback_model: &str) {
        let header = |name: &str| {
            response
                .headers()
                .get(name)
                .and_then(|value| value.to_str().ok())
                .unwrap_or_default()
                .to_owned()
        };
        let device_id = header(DEVICE_ID_HEADER);
        let request_id = header(REQUEST_ID_HEADER);
        let header_model = header(MODEL_ID_HEADER);
        let model_id = if header_model.is_empty() {
            fallback_model.to_owned()
        } else {
            header_model
        };
        if let Ok(mut guard) = self.stats.lock() {
            guard.device_id = device_id.clone();
        }
        if let Ok(slot) = self.notice_tx.lock()
            && let Some(sender) = slot.as_ref()
        {
            let _ = sender.send(PlacementNotice {
                request_id,
                device_id,
                model_id,
                prompt_tokens: 0,
            });
        }
    }
}

fn map_finish(reason: Option<&str>) -> FinishReason {
    match reason {
        None | Some("stop" | "end_turn" | "stop_sequence") => FinishReason::Stop,
        Some("length" | "max_tokens") => FinishReason::Length,
        Some("tool_calls" | "tool_use") => FinishReason::ToolCalls,
        Some(other) => FinishReason::Other(other.to_owned()),
    }
}

fn finish_reason_name(reason: &FinishReason) -> String {
    match reason {
        FinishReason::Stop => "stop".to_owned(),
        FinishReason::Length => "length".to_owned(),
        FinishReason::ToolCalls => "tool_calls".to_owned(),
        FinishReason::Other(other) => other.clone(),
    }
}

fn api_error(status: u16, body: &str) -> ProviderError {
    let message = serde_json::from_str::<Value>(body)
        .ok()
        .and_then(|value| {
            value
                .get("error")
                .and_then(|err| {
                    err.as_str().map(str::to_owned).or_else(|| {
                        err.get("message")
                            .and_then(Value::as_str)
                            .map(str::to_owned)
                    })
                })
                .or_else(|| {
                    value
                        .get("message")
                        .and_then(Value::as_str)
                        .map(str::to_owned)
                })
        })
        .unwrap_or_else(|| body.trim().to_owned());
    ProviderError::Api {
        status,
        message: if message.is_empty() {
            format!("HTTP {status}")
        } else {
            message
        },
    }
}

fn parse_usage(value: &Value) -> Option<Usage> {
    let usage = value.get("usage").filter(|usage| !usage.is_null())?;
    Some(Usage::new(
        usage
            .get("prompt_tokens")
            .and_then(Value::as_u64)
            .unwrap_or(0) as u32,
        usage
            .get("completion_tokens")
            .and_then(Value::as_u64)
            .unwrap_or(0) as u32,
    ))
}

impl ChatProvider for RouterProvider {
    fn model(&self) -> &str {
        &self.model_id
    }

    async fn complete(&self, request: CompletionRequest) -> Result<Completion, ProviderError> {
        if request.messages.is_empty() {
            return Err(ProviderError::EmptyRequest);
        }
        let body = self.request_body(&request, false, false);
        let builder = self.client.post(self.chat_url()).json(&body);
        let builder = self.apply_headers(builder, request.grammar_gbnf.as_deref());
        let response = builder.send().await.map_err(ProviderError::Http)?;
        let status = response.status();
        if !status.is_success() {
            let text = response.text().await.unwrap_or_default();
            return Err(api_error(status.as_u16(), &text));
        }
        let value: Value = response
            .json()
            .await
            .map_err(|err| ProviderError::InvalidResponse(err.to_string()))?;
        let choice = value
            .get("choices")
            .and_then(Value::as_array)
            .and_then(|choices| choices.first())
            .ok_or_else(|| ProviderError::InvalidResponse("missing choices[0]".to_owned()))?;
        let text = choice
            .get("message")
            .and_then(|message| message.get("content"))
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned();
        if text.is_empty() {
            return Err(ProviderError::EmptyReply);
        }
        let usage = parse_usage(&value).unwrap_or_default();
        let finish = map_finish(
            choice
                .get("finish_reason")
                .and_then(Value::as_str)
                .or(Some("stop")),
        );
        Ok(Completion {
            text,
            usage,
            finish,
        })
    }

    async fn complete_stream(
        &self,
        request: CompletionRequest,
    ) -> Result<CompletionStream, ProviderError> {
        if request.messages.is_empty() {
            return Err(ProviderError::EmptyRequest);
        }
        let model_id = if request.model.trim().is_empty() {
            self.model_id.clone()
        } else {
            request.model.clone()
        };
        let body = self.request_body(&request, true, true);
        let builder = self.client.post(self.chat_url()).json(&body);
        let builder = self.apply_headers(builder, request.grammar_gbnf.as_deref());
        let response = builder.send().await.map_err(ProviderError::Http)?;
        let status = response.status();
        if !status.is_success() {
            let text = response.text().await.unwrap_or_default();
            return Err(api_error(status.as_u16(), &text));
        }
        self.record_placement(&response, &model_id);
        let device_id = response
            .headers()
            .get(DEVICE_ID_HEADER)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default()
            .to_owned();
        let stats = Arc::clone(&self.stats);
        let (tx, rx) = mpsc::channel::<Result<StreamEvent, ProviderError>>(64);
        tokio::spawn(async move {
            let mut stream = response.bytes_stream();
            let mut buffer = String::new();
            let mut usage = Usage::default();
            let mut finish = FinishReason::Stop;
            let mut done = false;
            'read: loop {
                let item = tokio::select! {
                    biased;
                    _ = tx.closed() => {
                        // Dropping the HTTP response closes the connection so
                        // Router cancels the worker generation.
                        drop(stream);
                        return;
                    }
                    item = stream.next() => item,
                };
                let Some(item) = item else {
                    break;
                };
                let bytes = match item {
                    Ok(bytes) => bytes,
                    Err(err) => {
                        let _ = tx.send(Err(ProviderError::Stream(err.to_string()))).await;
                        return;
                    }
                };
                buffer.push_str(&String::from_utf8_lossy(&bytes));
                while let Some(pos) = buffer.find('\n') {
                    let line = buffer[..pos].trim_end_matches('\r').to_owned();
                    buffer.drain(..=pos);
                    let Some(data) = line.strip_prefix("data:") else {
                        continue;
                    };
                    let data = data.trim();
                    if data.is_empty() {
                        continue;
                    }
                    if data == openai::SSE_DONE {
                        done = true;
                        break 'read;
                    }
                    let value: Value = match serde_json::from_str(data) {
                        Ok(value) => value,
                        Err(_) => continue,
                    };
                    if let Some(err) = value.get("error").filter(|err| !err.is_null()) {
                        let message = err
                            .get("message")
                            .and_then(Value::as_str)
                            .or_else(|| err.as_str())
                            .unwrap_or("router stream error")
                            .to_owned();
                        let err_status =
                            err.get("status").and_then(Value::as_u64).unwrap_or(502) as u16;
                        let _ = tx
                            .send(Err(ProviderError::Api {
                                status: err_status,
                                message,
                            }))
                            .await;
                        return;
                    }
                    if let Some(reported) = parse_usage(&value) {
                        usage = reported;
                    }
                    if let Some(choice) = value
                        .get("choices")
                        .and_then(Value::as_array)
                        .and_then(|choices| choices.first())
                    {
                        if let Some(text) = choice
                            .get("delta")
                            .and_then(|delta| delta.get("content"))
                            .and_then(Value::as_str)
                            .filter(|text| !text.is_empty())
                            && tx
                                .send(Ok(StreamEvent::Text(text.to_owned())))
                                .await
                                .is_err()
                        {
                            // Receiver dropped: drop the HTTP stream to cancel.
                            drop(stream);
                            return;
                        }
                        if let Some(reason) = choice.get("finish_reason").and_then(Value::as_str) {
                            finish = map_finish(Some(reason));
                        }
                    }
                }
            }
            let _ = done;
            if let Ok(mut guard) = stats.lock() {
                guard.prompt_tokens = usage.prompt_tokens;
                guard.completion_tokens = usage.completion_tokens;
                guard.finish_reason = finish_reason_name(&finish);
                guard.device_id = device_id;
            }
            let _ = tx.send(Ok(StreamEvent::Finished { usage, finish })).await;
        });
        Ok(CompletionStream::from_receiver(rx))
    }
}
