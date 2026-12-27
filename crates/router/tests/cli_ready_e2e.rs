//! End-to-end checks for ephemeral port resolution, `stdout` ready JSON, and
//! `stderr` console logging in `bicycle-router`.

use std::{
    io::{BufRead, BufReader, Read},
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::mpsc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use bicycle_protocol::{
    v1::{
        Hello, ModelWanted, WorkerMessage, router_client::RouterClient, router_message,
        worker_message,
    },
    version::PROTOCOL_VERSION,
};
use bicycle_router::{
    config::{RepoConfig, RouterConfig},
    server::{self, ReadyEvent},
};
use serde_json::{Value, json};
use sha2::Digest as _;

fn temp_dir(label: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-cli-ready-{label}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

struct ChildGuard(Child);

impl Drop for ChildGuard {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn read_control_token(data_dir: &Path) -> String {
    let text = std::fs::read_to_string(data_dir.join("pairing.json")).unwrap();
    let value: Value = serde_json::from_str(&text).unwrap();
    value["token"].as_str().unwrap().to_owned()
}

fn write_mock_model(repo_root: &Path, id: &str, bytes: &[u8]) {
    let dir = repo_root.join("models").join(id);
    std::fs::create_dir_all(&dir).unwrap();
    let manifest = json!({
        "id": id,
        "display_name": "Ephemeral Mock Model",
        "family": "mock",
        "quant": "Q4_K_M",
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

#[tokio::test]
async fn ephemeral_ports_propagate_to_pairing_and_model_pull() {
    let dir = temp_dir("ephemeral-ports");
    let repo_root = dir.join("repo");
    write_mock_model(&repo_root, "ephemeral-model", b"mock-gguf-payload");

    let mut config = RouterConfig {
        bind: "127.0.0.1".into(),
        port: 0,
        worker_port: 0,
        tls: false,
        mdns: false,
        udp_discovery: false,
        data_dir: dir.clone(),
        repo: RepoConfig {
            path: repo_root,
            max_size_gb: 1,
            local_dirs: Vec::new(),
        },
        ..RouterConfig::default()
    };
    config.local_worker.enabled = false;
    config.kb.local_embedding = false;
    config.kb.auto_download_embedding_model = false;
    config.log.file = false;

    let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
    let server_task = tokio::spawn(async move {
        let mut ready_tx = Some(ready_tx);
        server::run_with_ready(config, move |bound| {
            if let Some(tx) = ready_tx.take() {
                let _ = tx.send(bound);
            }
            Ok(())
        })
        .await
    });

    let bound = tokio::time::timeout(Duration::from_secs(15), ready_rx)
        .await
        .expect("server did not become ready in time")
        .expect("server exited before reporting ready");
    let http_port = bound.http.port();
    let worker_port = bound.worker.port();
    assert!(http_port > 0, "HTTP listener must resolve port 0");
    assert!(worker_port > 0, "worker listener must resolve port 0");

    let client = reqwest::Client::new();
    let health = client
        .get(format!("http://127.0.0.1:{http_port}/healthz"))
        .send()
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);
    let health_body: Value = health.json().await.unwrap();
    assert_eq!(health_body["status"], "ok");
    assert_eq!(health_body["version"], env!("CARGO_PKG_VERSION"));
    assert_eq!(health_body["protocol_version"], PROTOCOL_VERSION);

    let token = read_control_token(&dir);
    let pairing: Value = client
        .get(format!("http://127.0.0.1:{http_port}/control/pairing"))
        .bearer_auth(&token)
        .send()
        .await
        .unwrap()
        .error_for_status()
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(pairing["port"], worker_port);
    assert_eq!(pairing["endpoint"], format!("127.0.0.1:{worker_port}"));
    let qr_payload: Value =
        serde_json::from_str(pairing["payload"].as_str().unwrap()).unwrap();
    assert_eq!(qr_payload["port"], worker_port);

    let secret = pairing["secret"].as_str().unwrap().to_owned();
    let channel = tonic::transport::Channel::from_shared(format!("http://127.0.0.1:{worker_port}"))
        .unwrap()
        .connect()
        .await
        .unwrap();
    let mut worker_client = RouterClient::new(channel);
    let (tx, rx) = tokio::sync::mpsc::channel(8);
    tx.send(WorkerMessage::session(worker_message::Body::Hello(Hello {
        device_id: "phone-ephemeral".into(),
        client_name: "Test Phone".into(),
        protocol_version: PROTOCOL_VERSION,
        client_nonce: vec![1],
        pairing_secret: secret,
        device_token: String::new(),
        discovered: false,
        pair_request: false,
        caps: None,
    })))
    .await
    .unwrap();

    let mut inbound = worker_client
        .connect(tokio_stream::wrappers::ReceiverStream::new(rx))
        .await
        .unwrap()
        .into_inner();
    let ack = inbound.message().await.unwrap().unwrap();
    assert!(matches!(ack.body, Some(router_message::Body::HelloAck(_))));

    tx.send(WorkerMessage::session(worker_message::Body::ModelWanted(
        ModelWanted {
            model_id: "ephemeral-model".into(),
        },
    )))
    .await
    .unwrap();

    let sync_url = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let msg = inbound.message().await.unwrap().unwrap();
            if let Some(router_message::Body::Sync(req)) = msg.body {
                break req.download_url;
            }
        }
    })
    .await
    .expect("expected SyncRequest with resolved download_url");
    assert_eq!(
        sync_url,
        format!("http://127.0.0.1:{http_port}/models/ephemeral-model/mock.gguf")
    );

    drop(tx);
    server_task.abort();
    let _ = server_task.await;
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn cli_binary_emits_ready_json_on_stdout_and_logs_to_stderr() {
    let dir = temp_dir("cli-stdout");
    let config_path = dir.join("config.toml");
    std::fs::write(
        &config_path,
        r#"
worker_port = 0
mdns = false
udp_discovery = false

[local_worker]
enabled = false

[kb]
local_embedding = false
auto_download_embedding_model = false

[log]
level = "info"
file = true
"#,
    )
    .unwrap();

    let mut child = ChildGuard(
        Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
            .env_remove("BICYCLE_CONTROL_TOKEN")
            .args([
                "--bind",
                "127.0.0.1:0",
                "--data-dir",
                dir.to_str().unwrap(),
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .expect("spawn bicycle-router"),
    );

    let stdout = child.0.stdout.take().unwrap();
    let stderr = child.0.stderr.take().unwrap();

    let (line_tx, line_rx) = mpsc::channel();
    let stdout_handle = std::thread::spawn(move || {
        let mut reader = BufReader::new(stdout);
        let mut first_line = String::new();
        let read_result = reader.read_line(&mut first_line).map(|_| first_line);
        let _ = line_tx.send(read_result);
        let mut rest = String::new();
        let _ = reader.read_to_string(&mut rest);
        rest
    });

    let stderr_handle = std::thread::spawn(move || {
        let mut buf = String::new();
        let mut reader = BufReader::new(stderr);
        let _ = reader.read_to_string(&mut buf);
        buf
    });

    let first_line = line_rx
        .recv_timeout(Duration::from_secs(15))
        .expect("timed out waiting for ready JSON on stdout")
        .expect("failed reading stdout");
    assert!(
        first_line.ends_with('\n'),
        "ready JSON line must be newline-terminated: {first_line:?}"
    );
    let ready: ReadyEvent =
        serde_json::from_str(first_line.trim_end()).expect("first stdout line must be valid JSON");
    assert_eq!(ready.event, ReadyEvent::EVENT_READY);
    assert_eq!(ready.host, "127.0.0.1");
    assert!(ready.port > 0, "ready port must be resolved");
    assert_eq!(ready.version, env!("CARGO_PKG_VERSION"));
    assert_eq!(ready.protocol_version, PROTOCOL_VERSION);

    let client = reqwest::Client::new();
    let health = client
        .get(format!("http://127.0.0.1:{}/healthz", ready.port))
        .send()
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);
    let health_body: Value = health.json().await.unwrap();
    assert_eq!(health_body["status"], "ok");
    assert_eq!(health_body["version"], env!("CARGO_PKG_VERSION"));
    assert_eq!(health_body["protocol_version"], PROTOCOL_VERSION);

    let token = read_control_token(&dir);
    let pairing: Value = client
        .get(format!("http://127.0.0.1:{}/control/pairing", ready.port))
        .bearer_auth(&token)
        .send()
        .await
        .unwrap()
        .error_for_status()
        .unwrap()
        .json()
        .await
        .unwrap();
    let paired_port = pairing["port"].as_u64().unwrap();
    assert!(paired_port > 0, "pairing port must not be 0");

    let _ = child.0.kill();
    let _ = child.0.wait();

    let extra_stdout = stdout_handle.join().unwrap();
    let stderr_output = stderr_handle.join().unwrap();

    assert!(
        extra_stdout.is_empty(),
        "stdout must not contain anything after ready JSON, got: {extra_stdout:?}"
    );
    assert!(
        stderr_output.contains("router listening (http)"),
        "stderr must contain router startup logs, got: {stderr_output:?}"
    );
    assert!(
        stderr_output.contains(&format!("127.0.0.1:{}", ready.port)),
        "stderr must log the actual bound HTTP address, got: {stderr_output:?}"
    );

    let log_dir = dir.join("logs");
    let has_non_empty_log = std::fs::read_dir(&log_dir)
        .unwrap()
        .filter_map(Result::ok)
        .any(|entry| {
            entry
                .file_name()
                .to_str()
                .is_some_and(|name| name.starts_with("router."))
                && entry.metadata().is_ok_and(|meta| meta.len() > 0)
        });
    assert!(
        has_non_empty_log,
        "rolling file logging must remain active under {}",
        log_dir.display()
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn run_with_ready_fails_when_port_equals_worker_port() {
    use std::sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    };

    let probe = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let conflict_port = probe.local_addr().unwrap().port();
    drop(probe);

    let dir = temp_dir("same-port");
    let mut config = RouterConfig {
        bind: "127.0.0.1".into(),
        port: conflict_port,
        worker_port: conflict_port,
        tls: false,
        mdns: false,
        udp_discovery: false,
        data_dir: dir.clone(),
        repo: RepoConfig {
            path: dir.join("repo"),
            max_size_gb: 1,
            local_dirs: Vec::new(),
        },
        ..RouterConfig::default()
    };
    config.local_worker.enabled = false;
    config.kb.local_embedding = false;
    config.kb.auto_download_embedding_model = false;
    config.log.file = false;

    let ready_called = Arc::new(AtomicBool::new(false));
    let ready_flag = ready_called.clone();
    let err = server::run_with_ready(config, move |_| {
        ready_flag.store(true, Ordering::SeqCst);
        Ok(())
    })
    .await
    .expect_err("matching non-zero port and worker_port must fail startup");
    assert!(
        err.to_string().contains("worker_port"),
        "unexpected error: {err:#}"
    );
    assert!(
        !ready_called.load(Ordering::SeqCst),
        "on_ready must not fire when port equals worker_port"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn run_with_ready_fails_when_worker_port_is_already_bound() {
    use std::sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    };

    let occupied = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let worker_port = occupied.local_addr().unwrap().port();

    let dir = temp_dir("worker-port-busy");
    let mut config = RouterConfig {
        bind: "127.0.0.1".into(),
        port: 0,
        worker_port,
        tls: false,
        mdns: false,
        udp_discovery: false,
        data_dir: dir.clone(),
        repo: RepoConfig {
            path: dir.join("repo"),
            max_size_gb: 1,
            local_dirs: Vec::new(),
        },
        ..RouterConfig::default()
    };
    config.local_worker.enabled = false;
    config.kb.local_embedding = false;
    config.kb.auto_download_embedding_model = false;
    config.log.file = false;

    let ready_called = Arc::new(AtomicBool::new(false));
    let ready_flag = ready_called.clone();
    let err = server::run_with_ready(config, move |_| {
        ready_flag.store(true, Ordering::SeqCst);
        Ok(())
    })
    .await
    .expect_err("busy worker_port must fail startup");
    assert!(
        err.to_string().contains("bind worker listener"),
        "unexpected error: {err:#}"
    );
    assert!(
        !ready_called.load(Ordering::SeqCst),
        "on_ready must not fire when worker listener fails to bind"
    );

    drop(occupied);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_binary_exits_without_ready_json_on_worker_port_conflict() {
    let probe = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let conflict_port = probe.local_addr().unwrap().port();
    drop(probe);

    let dir = temp_dir("cli-port-conflict");
    std::fs::write(
        dir.join("config.toml"),
        format!(
            r#"
worker_port = {conflict_port}
mdns = false
udp_discovery = false

[local_worker]
enabled = false

[kb]
local_embedding = false
auto_download_embedding_model = false

[log]
level = "info"
file = false
"#
        ),
    )
    .unwrap();

    let output = Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
        .env_remove("BICYCLE_CONTROL_TOKEN")
        .args([
            "--bind",
            &format!("127.0.0.1:{conflict_port}"),
            "--data-dir",
            dir.to_str().unwrap(),
        ])
        .stdin(Stdio::null())
        .output()
        .expect("run bicycle-router");

    assert!(
        !output.status.success(),
        "expected non-zero exit status on port == worker_port"
    );
    assert!(
        output.stdout.is_empty(),
        "stdout must stay empty when startup fails, got: {:?}",
        String::from_utf8_lossy(&output.stdout)
    );

    let _ = std::fs::remove_dir_all(&dir);
}
