//! End-to-end correlation: HTTP `x-request-id` -> Router dispatch -> gRPC
//! `RouterMessage.trace_id` -> Worker engine `GenerateInput.trace_id`.

mod common;

use common::{ScriptedEngine, install_repo_model, temp_dir, wait_for};
use std::{sync::Arc, time::Duration};

use axum::{
    body::Body,
    http::{Request, StatusCode, header},
};
use bicycle_router::{
    api::build_router,
    config::{RepoConfig, RouterConfig},
    control::access::pairing::PairingManager,
    control::models::downloader::DownloadManager,
    control::models::repo::ModelRepository,
    control::nodes::registry::DeviceRegistry,
    control::nodes::scheduler::Scheduler,
    control::nodes::worker_link::{ConnectionManager, WorkerLink},
    conversations::store::SessionStore,
    state::AppState,
};
use bicycle_worker_core::session::{Session, SessionConfig};
use serde_json::json;
use tokio::sync::Mutex as AsyncMutex;
use tokio_stream::wrappers::TcpListenerStream;
use tower::ServiceExt;

const MODEL: &str = "mock-model";

async fn post_chat(
    app: &axum::Router,
    request_id: Option<&str>,
) -> (StatusCode, Option<String>, String) {
    let mut builder = Request::builder()
        .method("POST")
        .uri("/v1/chat/completions")
        .header(header::CONTENT_TYPE, "application/json");
    if let Some(request_id) = request_id {
        builder = builder.header("x-request-id", request_id);
    }
    let body = json!({
        "model": MODEL,
        "messages": [{ "role": "user", "content": "hi" }]
    });
    let response = app
        .clone()
        .oneshot(builder.body(Body::from(body.to_string())).unwrap())
        .await
        .unwrap();
    let status = response.status();
    let response_id = response
        .headers()
        .get("x-request-id")
        .and_then(|value| value.to_str().ok())
        .map(str::to_owned);
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    (
        status,
        response_id,
        String::from_utf8_lossy(&bytes).into_owned(),
    )
}

#[tokio::test]
async fn http_request_id_reaches_the_worker_engine() {
    let dir = temp_dir("trace-e2e");
    let repo_root = dir.join("repo");
    install_repo_model(&repo_root, MODEL);

    let pairing = Arc::new(PairingManager::load_or_create(&dir, "Test-PC").unwrap());
    let pairing_secret = pairing.pairing_secret().0;
    let registry = Arc::new(std::sync::Mutex::new(
        DeviceRegistry::load(dir.join("devices.json")).unwrap(),
    ));
    let scheduler = Arc::new(AsyncMutex::new(Scheduler::default()));
    let link = WorkerLink::new(pairing.clone(), registry.clone(), scheduler.clone());
    let connections: ConnectionManager = link.connections.clone();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        tonic::transport::Server::builder()
            .add_service(link.into_server())
            .serve_with_incoming(TcpListenerStream::new(listener))
            .await
            .unwrap();
    });

    let engine = ScriptedEngine::new(&["ok"]);
    let traces = engine.traces();
    let mut session_config = SessionConfig::new(format!("http://{addr}"), "phone-1", "", "Pixel");
    session_config.pairing_secret = pairing_secret;
    session_config.installed_models = vec![MODEL.into()];
    let session = Session::new(session_config, Box::new(engine));
    let worker = tokio::spawn(session.run());

    wait_for(|| async { connections.is_online("phone-1").await }).await;
    wait_for(|| async {
        scheduler
            .lock()
            .await
            .worker("phone-1")
            .is_some_and(|w| w.can_serve(MODEL))
    })
    .await;

    let config = RouterConfig {
        data_dir: dir.clone(),
        repo: RepoConfig {
            path: repo_root,
            max_size_gb: 1,
            local_dirs: Vec::new(),
        },
        ..RouterConfig::default()
    };
    let repo = Arc::new(ModelRepository::open(dir.join("repo")).unwrap());
    let downloads = DownloadManager::new(repo.clone(), 1).unwrap();
    let app = build_router(AppState {
        config: Arc::new(config),
        repo,
        registry,
        workers: connections,
        scheduler,
        pairing,
        control_token: None,
        api_keys: Arc::new(bicycle_router::control::access::api_keys::ApiKeyStore::in_memory()),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        kb: Arc::new(bicycle_kb::KbStore::open_in_memory().await.unwrap()),
        runtimes: Default::default(),
        downloads,
    });

    // Explicit client-supplied request id is forwarded verbatim.
    let (status, response_id, body) = post_chat(&app, Some("trace-e2e-123")).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(response_id.as_deref(), Some("trace-e2e-123"));
    assert!(
        wait_until_trace(&traces, "trace-e2e-123").await,
        "worker engine did not receive the HTTP trace id; got {:?}",
        traces.lock().unwrap()
    );

    // A generated request id is also forwarded and returned to the client.
    let (status, response_id, body) = post_chat(&app, None).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let generated = response_id.expect("router must assign x-request-id");
    assert!(!generated.is_empty());
    assert!(
        wait_until_trace(&traces, &generated).await,
        "worker engine did not receive generated trace id {generated:?}; got {:?}",
        traces.lock().unwrap()
    );

    worker.abort();
    let _ = worker.await;
    std::fs::remove_dir_all(dir).unwrap();
}

async fn wait_until_trace(
    traces: &std::sync::Arc<std::sync::Mutex<Vec<String>>>,
    want: &str,
) -> bool {
    for _ in 0..300 {
        if traces.lock().unwrap().iter().any(|id| id == want) {
            return true;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    false
}
