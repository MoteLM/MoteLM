//! Integration tests for versioned `/control/v1/*` control-plane aliases and
//! structured `GET /healthz` version/protocol metadata.

use std::{
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Router,
    body::Body,
    http::{Request, StatusCode, header},
};
use bicycle_protocol::PROTOCOL_VERSION;
use bicycle_router::{
    api::build_router,
    config::{RepoConfig, RouterConfig},
    control::{
        access::{ControlToken, api_keys::ApiKeyStore, pairing::PairingManager},
        models::{downloader::DownloadManager, repo::ModelRepository},
        nodes::{
            registry::{DeviceEntry, DeviceRegistry},
            scheduler::Scheduler,
            worker_link::WorkerLink,
        },
    },
    conversations::store::SessionStore,
    state::AppState,
};
use bicycle_worker_core::{
    engine::MockEngine,
    session::{Session, SessionConfig},
};
use serde_json::{Value, json};
use sha2::Digest as _;
use tokio::sync::Mutex;
use tokio_stream::{StreamExt as _, wrappers::TcpListenerStream};
use tower::ServiceExt as _;

fn temp_dir(label: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-control-v1-{label}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

async fn wait_for(mut check: impl AsyncFnMut() -> bool) {
    for _ in 0..500 {
        if check().await {
            return;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    panic!("condition not met within 5s");
}

fn write_model(root: &Path, id: &str, bytes: &[u8]) {
    let dir = root.join("models").join(id);
    std::fs::create_dir_all(&dir).unwrap();
    let manifest = json!({
        "id": id,
        "display_name": "Mock Model",
        "family": "mock",
        "quant": "Q4_K_M",
        "params_b": 3.0,
        "file": "mock.gguf",
        "size_bytes": bytes.len(),
        "sha256": hex::encode(sha2::Sha256::digest(bytes)),
        "n_ctx_max": 4096,
        "n_ctx_default": 2048,
        "sources": [{ "kind": "local", "url": "unused.gguf" }]
    });
    std::fs::write(
        dir.join("manifest.json"),
        serde_json::to_string_pretty(&manifest).unwrap(),
    )
    .unwrap();
    std::fs::write(dir.join("mock.gguf"), bytes).unwrap();
}

fn write_pending_model(root: &Path, id: &str, bytes: &[u8], source: &Path) {
    let dir = root.join("models").join(id);
    std::fs::create_dir_all(&dir).unwrap();
    let manifest = json!({
        "id": id,
        "display_name": "Download Model",
        "family": "mock",
        "quant": "Q4_K_M",
        "file": "download.gguf",
        "size_bytes": bytes.len(),
        "sha256": hex::encode(sha2::Sha256::digest(bytes)),
        "n_ctx_max": 4096,
        "n_ctx_default": 2048,
        "sources": [{
            "kind": "local",
            "url": source.display().to_string(),
            "priority": 0
        }]
    });
    std::fs::write(
        dir.join("manifest.json"),
        serde_json::to_string_pretty(&manifest).unwrap(),
    )
    .unwrap();
}

async fn make_app(
    dir: &Path,
    api_key: Option<&str>,
    control_token: Option<ControlToken>,
) -> (Router, String) {
    let mut config = RouterConfig {
        bind: "127.0.0.1".into(),
        data_dir: dir.to_path_buf(),
        repo: RepoConfig {
            path: dir.join("repo"),
            max_size_gb: 1,
            local_dirs: Vec::new(),
        },
        ..RouterConfig::default()
    };
    config.api.key = api_key.map(str::to_owned);

    let pairing = Arc::new(PairingManager::load_or_create(dir, "Test-PC").unwrap());
    let pairing_token = pairing.identity().token.clone();
    let registry = Arc::new(std::sync::Mutex::new(
        DeviceRegistry::load(dir.join("devices.json")).unwrap(),
    ));
    let scheduler = Arc::new(Mutex::new(Scheduler::default()));
    let link = WorkerLink::new(pairing.clone(), registry.clone(), scheduler.clone());
    let repo = Arc::new(ModelRepository::open(config.repo.path.clone()).unwrap());
    let downloads = DownloadManager::new(repo.clone(), 1).unwrap();

    let app = build_router(AppState {
        config: Arc::new(config),
        repo,
        registry,
        workers: link.connections.clone(),
        scheduler,
        pairing,
        control_token,
        api_keys: Arc::new(ApiKeyStore::in_memory()),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        kb: Arc::new(bicycle_kb::KbStore::open_in_memory().await.unwrap()),
        runtimes: Default::default(),
        downloads,
    });
    (app, pairing_token)
}

async fn call_json(
    app: &Router,
    method: &str,
    uri: &str,
    token: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let mut req = Request::builder().method(method).uri(uri);
    if let Some(token) = token {
        req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
    }
    let body = match body {
        Some(value) => {
            req = req.header(header::CONTENT_TYPE, "application/json");
            Body::from(serde_json::to_vec(&value).unwrap())
        }
        None => Body::empty(),
    };
    let resp = app
        .clone()
        .oneshot(req.body(body).unwrap())
        .await
        .unwrap();
    let status = resp.status();
    let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
        .await
        .unwrap();
    let value = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap_or(Value::Null)
    };
    (status, value)
}

async fn send_raw(
    app: &Router,
    method: &str,
    uri: &str,
    headers: &[(&str, &str)],
    body: Option<Value>,
) -> axum::response::Response {
    let mut req = Request::builder().method(method).uri(uri);
    for (name, value) in headers {
        req = req.header(*name, *value);
    }
    let body = match body {
        Some(value) => {
            req = req.header(header::CONTENT_TYPE, "application/json");
            Body::from(serde_json::to_vec(&value).unwrap())
        }
        None => Body::empty(),
    };
    app.clone()
        .oneshot(req.body(body).unwrap())
        .await
        .unwrap()
}

#[tokio::test]
async fn healthz_is_public_and_returns_structured_version_info() {
    let dir = temp_dir("healthz");
    let (app, _pairing_token) =
        make_app(&dir, Some("sk-api-secret"), ControlToken::new("launch-secret")).await;

    let resp = send_raw(&app, "GET", "/healthz", &[], None).await;
    assert_eq!(resp.status(), StatusCode::OK);
    let content_type = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(
        content_type.starts_with("application/json"),
        "expected JSON content-type, got {content_type:?}"
    );
    let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
        .await
        .unwrap();
    let body: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(
        body,
        json!({
            "status": "ok",
            "version": env!("CARGO_PKG_VERSION"),
            "protocol_version": PROTOCOL_VERSION,
        })
    );

    // Legacy llama-server health probes remain unchanged.
    for path in ["/health", "/v1/health"] {
        let (status, body) = call_json(&app, "GET", path, None, None).await;
        assert_eq!(status, StatusCode::OK, "{path}");
        assert_eq!(body, json!({ "status": "ok" }), "{path}");
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn control_v1_auth_modes_and_three_layer_isolation() {
    // --- Mode 1: default pairing.json token ---
    let dir_default = temp_dir("auth-default");
    let legacy_api_key = "sk-legacy-api-key";
    let (app, pairing_token) = make_app(&dir_default, Some(legacy_api_key), None).await;

    // Create a stored API key as well to verify it cannot reach `/control/v1/*`.
    let (status, created_key) = call_json(
        &app,
        "POST",
        "/control/api-keys",
        Some(&pairing_token),
        Some(json!({ "name": "client-key" })),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED, "{created_key}");
    let stored_api_key = created_key["secret"].as_str().unwrap().to_owned();

    let protected_cases = [
        ("GET", "/control/v1/overview", None),
        ("GET", "/control/v1/pairing", None),
        ("GET", "/control/v1/pairing/requests", None),
        ("GET", "/control/v1/downloads", None),
        ("GET", "/control/v1/downloads/events", None),
        (
            "POST",
            "/control/v1/workers/phone-1/load",
            Some(json!({ "model_id": "mock-model" })),
        ),
        ("POST", "/control/v1/workers/phone-1/unload", None),
        (
            "POST",
            "/control/v1/workers/phone-1/sync",
            Some(json!({ "model_id": "mock-model" })),
        ),
        ("DELETE", "/control/v1/devices/phone-1", None),
    ];

    for (method, path, body) in protected_cases {
        for bad_token in [
            None,
            Some("wrong-token"),
            Some(legacy_api_key),
            Some(stored_api_key.as_str()),
        ] {
            let mut headers = Vec::new();
            let auth_header;
            if let Some(t) = bad_token {
                auth_header = format!("Bearer {t}");
                headers.push(("authorization", auth_header.as_str()));
            }
            let resp = send_raw(&app, method, path, &headers, body.clone()).await;
            assert_eq!(
                resp.status(),
                StatusCode::UNAUTHORIZED,
                "{method} {path} must reject {bad_token:?}"
            );
        }
    }

    // Valid pairing.json token succeeds on `/control/v1/*` and matches `/control/*`.
    for path in ["overview", "pairing", "pairing/requests", "downloads"] {
        let (legacy_status, legacy_body) =
            call_json(&app, "GET", &format!("/control/{path}"), Some(&pairing_token), None).await;
        let (v1_status, v1_body) =
            call_json(&app, "GET", &format!("/control/v1/{path}"), Some(&pairing_token), None)
                .await;
        assert_eq!(legacy_status, StatusCode::OK, "/control/{path}");
        assert_eq!(v1_status, StatusCode::OK, "/control/v1/{path}");
        if path == "pairing" {
            assert_eq!(v1_body["router_id"], legacy_body["router_id"]);
            assert_eq!(v1_body["endpoint"], legacy_body["endpoint"]);
            assert_eq!(v1_body["secret"], legacy_body["secret"]);
            assert_eq!(v1_body["payload"], legacy_body["payload"]);
        } else {
            assert_eq!(v1_body, legacy_body, "mismatch for {path}");
        }
    }

    // SSE stream stays uncompressed under gzip negotiation.
    let sse_resp = send_raw(
        &app,
        "GET",
        "/control/v1/downloads/events",
        &[
            ("authorization", &format!("Bearer {pairing_token}")),
            ("accept-encoding", "gzip"),
        ],
        None,
    )
    .await;
    assert_eq!(sse_resp.status(), StatusCode::OK);
    assert!(
        sse_resp
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v.starts_with("text/event-stream"))
    );
    assert!(sse_resp.headers().get(header::CONTENT_ENCODING).is_none());

    // Console-only routes are not exposed under `/control/v1/*`, while `/control/*` keeps them.
    let (v1_logs, _) = call_json(
        &app,
        "GET",
        "/control/v1/logs",
        Some(&pairing_token),
        None,
    )
    .await;
    assert_eq!(v1_logs, StatusCode::NOT_FOUND, "/control/v1/logs");
    let (logs_status, _) = call_json(
        &app,
        "GET",
        "/control/logs",
        Some(&pairing_token),
        None,
    )
    .await;
    assert_eq!(logs_status, StatusCode::OK, "/control/logs");

    // Desktop session/agent/workspace console routes belong to bicycle-agent
    // and are no longer mounted on the Router.
    for path in ["sessions", "agents", "workspace"] {
        for prefix in ["/control", "/control/v1"] {
            let (status, _) = call_json(
                &app,
                "GET",
                &format!("{prefix}/{path}"),
                Some(&pairing_token),
                None,
            )
            .await;
            assert_eq!(status, StatusCode::NOT_FOUND, "{prefix}/{path}");
        }
    }

    let _ = std::fs::remove_dir_all(&dir_default);

    // --- Mode 2: launch-level ControlToken ---
    let dir_launch = temp_dir("auth-launch");
    let launch_token = "launch-secret-v1";
    let (app, pairing_token) = make_app(
        &dir_launch,
        Some(legacy_api_key),
        ControlToken::new(launch_token),
    )
    .await;

    for path in [
        "/control/v1/overview",
        "/control/v1/pairing",
        "/control/v1/pairing/requests",
        "/control/v1/downloads",
    ] {
        let (ok_status, _) = call_json(&app, "GET", path, Some(launch_token), None).await;
        assert_eq!(ok_status, StatusCode::OK, "{path} must accept launch token");

        for bad in [None, Some(pairing_token.as_str()), Some(legacy_api_key)] {
            let (status, _) = call_json(&app, "GET", path, bad, None).await;
            assert_eq!(
                status,
                StatusCode::UNAUTHORIZED,
                "{path} must reject {bad:?} when launch control token is set"
            );
        }
    }

    // Strict isolation in the opposite direction: `/v1/*` accepts API key only.
    let (status, _) = call_json(&app, "GET", "/v1/models", Some(legacy_api_key), None).await;
    assert_eq!(status, StatusCode::OK);
    for bad in [Some(launch_token), Some(pairing_token.as_str())] {
        let (status, _) = call_json(&app, "GET", "/v1/models", bad, None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }

    let _ = std::fs::remove_dir_all(&dir_launch);
}

#[tokio::test]
async fn control_v1_end_to_end_worker_load_unload_sync_and_downloads() {
    let dir = temp_dir("e2e");

    // Real TCP HTTP server so the phone worker can pull model bytes during sync.
    let http_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let http_addr = http_listener.local_addr().unwrap();

    let config = RouterConfig {
        bind: "127.0.0.1".into(),
        port: http_addr.port(),
        data_dir: dir.clone(),
        repo: RepoConfig {
            path: dir.join("repo"),
            max_size_gb: 10,
            local_dirs: Vec::new(),
        },
        auth_token: Some("router-token".into()),
        ..RouterConfig::default()
    };

    let mock_bytes: Vec<u8> = (0..128_000u32).map(|i| (i % 251) as u8).collect();
    write_model(&config.repo.path, "mock-model", &mock_bytes);

    let dl_bytes: Vec<u8> = (0..4_096u32).map(|i| (i % 199) as u8).collect();
    let dl_source = dir.join("source-download.gguf");
    std::fs::write(&dl_source, &dl_bytes).unwrap();
    write_pending_model(&config.repo.path, "download-model", &dl_bytes, &dl_source);

    let pairing = Arc::new(PairingManager::load_or_create(&dir, "Test-PC").unwrap());
    let pairing_secret = pairing.pairing_secret().0;
    let launch_token = "launch-e2e-token";

    let mut registry = DeviceRegistry::load(dir.join("devices.json")).unwrap();
    registry.upsert(DeviceEntry {
        id: "phone-off".into(),
        name: "Offline Pixel".into(),
        fingerprint: "sha256:ab".into(),
        token: "device-token".into(),
        platform: Some("android".into()),
        model: Some("Pixel 8".into()),
        os_version: Some("Android 14".into()),
        app_version: Some("0.1.0".into()),
        default_model: Some("mock-model".into()),
        last_addr: Some("192.168.1.20:7443".into()),
        last_seen: Some("1730000000".into()),
        name_locked: false,
    });
    registry.save().unwrap();
    let registry = Arc::new(std::sync::Mutex::new(registry));

    let scheduler = Arc::new(Mutex::new(Scheduler::default()));
    let link = WorkerLink::new(pairing.clone(), registry.clone(), scheduler.clone());
    let connections = link.connections.clone();

    let worker_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let worker_addr = worker_listener.local_addr().unwrap();
    tokio::spawn(async move {
        tonic::transport::Server::builder()
            .add_service(link.into_server())
            .serve_with_incoming(TcpListenerStream::new(worker_listener))
            .await
            .unwrap();
    });

    let repo = Arc::new(ModelRepository::open(config.repo.path.clone()).unwrap());
    let downloads = DownloadManager::new(repo.clone(), config.repo.max_size_gb).unwrap();
    let app = build_router(AppState {
        config: Arc::new(config),
        repo,
        registry: registry.clone(),
        workers: connections.clone(),
        scheduler,
        pairing,
        control_token: ControlToken::new(launch_token),
        api_keys: Arc::new(ApiKeyStore::in_memory()),
        sessions: Arc::new(SessionStore::open_in_memory().await.unwrap()),
        kb: Arc::new(bicycle_kb::KbStore::open_in_memory().await.unwrap()),
        runtimes: Default::default(),
        downloads,
    });
    let calls = app.clone();
    tokio::spawn(async move { axum::serve(http_listener, app).await.unwrap() });

    let phone_dir = dir.join("phone-models");
    let mut session_config =
        SessionConfig::new(format!("http://{worker_addr}"), "phone-1", "", "Pixel");
    session_config.pairing_secret = pairing_secret;
    session_config.model_dir = phone_dir.clone();
    session_config.quota_bytes = 1 << 30;
    let worker = tokio::spawn(Session::new(session_config, Box::new(MockEngine::default())).run());
    wait_for(|| async { connections.is_online("phone-1").await }).await;
    wait_for(|| async { registry.lock().unwrap().get("phone-1").is_some() }).await;

    // 1. Overview matches `/control/overview`.
    let (s1, legacy_overview) =
        call_json(&calls, "GET", "/control/overview", Some(launch_token), None).await;
    let (s2, v1_overview) =
        call_json(&calls, "GET", "/control/v1/overview", Some(launch_token), None).await;
    assert_eq!(s1, StatusCode::OK);
    assert_eq!(s2, StatusCode::OK);
    assert_eq!(v1_overview, legacy_overview);
    assert_eq!(v1_overview["workers"].as_array().unwrap().len(), 2);

    // 2. Pairing view, rotation and approval endpoints.
    let (status, pairing_view) =
        call_json(&calls, "GET", "/control/v1/pairing", Some(launch_token), None).await;
    assert_eq!(status, StatusCode::OK);
    let (status, rotated) = call_json(
        &calls,
        "POST",
        "/control/v1/pairing/rotate",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(rotated["secret"], pairing_view["secret"]);

    let (status, pending) = call_json(
        &calls,
        "GET",
        "/control/v1/pairing/requests",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(pending, json!([]));

    let (status, _) = call_json(
        &calls,
        "POST",
        "/control/v1/pairing/requests/nope",
        Some(launch_token),
        Some(json!({ "approve": true })),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);

    // 3. Rename and revoke offline device.
    let (status, renamed) = call_json(
        &calls,
        "PATCH",
        "/control/v1/devices/phone-off",
        Some(launch_token),
        Some(json!({ "name": "Desk Phone" })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(renamed["name"], "Desk Phone");

    let (status, removed) = call_json(
        &calls,
        "DELETE",
        "/control/v1/devices/phone-off",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(removed["removed"], "phone-off");

    // 4. Load and unload model on online worker.
    let (status, loaded) = call_json(
        &calls,
        "POST",
        "/control/v1/workers/phone-1/load",
        Some(launch_token),
        Some(json!({ "model_id": "mock-model", "n_ctx": 2048 })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{loaded}");
    assert_eq!(loaded["state"], "ready");
    assert_eq!(loaded["model_id"], "mock-model");

    let (status, unloaded) = call_json(
        &calls,
        "POST",
        "/control/v1/workers/phone-1/unload",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{unloaded}");
    assert_eq!(unloaded["state"], "unloaded");

    // 5. Sync model to phone over SSE.
    let sync_resp = send_raw(
        &calls,
        "POST",
        "/control/v1/workers/phone-1/sync",
        &[("authorization", &format!("Bearer {launch_token}"))],
        Some(json!({ "model_id": "mock-model" })),
    )
    .await;
    assert_eq!(sync_resp.status(), StatusCode::OK);
    assert!(
        sync_resp
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v.starts_with("text/event-stream"))
    );
    let sync_bytes = tokio::time::timeout(
        Duration::from_secs(60),
        axum::body::to_bytes(sync_resp.into_body(), usize::MAX),
    )
    .await
    .expect("sync SSE stream should finish")
    .unwrap();
    let sync_text = String::from_utf8_lossy(&sync_bytes);
    assert!(sync_text.contains("\"phase\":\"done\""), "{sync_text}");
    assert_eq!(
        std::fs::read(phone_dir.join("mock-model").join("mock.gguf")).unwrap(),
        mock_bytes
    );

    // 6. Download queue + SSE events + clear finished.
    let sse_resp = send_raw(
        &calls,
        "GET",
        "/control/v1/downloads/events",
        &[("authorization", &format!("Bearer {launch_token}"))],
        None,
    )
    .await;
    assert_eq!(sse_resp.status(), StatusCode::OK);
    let mut sse_stream = sse_resp.into_body().into_data_stream();

    let (status, started) = call_json(
        &calls,
        "POST",
        "/control/v1/downloads/download-model",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{started}");

    let saw_done_event = tokio::time::timeout(Duration::from_secs(10), async {
        let mut buf = String::new();
        while let Some(chunk) = sse_stream.next().await {
            buf.push_str(&String::from_utf8_lossy(&chunk.unwrap()));
            if buf.contains("\"state\":\"done\"") || buf.contains("\"state\":\"completed\"") {
                return buf;
            }
        }
        buf
    })
    .await
    .expect("download SSE should emit completion event");
    assert!(
        saw_done_event.contains("\"model_id\":\"download-model\""),
        "{saw_done_event}"
    );

    let (status, list) = call_json(
        &calls,
        "GET",
        "/control/v1/downloads",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let entry = list["downloads"]
        .as_array()
        .unwrap()
        .iter()
        .find(|d| d["model_id"] == "download-model")
        .unwrap();
    assert!(
        matches!(entry["state"].as_str(), Some("done" | "completed")),
        "{entry}"
    );

    let (status, cleared) = call_json(
        &calls,
        "DELETE",
        "/control/v1/downloads",
        Some(launch_token),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(cleared["cleared"], 1);

    worker.abort();
    let _ = std::fs::remove_dir_all(&dir);
}
