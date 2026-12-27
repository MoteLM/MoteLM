//! Router `/v1` extensions used by the PC Agent:
//! - `x-bicycle-affinity` binds scheduler/KV affinity without session persistence
//! - placement response headers describe the worker that served the request
//! - disconnecting the SSE client cancels the worker generation promptly

mod common;

use std::{
    path::PathBuf,
    sync::{
        Arc, Mutex as StdMutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use bicycle_protocol::config::LoadConfig;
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
    server::serve_http,
    state::AppState,
};
use bicycle_worker_core::{
    engine::{
        EmbedStats, Engine, EngineError, EngineToken, GenStart, GenStats, GenerateInput, MockEngine,
    },
    session::{Session, SessionConfig},
};
use serde_json::json;
use tokio::sync::Mutex as AsyncMutex;
use tokio_stream::wrappers::TcpListenerStream;

const MODEL: &str = "mock-model";

fn temp_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-agent-affinity-{name}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

struct SlowCancelEngine {
    inner: MockEngine,
    cancelled: Arc<AtomicBool>,
}

impl Engine for SlowCancelEngine {
    fn load(&mut self, model_id: &str, config: &LoadConfig) -> Result<(), EngineError> {
        self.inner.load(model_id, config)
    }
    fn unload(&mut self) {
        self.inner.unload();
    }
    fn warmup(&mut self) -> Result<(), EngineError> {
        self.inner.warmup()
    }
    fn generate(
        &mut self,
        input: GenerateInput<'_>,
        abort: &AtomicBool,
        on_start: &mut dyn FnMut(GenStart),
        on_token: &mut dyn FnMut(EngineToken) -> bool,
    ) -> Result<GenStats, EngineError> {
        if self.inner.active_model() != Some(input.model_id) {
            return Err(EngineError::ModelMissing(input.model_id.to_owned()));
        }
        on_start(GenStart {
            prompt_tokens: 8,
            reused_tokens: 0,
        });
        for index in 0..200u32 {
            if abort.load(Ordering::Relaxed) {
                self.cancelled.store(true, Ordering::Relaxed);
                return Err(EngineError::Cancelled);
            }
            if !on_token(EngineToken {
                token_id: index + 1,
                text: format!("tok{index} "),
            }) {
                break;
            }
            std::thread::sleep(Duration::from_millis(15));
        }
        Ok(GenStats {
            prompt_tokens: 8,
            completion_tokens: 200,
            ttft_ms: 1.0,
            decode_ms: 10.0,
            finish_reason: bicycle_protocol::v1::FinishReason::Stop,
        })
    }
    fn embed(
        &mut self,
        _input: bicycle_worker_core::engine::EmbedInput<'_>,
        _abort: &AtomicBool,
    ) -> Result<EmbedStats, EngineError> {
        Err(EngineError::Unsupported("no embed"))
    }
    fn active_model(&self) -> Option<&str> {
        self.inner.active_model()
    }
}

struct Fixture {
    url: String,
    sessions: Arc<SessionStore>,
    scheduler: Arc<AsyncMutex<Scheduler>>,
    cancelled: Arc<AtomicBool>,
    worker: tokio::task::JoinHandle<Result<(), bicycle_worker_core::session::SessionError>>,
    http: tokio::task::JoinHandle<anyhow::Result<()>>,
    dir: PathBuf,
}

impl Fixture {
    async fn stop(self) {
        self.worker.abort();
        let _ = self.worker.await;
        self.http.abort();
        let _ = self.http.await;
        let _ = std::fs::remove_dir_all(self.dir);
    }
}

async fn fixture(name: &str) -> Fixture {
    let dir = temp_dir(name);
    let repo_root = dir.join("repo");
    common::install_repo_model(&repo_root, MODEL);

    let pairing = Arc::new(PairingManager::load_or_create(&dir, "Test-PC").unwrap());
    let pairing_secret = pairing.pairing_secret().0;
    let registry = Arc::new(StdMutex::new(
        DeviceRegistry::load(dir.join("devices.json")).unwrap(),
    ));
    let scheduler = Arc::new(AsyncMutex::new(Scheduler::default()));
    let link = WorkerLink::new(pairing.clone(), registry.clone(), scheduler.clone());
    let connections: ConnectionManager = link.connections.clone();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let grpc_addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        tonic::transport::Server::builder()
            .add_service(link.into_server())
            .serve_with_incoming(TcpListenerStream::new(listener))
            .await
            .unwrap();
    });

    let cancelled = Arc::new(AtomicBool::new(false));
    let engine = SlowCancelEngine {
        inner: MockEngine::default(),
        cancelled: cancelled.clone(),
    };
    let mut session_config =
        SessionConfig::new(format!("http://{grpc_addr}"), "phone-1", "", "Pixel");
    session_config.pairing_secret = pairing_secret;
    session_config.installed_models = vec![MODEL.into()];
    let session = Session::new(session_config, Box::new(engine));
    let worker = tokio::spawn(session.run());

    common::wait_for(|| async { connections.is_online("phone-1").await }).await;
    common::wait_for(|| async {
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
    let sessions = Arc::new(SessionStore::open_in_memory().await.unwrap());
    let repo = Arc::new(ModelRepository::open(dir.join("repo")).unwrap());
    let downloads = DownloadManager::new(repo.clone(), 1).unwrap();
    let app = build_router(AppState {
        config: Arc::new(config),
        repo,
        registry,
        workers: connections,
        scheduler: scheduler.clone(),
        pairing,
        control_token: None,
        api_keys: Arc::new(bicycle_router::control::access::api_keys::ApiKeyStore::in_memory()),
        sessions: sessions.clone(),
        kb: Arc::new(bicycle_kb::KbStore::open_in_memory().await.unwrap()),
        runtimes: Default::default(),
        downloads,
    });
    let http_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let http_addr = http_listener.local_addr().unwrap();
    let http = tokio::spawn(async move { serve_http(app, http_listener, None).await });
    Fixture {
        url: format!("http://{http_addr}"),
        sessions,
        scheduler,
        cancelled,
        worker,
        http,
        dir,
    }
}

#[tokio::test]
async fn bicycle_affinity_header_skips_session_persistence_and_keeps_affinity() {
    let fixture = fixture("affinity").await;
    let client = reqwest::Client::new();
    let response = client
        .post(format!("{}/v1/chat/completions", fixture.url))
        .header("x-bicycle-affinity", "agent-session-1")
        .header("x-request-id", "trace-headers-1")
        .json(&json!({
            "model": MODEL,
            "messages": [{ "role": "user", "content": "hi" }]
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), reqwest::StatusCode::OK);
    assert_eq!(
        response
            .headers()
            .get("x-bicycle-device-id")
            .and_then(|v| v.to_str().ok()),
        Some("phone-1")
    );
    assert_eq!(
        response
            .headers()
            .get("x-bicycle-model-id")
            .and_then(|v| v.to_str().ok()),
        Some(MODEL)
    );
    assert!(
        response
            .headers()
            .get("x-bicycle-request-id")
            .and_then(|v| v.to_str().ok())
            .is_some_and(|id| !id.is_empty())
    );
    let body: serde_json::Value = response.json().await.unwrap();
    let content = body["choices"][0]["message"]["content"]
        .as_str()
        .unwrap_or_default();
    assert!(content.starts_with("tok0 "), "{content}");

    // The internal affinity header never creates Router session rows...
    assert!(
        fixture.sessions.list().await.unwrap().is_empty(),
        "x-bicycle-affinity must not persist a Router session"
    );
    // ...but still pins scheduler affinity across requests.
    assert!(
        fixture
            .scheduler
            .lock()
            .await
            .affinity
            .contains_key("agent-session-1"),
        "x-bicycle-affinity should bind scheduler affinity"
    );

    fixture.stop().await;
}

#[tokio::test]
async fn sse_disconnect_cancels_worker_generation() {
    let fixture = fixture("cancel").await;
    let client = reqwest::Client::new();
    let response = client
        .post(format!("{}/v1/chat/completions", fixture.url))
        .header("x-bicycle-affinity", "agent-session-cancel")
        .json(&json!({
            "model": MODEL,
            "stream": true,
            "messages": [{ "role": "user", "content": "long answer please" }]
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), reqwest::StatusCode::OK);
    let mut response = response;
    // Read at least one SSE frame, then simulate the Agent dropping the HTTP
    // connection (e.g. user pressed Stop).
    let first = tokio::time::timeout(Duration::from_secs(3), response.chunk())
        .await
        .expect("first SSE chunk")
        .unwrap();
    assert!(first.is_some(), "expected an initial SSE frame");
    drop(response);

    let mut cancelled = false;
    for _ in 0..300 {
        if fixture.cancelled.load(Ordering::Relaxed) {
            cancelled = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    assert!(
        cancelled,
        "Router should send Stop to the worker when the SSE client disconnects"
    );
    fixture.stop().await;
}
