//! [`KbHost`] implementation backed by the local Router `/v1` HTTP API.
//!
//! The knowledge base service never touches Router internals: model catalog
//! lookups come from `GET /v1/models?all=true`, embeddings from
//! `POST /v1/embeddings`, and cited answers from streaming
//! `POST /v1/chat/completions`.

use std::{
    collections::HashMap,
    sync::{Arc, RwLock},
    time::Duration,
};

use bicycle_kb::service::{
    KbGeneration, KbHost, KbPumpEvent, KbRouteDecision, KbRouteError, KbUpstreamError,
};
use bicycle_protocol::{
    manifest::{DEFAULT_EMBEDDING_MODEL_ID, ModelType},
    openai,
    v1::{ChatMessage, SamplingParams},
};
use futures_util::StreamExt;
use serde_json::{Value, json};
use tokio::sync::{Mutex, OwnedMutexGuard, mpsc};

use crate::config::KbConfig;

/// Running HTTP SSE generation adapted to [`KbGeneration`].
pub struct HttpKbGeneration {
    rx: mpsc::Receiver<KbPumpEvent>,
}

impl KbGeneration for HttpKbGeneration {
    async fn next_event(&mut self, timeout: Duration) -> KbPumpEvent {
        match tokio::time::timeout(timeout, self.rx.recv()).await {
            Ok(Some(event)) => event,
            Ok(None) => KbPumpEvent::Disconnected,
            Err(_) => KbPumpEvent::Timeout,
        }
    }
}

/// HTTP client used by the KB service to call the Router `/v1` API.
pub struct HttpKbHost {
    client: reqwest::Client,
    router_url: String,
    api_key: String,
    default_embedding_model: String,
    catalog: Arc<RwLock<HashMap<String, ModelType>>>,
    locks: Arc<Mutex<HashMap<String, Arc<Mutex<()>>>>>,
}

impl HttpKbHost {
    pub fn new(config: &KbConfig) -> Self {
        let timeout = Duration::from_secs(config.timeout_secs.max(1));
        let client = reqwest::Client::builder()
            .timeout(timeout)
            .build()
            .unwrap_or_else(|err| {
                tracing::warn!(%err, "failed to build KB HTTP client; using defaults");
                reqwest::Client::new()
            });
        Self {
            client,
            router_url: config.router_url.trim().trim_end_matches('/').to_owned(),
            api_key: config.router_api_key.trim().to_owned(),
            default_embedding_model: config.embedding_model.trim().to_owned(),
            catalog: Arc::new(RwLock::new(HashMap::new())),
            locks: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    fn api_root(&self) -> String {
        if self.router_url.ends_with("/v1") {
            self.router_url.clone()
        } else {
            format!("{}/v1", self.router_url)
        }
    }

    fn apply_headers(&self, builder: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let mut builder = builder.header("content-type", "application/json");
        if !self.api_key.is_empty() {
            builder = builder.header("authorization", format!("Bearer {}", self.api_key));
        }
        let trace_id = crate::trace::current();
        let trace_id = if trace_id.trim().is_empty() {
            bicycle_protocol::session::new_request_id()
        } else {
            trace_id
        };
        builder.header("x-request-id", trace_id)
    }

    /// Refresh the cached model catalog from the Router repository.
    pub async fn refresh_catalog(&self) -> Result<(), String> {
        let url = format!("{}/models?all=true", self.api_root());
        let response = self
            .apply_headers(self.client.get(url))
            .send()
            .await
            .map_err(|err| err.to_string())?;
        let status = response.status();
        if !status.is_success() {
            return Err(format!("router models returned HTTP {status}"));
        }
        let value: Value = response.json().await.map_err(|err| err.to_string())?;
        let Some(data) = value.get("data").and_then(Value::as_array) else {
            return Err("router models response is missing data".to_owned());
        };
        let mut fresh = HashMap::new();
        for entry in data {
            let Some(id) = entry.get("id").and_then(Value::as_str) else {
                continue;
            };
            let model_type = match entry.get("model_type").and_then(Value::as_str) {
                Some("embedding") => ModelType::Embedding,
                _ => ModelType::Chat,
            };
            fresh.insert(id.to_owned(), model_type);
        }
        *self.catalog.write().expect("kb catalog poisoned") = fresh;
        Ok(())
    }

    fn model_type(&self, model: &str) -> Option<ModelType> {
        self.catalog
            .read()
            .expect("kb catalog poisoned")
            .get(model)
            .copied()
    }
}

fn status_kind(status: u16) -> &'static str {
    match status {
        400 => "invalid_request_error",
        401 => "authentication_error",
        403 => "permission_error",
        404 => "not_found_error",
        429 => "rate_limit_error",
        500..=599 => "server_error",
        _ => "invalid_request_error",
    }
}

fn upstream_error(status: u16, body: &str) -> KbUpstreamError {
    let parsed = serde_json::from_str::<Value>(body).ok();
    let error = parsed.as_ref().and_then(|value| value.get("error"));
    let (message, kind, param, code) = match error {
        Some(Value::String(message)) => {
            (message.clone(), status_kind(status).to_owned(), None, None)
        }
        Some(Value::Object(object)) => {
            let field = |name: &str| {
                object
                    .get(name)
                    .and_then(Value::as_str)
                    .filter(|value| !value.is_empty())
                    .map(str::to_owned)
            };
            (
                field("message")
                    .or_else(|| {
                        parsed
                            .as_ref()
                            .and_then(|v| v.get("message"))
                            .and_then(Value::as_str)
                            .map(str::to_owned)
                    })
                    .unwrap_or_else(|| format!("HTTP {status}")),
                field("type").unwrap_or_else(|| status_kind(status).to_owned()),
                field("param"),
                field("code"),
            )
        }
        _ => {
            let text = body.trim();
            (
                if text.is_empty() {
                    format!("HTTP {status}")
                } else {
                    text.to_owned()
                },
                status_kind(status).to_owned(),
                None,
                None,
            )
        }
    };
    KbUpstreamError {
        status,
        kind,
        message,
        param,
        code,
    }
}

impl KbHost for HttpKbHost {
    type Generation = HttpKbGeneration;
    type SessionGuard = OwnedMutexGuard<()>;

