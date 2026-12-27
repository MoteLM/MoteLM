//! Agent service API, HTTP provider, cascade and legacy migration tests.

use std::{
    collections::VecDeque,
    convert::Infallible,
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Json, Router,
    body::Body,
    extract::State,
    http::{HeaderMap, Request, StatusCode, header},
    response::{IntoResponse, Response},
    routing::post,
};
use bicycle_agent::{
    api::build_router,
    config::{AgentConfig, WorkspaceConfig},
    service::SessionRuntimes,
    state::AgentState,
    store::{LegacyImportReport, SessionStore, import_legacy_sessions},
    token::AgentToken,
};
use serde_json::{Value, json};
use tokio_stream::wrappers::ReceiverStream;
use tower::ServiceExt as _;

fn temp_dir(name: &str) -> PathBuf {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-agent-test-{name}-{}-{nanos}-{}",
        std::process::id(),
        COUNTER.fetch_add(1, Ordering::Relaxed)
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn test_config(dir: &PathBuf) -> AgentConfig {
    AgentConfig {
        bind: "127.0.0.1".into(),
        port: 0,
        data_dir: dir.clone(),
        router_api_key: "sk-router-test".into(),
        ..AgentConfig::default()
    }
}

async fn state(dir: &PathBuf) -> AgentState {
    AgentState {
        config: Arc::new(test_config(dir)),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        runtimes: SessionRuntimes::default(),
        token: AgentToken::new("agent-token-test").unwrap(),
    }
}

async fn call(
    app: &Router,
    method: &str,
    uri: &str,
    token: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let mut request = Request::builder().method(method).uri(uri);
    if let Some(token) = token {
        request = request.header(header::AUTHORIZATION, format!("Bearer {token}"));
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

async fn send_message(
    app: &Router,
    token: &str,
    session_id: &str,
    content: &str,
    request_id: &str,
) -> (StatusCode, Vec<Value>) {
    let request = Request::builder()
        .method("POST")
        .uri(format!("/control/sessions/{session_id}/messages"))
        .header(header::AUTHORIZATION, format!("Bearer {token}"))
        .header(header::CONTENT_TYPE, "application/json")
        .header("x-request-id", request_id)
        .body(Body::from(json!({ "content": content }).to_string()))
        .unwrap();
    let response = app.clone().oneshot(request).await.unwrap();
    let status = response.status();
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    let events = String::from_utf8_lossy(&bytes)
        .lines()
        .filter_map(|line| line.strip_prefix("data: "))
        .filter(|data| *data != "[DONE]")
        .map(|data| serde_json::from_str::<Value>(data).unwrap())
        .collect();
    (status, events)
}

fn sse_tokens(events: &[Value]) -> String {
    events
        .iter()
        .filter(|event| event["type"] == "token")
        .map(|event| event["text"].as_str().unwrap_or_default())
        .collect()
}

// ---------------------------------------------------------------- mock Router

#[derive(Debug, Clone)]
struct RecordedRequest {
    model: String,
    messages: Vec<Value>,
    affinity: Option<String>,
    request_id: Option<String>,
    api_key: Option<String>,
}

struct MockRouterState {
    replies: Mutex<VecDeque<String>>,
    requests: Mutex<Vec<RecordedRequest>>,
    slow_stream: bool,
    disconnected: AtomicBool,
}

async fn mock_chat(
    State(state): State<Arc<MockRouterState>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    let header_value = |name: &str| {
        headers
            .get(name)
            .and_then(|value| value.to_str().ok())
            .map(str::to_owned)
    };
    let model = body["model"].as_str().unwrap_or("mock-model").to_owned();
    let messages = body["messages"].as_array().cloned().unwrap_or_default();
    state.requests.lock().unwrap().push(RecordedRequest {
        model: model.clone(),
        messages,
        affinity: header_value("x-bicycle-affinity"),
        request_id: header_value("x-request-id"),
        api_key: header_value("authorization"),
    });
    let reply = state
        .replies
        .lock()
        .unwrap()
        .pop_front()
        .unwrap_or_else(|| "默认回复".to_owned());
    let stream = body["stream"].as_bool().unwrap_or(false);
    let mut builder = Response::builder()
        .status(StatusCode::OK)
        .header("x-bicycle-device-id", "phone-1")
        .header("x-bicycle-model-id", model.clone())
        .header("x-bicycle-request-id", format!("req-{}", model));
    if stream && state.slow_stream {
        let state = state.clone();
        let (tx, rx) = tokio::sync::mpsc::channel::<Result<String, Infallible>>(4);
        tokio::spawn(async move {
            let chunk = json!({
                "id": "chatcmpl-mock",
                "object": "chat.completion.chunk",
                "created": 1,
                "model": "mock-model",
                "choices": [{ "index": 0, "delta": { "content": "x" }, "finish_reason": null }]
            });
            let frame = format!("data: {chunk}\n\n");
            loop {
                if tx.send(Ok(frame.clone())).await.is_err() {
                    state.disconnected.store(true, Ordering::Relaxed);
                    return;
                }
                tokio::time::sleep(Duration::from_millis(40)).await;
            }
        });
        return builder
            .header("content-type", "text/event-stream")
            .body(Body::from_stream(ReceiverStream::new(rx)))
            .unwrap();
    }
    if stream {
        let chars: Vec<char> = reply.chars().collect();
        let split = (chars.len() / 2).max(1);
        let first: String = chars.iter().take(split).collect();
        let second: String = chars.iter().skip(split).collect();
        let mut sse = String::new();
        for piece in [first, second] {
            if !piece.is_empty() {
                let chunk = json!({
                    "id": "chatcmpl-mock",
                    "object": "chat.completion.chunk",
                    "created": 1,
                    "model": model,
                    "choices": [{ "index": 0, "delta": { "content": piece }, "finish_reason": null }]
                });
                sse.push_str(&format!("data: {chunk}\n\n"));
            }
        }
        let done_chunk = json!({
            "id": "chatcmpl-mock",
            "object": "chat.completion.chunk",
            "created": 1,
            "model": model,
            "choices": [{ "index": 0, "delta": {}, "finish_reason": "stop" }]
        });
        sse.push_str(&format!("data: {done_chunk}\n\n"));
        let usage_chunk = json!({
            "id": "chatcmpl-mock",
            "object": "chat.completion.chunk",
            "created": 1,
            "model": model,
            "choices": [],
            "usage": { "prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8 }
        });
        sse.push_str(&format!("data: {usage_chunk}\n\n"));
        sse.push_str("data: [DONE]\n\n");
        builder = builder.header("content-type", "text/event-stream");
        builder.body(Body::from(sse)).unwrap()
    } else {
        let response = json!({
            "id": "chatcmpl-mock",
            "object": "chat.completion",
            "created": 1,
            "model": model,
            "choices": [{
                "index": 0,
                "message": { "role": "assistant", "content": reply },
                "finish_reason": "stop"
            }],
            "usage": { "prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8 }
        });
        Json(response).into_response()
    }
}

struct MockRouter {
    url: String,
    state: Arc<MockRouterState>,
    task: tokio::task::JoinHandle<()>,
}

impl MockRouter {
    async fn start_with(replies: &[&str], slow_stream: bool) -> Self {
        let state = Arc::new(MockRouterState {
            replies: Mutex::new(replies.iter().map(|reply| (*reply).to_owned()).collect()),
            requests: Mutex::new(Vec::new()),
            slow_stream,
            disconnected: AtomicBool::new(false),
        });
        let app = Router::new()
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

    async fn start(replies: &[&str]) -> Self {
        Self::start_with(replies, false).await
    }

    async fn start_slow() -> Self {
        Self::start_with(&[], true).await
    }

    fn disconnected(&self) -> bool {
        self.state.disconnected.load(Ordering::Relaxed)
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

// ---------------------------------------------------------------- tests

#[tokio::test]
async fn sessions_agents_and_workspace_api_with_independent_token() {
    let dir = temp_dir("api");
    let external = temp_dir("external");
    let mut config = test_config(&dir);
    config.workspace = WorkspaceConfig {
        roots: vec![external.clone()],
    };
    std::fs::create_dir_all(dir.join("workspace/docs")).unwrap();
    std::fs::write(dir.join("workspace/notes.txt"), "年假 10 天").unwrap();
    std::fs::write(external.join("outside.txt"), "outside").unwrap();

    let state = AgentState {
        config: Arc::new(config),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        runtimes: SessionRuntimes::default(),
        token: AgentToken::new("agent-token-test").unwrap(),
    };
    let app = build_router(state);

    // Auth is required and the independent token is enforced.
    let (status, _) = call(&app, "GET", "/control/agents", None, None).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let (status, _) = call(&app, "GET", "/control/agents", Some("wrong"), None).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // Seeded profiles.
    let (status, list) = call(
        &app,
        "GET",
        "/control/agents",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let list = list.as_array().unwrap();
    assert_eq!(list[0]["id"], "default");
    assert!(list.iter().any(|profile| profile["id"] == "tools"));

    // Create a profile and bind a session to it.
    let (status, created) = call(
        &app,
        "POST",
        "/control/agents",
        Some("agent-token-test"),
        Some(json!({ "id": "reviewer", "name": "代码审查", "max_tool_rounds": 3 })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(created["id"], "reviewer");

    let (status, session) = call(
        &app,
        "POST",
        "/control/sessions",
        Some("agent-token-test"),
        Some(json!({
            "model_id": "mock-model",
            "title": "问候",
            "workspace": "docs",
            "agent_id": "reviewer"
        })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED, "{session}");
    let session_id = session["id"].as_str().unwrap().to_owned();
    assert_eq!(session["agent_id"], "reviewer");
    assert_eq!(session["workspace"], "docs");

    let (status, updated) = call(
        &app,
        "PATCH",
        &format!("/control/sessions/{session_id}"),
        Some("agent-token-test"),
        Some(json!({ "title": "新标题", "model_id": "other-model" })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(updated["title"], "新标题");
    assert_eq!(updated["model_id"], "other-model");

    let (status, detail) = call(
        &app,
        "GET",
        &format!("/control/sessions/{session_id}"),
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(detail["session"]["id"], session_id);

    // Workspace endpoints live on the Agent service too.
    let (status, listing) = call(
        &app,
        "GET",
        "/control/workspace",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{listing}");
    let paths: Vec<&str> = listing["files"]
        .as_array()
        .unwrap()
        .iter()
        .map(|file| file["path"].as_str().unwrap())
        .collect();
    assert_eq!(paths, vec!["notes.txt"], "{paths:?}");

    let (status, file) = call(
        &app,
        "GET",
        "/control/workspace/file?path=notes.txt",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{file}");
    assert_eq!(file["content"], "年假 10 天");

    let (status, dirs) = call(
        &app,
        "GET",
        "/control/workspace/dirs",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{dirs}");
    let dir_values: Vec<&str> = dirs["directories"]
        .as_array()
        .unwrap()
        .iter()
        .map(|dir| dir["value"].as_str().unwrap())
        .collect();
    let external_path = external.canonicalize().unwrap();
    assert!(dir_values.contains(&""), "{dir_values:?}");
    assert!(dir_values.contains(&"docs"), "{dir_values:?}");
    assert!(
        dir_values.contains(&external_path.to_str().unwrap()),
        "{dir_values:?}"
    );

    // Bind a new external root at runtime and persist it in agent.db.
    let added = temp_dir("added-root");
    let (status, root) = call(
        &app,
        "POST",
        "/control/workspace/roots",
        Some("agent-token-test"),
        Some(json!({ "path": added.display().to_string() })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{root}");
    assert_eq!(
        root["root"],
        added.canonicalize().unwrap().display().to_string()
    );

    // V1 alias also works.
    let (status, page) = call(
        &app,
        "GET",
        "/control/v1/sessions",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(page["sessions"].as_array().unwrap().len(), 1);

    // Delete session and profile.
    let (status, _) = call(
        &app,
        "DELETE",
        &format!("/control/sessions/{session_id}"),
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, _) = call(
        &app,
        "DELETE",
        "/control/agents/reviewer",
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let _ = std::fs::remove_dir_all(dir);
    let _ = std::fs::remove_dir_all(external);
    let _ = std::fs::remove_dir_all(added);
}

#[tokio::test]
async fn agent_tool_turn_streams_via_http_with_trace_and_affinity() {
    let dir = temp_dir("tools");
    std::fs::create_dir_all(dir.join("workspace")).unwrap();
    std::fs::write(
        dir.join("workspace/notes.txt"),
        "项目密钥是 7391\n普通说明文字。\n",
    )
    .unwrap();
    let router = MockRouter::start(&[
        r#"{"action":"tool","name":"read_file","arguments":{"path":"notes.txt"}}"#,
        r#"{"action":"final","content":"文件里的密钥是 7391。"}"#,
        r#"{"action":"final","content":"刚才查到的是 7391。"}"#,
    ])
    .await;

    let mut config = test_config(&dir);
    config.router_url = router.url.clone();
    let store = Arc::new(SessionStore::open(dir.join("agent.db")).await.unwrap());
    let state = AgentState {
        config: Arc::new(config),
        sessions: store.clone(),
        runtimes: SessionRuntimes::default(),
        token: AgentToken::new("agent-token-test").unwrap(),
    };
    let app = build_router(state);

    let (status, session) = call(
        &app,
        "POST",
        "/control/sessions",
        Some("agent-token-test"),
        Some(json!({ "model_id": "mock-model", "agent_id": "tools" })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let session_id = session["id"].as_str().unwrap().to_owned();

    let (status, events) = send_message(
        &app,
        "agent-token-test",
        &session_id,
        "读一下 notes.txt 里的密钥",
        "trace-agent-42",
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{events:?}");
    assert_eq!(sse_tokens(&events), "文件里的密钥是 7391。");
    let started = events
        .iter()
        .find(|event| event["type"] == "started")
        .expect("started event");
    assert_eq!(started["device_id"], "phone-1");
    assert_eq!(started["model_id"], "mock-model");
    assert_eq!(started["request_id"], "req-mock-model");
    assert!(
        events
            .iter()
            .any(|event| event["type"] == "tool_call" && event["name"] == "read_file")
    );
    assert!(
        events
            .iter()
            .any(|event| event["type"] == "tool_result" && event["ok"] == true)
    );
    let finished = events
        .iter()
        .find(|event| event["type"] == "finished")
        .expect("finished event");
    assert_eq!(finished["prompt_tokens"], 5);
    assert_eq!(finished["completion_tokens"], 3);
    assert!(events.iter().any(|event| event["type"] == "saved"));

    let requests = router.requests();
    assert_eq!(requests.len(), 2, "{requests:?}");
    for request in &requests {
        assert_eq!(request.model, "mock-model");
        assert_eq!(request.affinity.as_deref(), Some(session_id.as_str()));
        assert_eq!(request.request_id.as_deref(), Some("trace-agent-42"));
        assert_eq!(request.api_key.as_deref(), Some("Bearer sk-router-test"));
    }

    let stored = store.messages(&session_id).await.unwrap();
    assert_eq!(stored.len(), 2);
    assert_eq!(stored[1].content, "文件里的密钥是 7391。");
    assert_eq!(stored[1].status.as_str(), "complete");
    assert_eq!(stored[1].device_id.as_deref(), Some("phone-1"));
    assert_eq!(stored[1].prompt_tokens, Some(5));
    assert_eq!(stored[1].completion_tokens, Some(3));
    let trace: Value = serde_json::from_str(stored[1].tool_trace.as_deref().unwrap()).unwrap();
    assert_eq!(trace[0]["name"], "read_file");
    assert_eq!(trace[0]["ok"], true);
    assert!(trace[0]["output"].as_str().unwrap().contains("7391"));

    // Second turn reuses the cached Agent whose context carries evidence.
    let before = router.requests().len();
    let (status, events2) = send_message(
        &app,
        "agent-token-test",
        &session_id,
        "再确认一次密钥",
        "trace-agent-43",
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{events2:?}");
    assert_eq!(sse_tokens(&events2), "刚才查到的是 7391。");
    let requests = router.requests();
    let turn2 = &requests[before];
    assert_eq!(turn2.request_id.as_deref(), Some("trace-agent-43"));
    let prompt = serde_json::to_string(&turn2.messages).unwrap();
    assert!(prompt.contains("7391"), "{prompt}");

    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn cascade_escalates_slm_to_llm_over_http() {
    let dir = temp_dir("cascade");
    let router = MockRouter::start(&[
        r#"{"action":"final","content":"坏草稿"#,
        r#"{"action":"final","content":"依然未闭合"#,
        r#"{"action":"final","content":"LLM 给出的最终可靠答案"}"#,
    ])
    .await;
    let mut config = test_config(&dir);
    config.router_url = router.url.clone();
    config.slm_model = "slm-model".into();
    config.escalation_model = "big-model".into();
    let state = AgentState {
        config: Arc::new(config),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        runtimes: SessionRuntimes::default(),
        token: AgentToken::new("agent-token-test").unwrap(),
    };
    let app = build_router(state);

    let (status, session) = call(
        &app,
        "POST",
        "/control/sessions",
        Some("agent-token-test"),
        Some(json!({ "model_id": "auto", "agent_id": "tools" })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let session_id = session["id"].as_str().unwrap().to_owned();

    let (status, events) = send_message(
        &app,
        "agent-token-test",
        &session_id,
        "帮我看看工作区里有什么文件",
        "trace-cascade",
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{events:?}");
    assert!(
        events.iter().any(|event| event["type"] == "escalating"
            && event["from_model"] == "slm-model"
            && event["to_model"] == "big-model"),
        "{events:?}"
    );
    assert_eq!(sse_tokens(&events), "LLM 给出的最终可靠答案");
    let models: Vec<String> = router
        .requests()
        .into_iter()
        .map(|request| request.model)
        .collect();
    assert_eq!(models.first().map(String::as_str), Some("slm-model"));
    assert_eq!(models.last().map(String::as_str), Some("big-model"));

    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn legacy_sessions_db_is_imported_once_without_modifying_old_db() {
    let dir = temp_dir("migration");
    let legacy_path = dir.join("sessions.db");
    let legacy = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(
            sqlx::sqlite::SqliteConnectOptions::new()
                .filename(&legacy_path)
                .create_if_missing(true),
        )
        .await
        .unwrap();
    sqlx::query(
        "CREATE TABLE sessions (
            id TEXT PRIMARY KEY, model_id TEXT NOT NULL, title TEXT NOT NULL,
            metadata TEXT NOT NULL DEFAULT '{}', created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL, agent_id TEXT
        );
        CREATE TABLE messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,
            role TEXT NOT NULL, content TEXT NOT NULL, token_count INTEGER,
            created_at INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'complete',
            model_id TEXT, device_id TEXT, prompt_tokens INTEGER,
            completion_tokens INTEGER, finish_reason TEXT, error TEXT,
            tool_trace TEXT
        );
        CREATE TABLE agents (
            id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL DEFAULT '',
            system_prompt TEXT NOT NULL DEFAULT '', model_id TEXT,
            allowed_tools TEXT NOT NULL DEFAULT '[]', denied_tools TEXT NOT NULL DEFAULT '[]',
            max_tool_rounds INTEGER NOT NULL DEFAULT 4,
            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
        );
        CREATE TABLE workspace_roots (path TEXT PRIMARY KEY, created_at INTEGER NOT NULL);
        CREATE TABLE tool_audit (
            id INTEGER PRIMARY KEY AUTOINCREMENT, tool TEXT NOT NULL, arguments TEXT NOT NULL,
            ok INTEGER NOT NULL, outcome TEXT NOT NULL, elapsed_ms INTEGER NOT NULL,
            session_id TEXT, created_at INTEGER NOT NULL
        );",
    )
    .execute(&legacy)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO sessions (id, model_id, title, metadata, created_at, updated_at, agent_id)
         VALUES ('s1', 'mock-model', '历史会话', '{\"workspace\":\"docs\"}', 100, 200, 'tools');
         INSERT INTO messages (id, session_id, role, content, created_at, status, tool_trace)
         VALUES (1, 's1', 'user', '你好', 101, 'complete', NULL),
                (2, 's1', 'assistant', '你好！', 102, 'complete', '[]');
         INSERT INTO agents (id, name, description, system_prompt, allowed_tools, denied_tools, max_tool_rounds, created_at, updated_at)
         VALUES ('default', '自定义默认', '', '', '[]', '[]', 0, 10, 10),
                ('reviewer', '审查助手', '', '', '[]', '[]', 2, 11, 11);
         INSERT INTO workspace_roots (path, created_at) VALUES ('/tmp/external', 1);
         INSERT INTO tool_audit (tool, arguments, ok, outcome, elapsed_ms, session_id, created_at)
         VALUES ('read_file', '{}', 1, 'ok', 5, 's1', 103);",
    )
    .execute(&legacy)
    .await
    .unwrap();
    legacy.close().await;

    let before = std::fs::read(&legacy_path).unwrap();
    let store = SessionStore::open(dir.join("agent.db")).await.unwrap();

    let report = import_legacy_sessions(&store, &legacy_path).await.unwrap();
    assert_eq!(
        report,
        LegacyImportReport {
            already_done: false,
            no_legacy_db: false,
            sessions: 1,
            messages: 2,
            agents: 2,
            workspace_roots: 1,
            tool_audit: 1,
        }
    );
    assert_eq!(
        std::fs::read(&legacy_path).unwrap(),
        before,
        "legacy sessions.db must stay byte-for-byte unchanged"
    );

    let session = store.get("s1").await.unwrap().unwrap();
    assert_eq!(session.title, "历史会话");
    assert_eq!(session.workspace, "docs");
    assert_eq!(session.agent_id.as_deref(), Some("tools"));
    let messages = store.messages("s1").await.unwrap();
    assert_eq!(messages.len(), 2);
    assert_eq!(messages[1].content, "你好！");
    let profile = bicycle_llm::agent::store::AgentStore::new(store.pool())
        .get("default")
        .await
        .unwrap()
        .unwrap();
    assert_eq!(profile.name, "自定义默认");
    assert!(
        store
            .list_workspace_roots()
            .await
            .unwrap()
            .contains(&PathBuf::from("/tmp/external"))
    );

    // Second run is a no-op via the migration marker.
    let second = import_legacy_sessions(&store, &legacy_path).await.unwrap();
    assert!(second.already_done);
    assert_eq!(store.messages("s1").await.unwrap().len(), 2);

    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn stop_endpoint_reports_idle_sessions() {
    let dir = temp_dir("stop");
    let state = state(&dir).await;
    let app = build_router(state);
    let (_, session) = call(
        &app,
        "POST",
        "/control/sessions",
        Some("agent-token-test"),
        Some(json!({ "model_id": "mock-model" })),
    )
    .await;
    let session_id = session["id"].as_str().unwrap().to_owned();
    let (status, body) = call(
        &app,
        "POST",
        &format!("/control/sessions/{session_id}/stop"),
        Some("agent-token-test"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["stopped"], false);
    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn stop_cancels_inflight_turn_and_disconnects_router_stream() {
    let dir = temp_dir("stop-running");
    std::fs::create_dir_all(dir.join("workspace")).unwrap();
    let router = MockRouter::start_slow().await;
    let mut config = test_config(&dir);
    config.router_url = router.url.clone();
    let store = Arc::new(SessionStore::open(dir.join("agent.db")).await.unwrap());
    let state = AgentState {
        config: Arc::new(config),
        sessions: store.clone(),
        runtimes: SessionRuntimes::default(),
        token: AgentToken::new("agent-token-test").unwrap(),
    };
    let app = build_router(state);

    let (status, session) = call(
        &app,
        "POST",
        "/control/sessions",
        Some("agent-token-test"),
        Some(json!({ "model_id": "mock-model" })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let session_id = session["id"].as_str().unwrap().to_owned();

    let turn_app = app.clone();
    let turn_session = session_id.clone();
    let turn = tokio::spawn(async move {
        send_message(
            &turn_app,
            "agent-token-test",
            &turn_session,
            "slow stream",
            "trace-stop-running",
        )
        .await
    });

    // Let the turn start and stream at least one token before stopping.
    tokio::time::sleep(Duration::from_millis(150)).await;
    let mut stopped = false;
    for _ in 0..100 {
        tokio::time::sleep(Duration::from_millis(30)).await;
        let (status, body) = call(
            &app,
            "POST",
            &format!("/control/sessions/{session_id}/stop"),
            Some("agent-token-test"),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        if body["stopped"] == true {
            stopped = true;
            break;
        }
    }
    assert!(stopped, "running turn was never registered for stop");

    let (status, events) = turn.await.unwrap();
    assert_eq!(status, StatusCode::OK, "{events:?}");
    assert!(
        events
            .iter()
            .any(|event| event["type"] == "finished" && event["finish_reason"] == "cancelled"),
        "{events:?}"
    );

    // Dropping the provider completion stream closes the HTTP connection, and
    // the mock Router observes the client disconnect.
    let mut disconnected = false;
    for _ in 0..100 {
        if router.disconnected() {
            disconnected = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(disconnected, "cancelled turn did not close its Router stream");

    let stored = store.messages(&session_id).await.unwrap();
    assert!(
        stored
            .iter()
            .any(|message| message.role == "assistant" && message.status.as_str() == "partial"),
        "{stored:?}"
    );
    let _ = std::fs::remove_dir_all(dir);
}
