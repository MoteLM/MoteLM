//! Knowledge base service API against a mock Router `/v1` HTTP server.

#![cfg(feature = "service")]

use std::{
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};

use axum::{
    Json, Router,
    body::Body,
    extract::State,
    http::{HeaderMap, Request, StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use bicycle_kb::KbStore;
use bicycle_kb::server::{
    api::build_router, config::KbConfig, host::HttpKbHost, state::KbState, token::KbToken,
};
use serde_json::{Value, json};
use tower::ServiceExt as _;

const MODEL: &str = "mock-model";
const EMBED_MODEL: &str = "mock-embed-model";

fn temp_dir(name: &str) -> PathBuf {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-kb-service-{name}-{}-{nanos}-{}",
        std::process::id(),
        COUNTER.fetch_add(1, Ordering::Relaxed)
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[derive(Debug, Clone)]
struct RecordedRequest {
    path: String,
    model: String,
    authorization: Option<String>,
    request_id: Option<String>,
    affinity: Option<String>,
}

struct MockRouterState {
    requests: Mutex<Vec<RecordedRequest>>,
}

fn embedding_for(text: &str) -> Vec<f32> {
    if text.contains("年假") {
        vec![1.0, 0.0, 0.0, 0.0]
    } else if text.contains("报销") {
        vec![0.0, 1.0, 0.0, 0.0]
    } else {
        vec![0.7, 0.3, 0.0, 0.0]
    }
}

async fn mock_models() -> Json<Value> {
    Json(json!({
        "object": "list",
        "data": [
            { "id": MODEL, "object": "model", "model_type": "chat" },
            { "id": EMBED_MODEL, "object": "model", "model_type": "embedding" },
            { "id": "auto", "object": "model", "model_type": "chat" }
        ],
        "has_more": false
    }))
}

async fn mock_embeddings(
    State(state): State<Arc<MockRouterState>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    let model = body["model"].as_str().unwrap_or_default().to_owned();
    let header = |name: &str| {
        headers
            .get(name)
            .and_then(|value| value.to_str().ok())
            .map(str::to_owned)
    };
    state.requests.lock().unwrap().push(RecordedRequest {
        path: "/v1/embeddings".into(),
        model: model.clone(),
        authorization: header("authorization"),
        request_id: header("x-request-id"),
        affinity: header("x-bicycle-affinity"),
    });
    let inputs: Vec<String> = match &body["input"] {
        Value::String(text) => vec![text.clone()],
        Value::Array(values) => values
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect(),
        _ => Vec::new(),
    };
    let data: Vec<Value> = inputs
        .iter()
        .enumerate()
        .map(|(index, text)| {
            json!({
                "object": "embedding",
                "index": index,
                "embedding": embedding_for(text)
            })
        })
        .collect();
    Json(json!({
        "object": "list",
        "model": model,
        "data": data,
        "usage": { "prompt_tokens": inputs.len(), "total_tokens": inputs.len() }
    }))
    .into_response()
}

async fn mock_chat(
    State(state): State<Arc<MockRouterState>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    let model = body["model"].as_str().unwrap_or_default().to_owned();
    let header = |name: &str| {
        headers
            .get(name)
            .and_then(|value| value.to_str().ok())
            .map(str::to_owned)
    };
    state.requests.lock().unwrap().push(RecordedRequest {
        path: "/v1/chat/completions".into(),
        model: model.clone(),
        authorization: header("authorization"),
        request_id: header("x-request-id"),
        affinity: header("x-bicycle-affinity"),
    });
    let stream = body["stream"].as_bool().unwrap_or(false);
    if stream {
        let chunks = [
            json!({
                "id": "chatcmpl-mock",
                "object": "chat.completion.chunk",
                "created": 1,
                "model": model,
                "choices": [{ "index": 0, "delta": { "content": "Hello from mock!" }, "finish_reason": null }]
            }),
            json!({
                "id": "chatcmpl-mock",
                "object": "chat.completion.chunk",
                "created": 1,
                "model": model,
                "choices": [{ "index": 0, "delta": {}, "finish_reason": "stop" }]
            }),
            json!({
                "id": "chatcmpl-mock",
                "object": "chat.completion.chunk",
                "created": 1,
                "model": model,
                "choices": [],
                "usage": { "prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8 }
            }),
        ];
        let mut sse = String::new();
        for chunk in chunks {
            sse.push_str(&format!("data: {chunk}\n\n"));
        }
        sse.push_str("data: [DONE]\n\n");
        Response::builder()
            .status(StatusCode::OK)
            .header("content-type", "text/event-stream")
            .header("x-bicycle-device-id", "phone-1")
            .header("x-bicycle-model-id", model)
            .body(Body::from(sse))
            .unwrap()
    } else {
        Json(json!({
            "id": "chatcmpl-mock",
            "object": "chat.completion",
            "created": 1,
            "model": model,
            "choices": [{
                "index": 0,
                "message": { "role": "assistant", "content": "Hello from mock!" },
                "finish_reason": "stop"
            }],
            "usage": { "prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8 }
        }))
        .into_response()
    }
}

struct MockRouter {
    url: String,
    state: Arc<MockRouterState>,
    task: tokio::task::JoinHandle<()>,
}

impl MockRouter {
    async fn start() -> Self {
        let state = Arc::new(MockRouterState {
            requests: Mutex::new(Vec::new()),
        });
        let app = Router::new()
            .route("/v1/models", get(mock_models))
            .route("/v1/embeddings", post(mock_embeddings))
            .route("/v1/chat/completions", post(mock_chat))
            .with_state(state.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let task = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        Self {
            url: format!("http://{addr}"),
            state,
            task,
        }
    }

    fn requests(&self) -> Vec<RecordedRequest> {
        self.state.requests.lock().unwrap().clone()
    }
}

impl Drop for MockRouter {
    fn drop(&mut self) {
        self.task.abort();
    }
}

async fn call(
    app: &Router,
    method: &str,
    uri: &str,
    token: Option<&str>,
    request_id: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let mut request = Request::builder().method(method).uri(uri);
    if let Some(token) = token {
        request = request.header(header::AUTHORIZATION, format!("Bearer {token}"));
    }
    if let Some(request_id) = request_id {
        request = request.header("x-request-id", request_id);
    }
    let body = match body {
        Some(value) => {
            request = request.header(header::CONTENT_TYPE, "application/json");
            Body::from(serde_json::to_vec(&value).unwrap())
        }
        None => Body::empty(),
    };
    let response = app
        .clone()
        .oneshot(request.body(body).unwrap())
        .await
        .unwrap();
    let status = response.status();
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    let value = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap_or(Value::Null)
    };
    (status, value)
}

#[tokio::test]
async fn kb_service_ingest_search_and_answer_over_router_http() {
    let dir = temp_dir("e2e");
    let router = MockRouter::start().await;
    let mut config = KbConfig::default();
    config.data_dir = dir.clone();
    config.router_url = router.url.clone();
    config.router_api_key = "sk-router-test".into();
    config.embedding_model = EMBED_MODEL.into();
    let host = Arc::new(HttpKbHost::new(&config));
    host.refresh_catalog().await.unwrap();
    let state = KbState {
        config: Arc::new(config),
        store: Arc::new(KbStore::open_in_memory().await.unwrap()),
        host,
        token: KbToken::new("kb-token-test").unwrap(),
    };
    let app = build_router(state);
    let token = Some("kb-token-test");

    // /healthz is public; KB endpoints require the independent KB token.
    let (status, _) = call(&app, "GET", "/healthz", None, None, None).await;
    assert_eq!(status, StatusCode::OK);
    for uri in ["/control/kb/collections", "/v1/kb/query"] {
        let (status, _) = call(
            &app,
            if uri.contains("query") { "POST" } else { "GET" },
            uri,
            None,
            None,
            if uri.contains("query") {
                Some(json!({ "model": MODEL, "collection_id": "x", "query": "x" }))
            } else {
                None
            },
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{uri}");
    }

    // Chat models are rejected as embedding models.
    let (status, _) = call(
        &app,
        "POST",
        "/control/kb/collections",
        token,
        None,
        Some(json!({ "name": "错误模型", "embedding_model": MODEL })),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);

    // Explicit embedding model + auto/omitted bind the configured default.
    let (status, collection) = call(
        &app,
        "POST",
        "/control/kb/collections",
        token,
        None,
        Some(json!({ "name": "员工手册", "embedding_model": EMBED_MODEL })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{collection}");
    let collection_id = collection["id"].as_str().unwrap().to_owned();
    for body in [
        json!({ "name": "默认一" }),
        json!({ "name": "默认二", "embedding_model": "" }),
        json!({ "name": "默认三", "embedding_model": "auto" }),
    ] {
        let (status, created) = call(
            &app,
            "POST",
            "/control/kb/collections",
            token,
            None,
            Some(body),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{created}");
        assert_eq!(created["embedding_model"], EMBED_MODEL);
    }

    // Ingest a Markdown document; chunks are embedded via Router /v1/embeddings.
    let content = "# 年假制度\n\n员工每年享有 10 天带薪年假。\n\n\
                   # 报销流程\n\n发票需在 30 天内提交，逾期不予受理。";
    let (status, document) = call(
        &app,
        "POST",
        &format!("/control/kb/collections/{collection_id}/documents"),
        token,
        Some("trace-kb-ingest"),
        Some(json!({ "name": "员工手册.md", "content": content })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{document}");
    let document_id = document["id"].as_str().unwrap().to_owned();

    let (status, chunks) = call(
        &app,
        "GET",
        &format!("/control/kb/documents/{document_id}/chunks"),
        token,
        None,
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{chunks}");
    assert!(
        chunks
            .as_array()
            .unwrap()
            .iter()
            .any(|chunk| chunk["text"].as_str().unwrap().contains("年假"))
    );

    // Retrieval and cited answer.
    let (status, hits) = call(
        &app,
        "POST",
        &format!("/control/kb/collections/{collection_id}/search"),
        token,
        None,
        Some(json!({ "query": "年假有几天", "top_k": 2 })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{hits}");
    let hits = hits["hits"].as_array().unwrap();
    assert!(!hits.is_empty());
    assert_eq!(hits[0]["document_name"], "员工手册.md");
    let retrieved = hits.len();

    let (status, answer) = call(
        &app,
        "POST",
        "/v1/kb/query",
        token,
        Some("trace-kb-query"),
        Some(json!({
            "model": MODEL,
            "collection_id": collection_id,
            "query": "年假有几天",
            "top_k": 2
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{answer}");
    assert_eq!(answer["answer"], "Hello from mock!");
    assert_eq!(answer["usage"]["prompt_tokens"], 5);
    assert_eq!(answer["citations"].as_array().unwrap().len(), retrieved);
    assert_eq!(answer["citations"][0]["document_name"], "员工手册.md");

    let (status, console_answer) = call(
        &app,
        "POST",
        "/control/kb/query",
        token,
        None,
        Some(json!({
            "model": MODEL,
            "collection_id": collection_id,
            "query": "年假有几天",
            "top_k": 2
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{console_answer}");
    assert_eq!(console_answer["answer"], "Hello from mock!");

    // Unknown collection and empty query errors.
    let (status, _) = call(
        &app,
        "POST",
        "/v1/kb/query",
        token,
        None,
        Some(json!({ "model": MODEL, "collection_id": "kb_missing", "query": "x" })),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let (status, _) = call(
        &app,
        "POST",
        "/v1/kb/query",
        token,
        None,
        Some(json!({ "model": MODEL, "collection_id": collection_id, "query": " " })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    // Router saw the runtime API key and trace; chat used scheduler affinity.
    let requests = router.requests();
    assert!(
        requests
            .iter()
            .any(|request| request.path == "/v1/embeddings")
    );
    let chat = requests
        .iter()
        .filter(|request| request.path == "/v1/chat/completions")
        .next()
        .expect("chat request");
    assert_eq!(chat.model, MODEL);
    assert_eq!(chat.authorization.as_deref(), Some("Bearer sk-router-test"));
    assert_eq!(
        chat.request_id.as_deref(),
        Some("trace-kb-query"),
        "KB service should propagate the incoming x-request-id to Router"
    );
    assert!(chat.affinity.is_some());
    let embed = requests
        .iter()
        .find(|request| request.path == "/v1/embeddings")
        .unwrap();
    assert_eq!(embed.model, EMBED_MODEL);
    assert_eq!(
        embed.authorization.as_deref(),
        Some("Bearer sk-router-test")
    );

    // Delete document + collection.
    let (status, _) = call(
        &app,
        "DELETE",
        &format!("/control/kb/documents/{document_id}"),
        token,
        None,
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (_, collections) = call(&app, "GET", "/control/kb/collections", token, None, None).await;
    assert_eq!(collections.as_array().unwrap().len(), 4);
    let (status, _) = call(
        &app,
        "DELETE",
        &format!("/control/kb/collections/{collection_id}"),
        token,
        None,
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let _ = std::fs::remove_dir_all(dir);
}