    fn has_model(&self, model: &str) -> bool {
        self.model_type(model).is_some()
    }

    fn has_embedding_model(&self, model: &str) -> bool {
        self.model_type(model) == Some(ModelType::Embedding)
    }

    fn default_embedding_model(&self) -> Option<String> {
        let catalog = self.catalog.read().expect("kb catalog poisoned");
        let configured = self.default_embedding_model.trim();
        if !configured.is_empty()
            && configured != "auto"
            && catalog.get(configured) == Some(&ModelType::Embedding)
        {
            return Some(configured.to_owned());
        }
        if catalog.get(DEFAULT_EMBEDDING_MODEL_ID) == Some(&ModelType::Embedding) {
            return Some(DEFAULT_EMBEDDING_MODEL_ID.to_owned());
        }
        catalog
            .iter()
            .filter(|(_, model_type)| **model_type == ModelType::Embedding)
            .map(|(id, _)| id.clone())
            .min()
    }

    async fn ensure_embedding_model(&self, model: &str) -> Result<(), KbUpstreamError> {
        let _ = self.refresh_catalog().await;
        if self.has_embedding_model(model) {
            return Ok(());
        }
        Err(KbUpstreamError {
            status: 404,
            kind: "invalid_request_error".into(),
            message: format!("embedding model `{model}` is not in the model catalog"),
            param: Some("embedding_model".into()),
            code: Some("model_not_found".into()),
        })
    }

    async fn resolve_auto(&self, _query: &str) -> Result<Option<KbRouteDecision>, KbRouteError> {
        let _ = self.refresh_catalog().await;
        if self.has_model("auto") {
            Ok(Some(KbRouteDecision {
                model: "auto".to_owned(),
                device: None,
            }))
        } else {
            Err(KbRouteError(
                "model \"auto\" needs [routing] enabled = true".to_owned(),
            ))
        }
    }

    async fn try_lock_session(&self, session_id: &str) -> Option<Self::SessionGuard> {
        let lock = {
            let mut map = self.locks.lock().await;
            map.entry(session_id.to_owned()).or_default().clone()
        };
        lock.try_lock_owned().ok()
    }

    async fn embed(
        &self,
        model: &str,
        inputs: Vec<String>,
    ) -> Result<Vec<Vec<f32>>, KbUpstreamError> {
        let url = format!("{}/embeddings", self.api_root());
        let body = json!({ "model": model, "input": inputs });
        let response = self
            .apply_headers(self.client.post(url).json(&body))
            .send()
            .await
            .map_err(|err| KbUpstreamError {
                status: 502,
                kind: "server_error".into(),
                message: err.to_string(),
                param: None,
                code: Some("router_unreachable".into()),
            })?;
        let status = response.status();
        if !status.is_success() {
            let text = response.text().await.unwrap_or_default();
            return Err(upstream_error(status.as_u16(), &text));
        }
        let value: Value = response.json().await.map_err(|err| KbUpstreamError {
            status: 502,
            kind: "server_error".into(),
            message: err.to_string(),
            param: None,
            code: Some("invalid_router_response".into()),
        })?;
        let mut frames: Vec<(u64, Vec<f32>)> = Vec::new();
        for entry in value
            .get("data")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
        {
            let index = entry.get("index").and_then(Value::as_u64).unwrap_or(0);
            let vector: Vec<f32> = entry
                .get("embedding")
                .and_then(Value::as_array)
                .map(|values| {
                    values
                        .iter()
                        .filter_map(Value::as_f64)
                        .map(|value| value as f32)
                        .collect()
                })
                .unwrap_or_default();
            frames.push((index, vector));
        }
        frames.sort_by_key(|(index, _)| *index);
        Ok(frames.into_iter().map(|(_, vector)| vector).collect())
    }

