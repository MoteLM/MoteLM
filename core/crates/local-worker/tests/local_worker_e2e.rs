//! Standalone PC Local Worker connects to a Router gRPC worker link and
//! advertises downloaded repository models.

use std::{
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use bicycle_local_worker::{LocalWorkerConfig, scan_downloaded_models};
use bicycle_protocol::manifest::{ModelManifest, ModelSource, ModelType, SourceKind};
use bicycle_router::control::{
    access::pairing::PairingManager,
    nodes::{
        registry::{DeviceEntry, DeviceRegistry},
        scheduler::Scheduler,
        worker_link::WorkerLink,
    },
};
use tokio::sync::Mutex as AsyncMutex;
use tokio_stream::wrappers::TcpListenerStream;

const MODEL: &str = "local-model";
const EMBED: &str = "local-embed";
const DEVICE: &str = "pc-test";

fn temp_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-local-worker-{name}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn install_model(repo_root: &Path, id: &str, model_type: ModelType) {
    let dir = repo_root.join("models").join(id);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("mock.gguf"), b"GGUF").unwrap();
    let manifest = ModelManifest {
        id: id.into(),
        display_name: id.into(),
        model_type,
        family: None,
        params_b: None,
        quant: None,
        file: "mock.gguf".into(),
        size_bytes: 4,
        sha256: "0".repeat(64),
        n_ctx_max: 4096,
        n_ctx_default: None,
        chat_template: None,
        mmproj: None,
        min_ram_mb: None,
        min_free_disk_mb: None,
        llama_cpp_min_build: None,
        license: None,
        logo: None,
        sources: vec![ModelSource {
            kind: SourceKind::Local,
            url: "local".into(),
            priority: 0,
        }],
    };
    std::fs::write(
        dir.join("manifest.json"),
        serde_json::to_string(&manifest).unwrap(),
    )
    .unwrap();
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

#[test]
fn embedding_only_scan_filters_chat_models() {
    let dir = temp_dir("scan");
    let repo = dir.join("repo");
    install_model(&repo, MODEL, ModelType::Chat);
    install_model(&repo, EMBED, ModelType::Embedding);
    let models_dir = repo.join("models");
    assert_eq!(
        scan_downloaded_models(&models_dir, true),
        vec![EMBED.to_owned()]
    );
    assert_eq!(
        scan_downloaded_models(&models_dir, false),
        vec![EMBED.to_owned(), MODEL.to_owned()]
    );
    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn pc_local_worker_registers_and_serves_repo_models() {
    let dir = temp_dir("worker");
    let repo_root = dir.join("repo");
    install_model(&repo_root, MODEL, ModelType::Chat);
    install_model(&repo_root, EMBED, ModelType::Embedding);

    let pairing = Arc::new(PairingManager::load_or_create(&dir, "Test-PC").unwrap());
    let mut registry = DeviceRegistry::load(dir.join("devices.json")).unwrap();
    let token = "pc-local-device-token".to_owned();
    registry.upsert(DeviceEntry {
        id: DEVICE.into(),
        name: "PC Local Worker".into(),
        fingerprint: String::new(),
        token: token.clone(),
        platform: Some("pc".into()),
        model: None,
        os_version: None,
        app_version: None,
        default_model: None,
        last_addr: None,
        last_seen: None,
        name_locked: false,
    });
    let registry = Arc::new(Mutex::new(registry));
    let scheduler = Arc::new(AsyncMutex::new(Scheduler::default()));
    let link = WorkerLink::new(pairing, registry.clone(), scheduler.clone());
    let connections = link.connections.clone();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        tonic::transport::Server::builder()
            .add_service(link.into_server())
            .serve_with_incoming(TcpListenerStream::new(listener))
            .await
            .unwrap();
    });

    let config = LocalWorkerConfig {
        data_dir: dir.clone(),
        repo_path: Some(repo_root.clone()),
        router_grpc_url: format!("http://{addr}"),
        device_id: DEVICE.into(),
        device_token: token,
        embedding_only: false,
        tls_fingerprint: None,
        scan_interval_secs: 1,
        ..LocalWorkerConfig::default()
    };
    let task = bicycle_local_worker::spawn(config);

    wait_for(|| async { connections.is_online(DEVICE).await }).await;
    wait_for(|| async {
        scheduler
            .lock()
            .await
            .worker(DEVICE)
            .is_some_and(|worker| worker.can_serve(MODEL) && worker.can_serve(EMBED))
    })
    .await;

    task.abort();
    let _ = task.await;
    let _ = std::fs::remove_dir_all(dir);
}