    async fn start_chat(
        &self,
        session_id: &str,
        model: &str,
        messages: Vec<ChatMessage>,
        sampling: SamplingParams,
        _preferred_device: Option<String>,
    ) -> Result<Self::Generation, KbUpstreamError> {
        let url = format!("{}/chat/completions", self.api_root());
        let messages: Vec<Value> = messages
            .iter()
            .map(|message| json!({ "role": message.role, "content": message.content }))
            .collect();
        let mut body = json!({
            "model": model,
            "messages": messages,
            "stream": true,
            "stream_options": { "include_usage": true },
            "max_tokens": sampling.max_tokens.max(1),
            "temperature": sampling.temperature,
            "top_p": sampling.top_p,
        });
        if sampling.seed != 0 {
            body["seed"] = json!(sampling.seed);
        }
        let response = self
            .apply_headers(
                self.client
                    .post(url)
                    .header("x-bicycle-affinity", session_id)
                    .json(&body),
            )
            .send()
            .await
            .map_err(|err| KbUpstreamError {
                status: 502,
                kind: "server_error".into(),
                message: err.to_string(),
                param: None,
                code: Some("router_unreachable".into()),
            })?;
        let status = response.status();
        if !status.is_success() {
            let text = response.text().await.unwrap_or_default();
            return Err(upstream_error(status.as_u16(), &text));
        }
        let (tx, rx) = mpsc::channel::<KbPumpEvent>(64);
        tokio::spawn(async move {
            let mut stream = response.bytes_stream();
            let mut buffer = String::new();
            let mut prompt_tokens = 0u32;
            let mut completion_tokens = 0u32;
            loop {
                let item = tokio::select! {
                    biased;
                    _ = tx.closed() => {
                        // Dropping the response closes the Router SSE connection
                        // so the worker generation is cancelled.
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
                        let _ = tx
                            .send(KbPumpEvent::Failed {
                                code: 502,
                                message: err.to_string(),
                            })
                            .await;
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
                        let usage = openai::usage(prompt_tokens, completion_tokens);
                        let _ = tx.send(KbPumpEvent::Finished { usage }).await;
                        return;
                    }
                    let Ok(value) = serde_json::from_str::<Value>(data) else {
                        continue;
                    };
                    if let Some(err) = value.get("error").filter(|err| !err.is_null()) {
                        let message = err
                            .get("message")
                            .and_then(Value::as_str)
                            .or_else(|| err.as_str())
                            .unwrap_or("router stream error")
                            .to_owned();
                        let code = err.get("status").and_then(Value::as_u64).unwrap_or(502) as i32;
                        let _ = tx.send(KbPumpEvent::Failed { code, message }).await;
                        return;
                    }
                    if let Some(usage) = value.get("usage").filter(|usage| !usage.is_null()) {
                        prompt_tokens = usage
                            .get("prompt_tokens")
                            .and_then(Value::as_u64)
                            .unwrap_or(prompt_tokens as u64)
                            as u32;
                        completion_tokens = usage
                            .get("completion_tokens")
                            .and_then(Value::as_u64)
                            .unwrap_or(completion_tokens as u64)
                            as u32;
                    }
                    if let Some(text) = value
                        .get("choices")
                        .and_then(Value::as_array)
                        .and_then(|choices| choices.first())
                        .and_then(|choice| choice.get("delta"))
                        .and_then(|delta| delta.get("content"))
                        .and_then(Value::as_str)
                        .filter(|text| !text.is_empty())
                        && tx.send(KbPumpEvent::Token(text.to_owned())).await.is_err()
                    {
                        drop(stream);
                        return;
                    }
                }
            }
            let usage = openai::usage(prompt_tokens, completion_tokens);
            let _ = tx.send(KbPumpEvent::Finished { usage }).await;
        });
        Ok(HttpKbGeneration { rx })
    }
}
