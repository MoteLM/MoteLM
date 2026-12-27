//! Integration and end-to-end checks for launch-level session control tokens
//! (`--control-token`, `BICYCLE_CONTROL_TOKEN`, and `--control-token-stdin`).

use std::{
    io::{BufRead, BufReader, Read, Write},
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::{Arc, mpsc},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Router,
    body::Body,
    http::{Request, StatusCode, header},
};
use bicycle_router::{
    api::build_router,
    cli::CONTROL_TOKEN_ENV,
    config::{RepoConfig, RouterConfig},
    control::access::{ControlToken, api_keys::ApiKeyStore, pairing::PairingManager},
    control::models::downloader::DownloadManager,
    control::models::repo::ModelRepository,
    control::nodes::registry::DeviceRegistry,
    control::nodes::scheduler::Scheduler,
    control::nodes::worker_link::WorkerLink,
    conversations::store::SessionStore,
    server::ReadyEvent,
    state::AppState,
};
use tokio::sync::Mutex;
use tower::ServiceExt as _;

fn temp_dir(label: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-control-token-{label}-{}-{nanos}",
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

fn write_minimal_config(dir: &Path) {
    std::fs::write(
        dir.join("config.toml"),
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
}

fn read_pairing_token(data_dir: &Path) -> String {
    let text = std::fs::read_to_string(data_dir.join("pairing.json")).unwrap();
    let value: serde_json::Value = serde_json::from_str(&text).unwrap();
    value["token"].as_str().unwrap().to_owned()
}

fn assert_secret_not_persisted_or_logged(
    data_dir: &Path,
    secret: &str,
    stdout: &str,
    stderr: &str,
) {
    assert!(!stdout.contains(secret), "secret leaked to stdout");
    assert!(!stderr.contains(secret), "secret leaked to stderr");

    for file in ["config.toml", "pairing.json"] {
        let path = data_dir.join(file);
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(
            !text.contains(secret),
            "secret must not be persisted in {}",
            path.display()
        );
    }

    let log_dir = data_dir.join("logs");
    if let Ok(entries) = std::fs::read_dir(&log_dir) {
        for entry in entries.filter_map(Result::ok) {
            let path = entry.path();
            if path.is_file() {
                let text = std::fs::read_to_string(&path).unwrap_or_default();
                assert!(
                    !text.contains(secret),
                    "secret leaked to log file {}",
                    path.display()
                );
            }
        }
    }
}

async fn make_app(dir: &Path, api_key: Option<&str>, control_token: Option<ControlToken>) -> (Router, String) {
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

async fn get_status(app: &Router, uri: &str, bearer: Option<&str>) -> StatusCode {
    let mut req = Request::builder().method("GET").uri(uri);
    if let Some(token) = bearer {
        req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
    }
    app.clone()
        .oneshot(req.body(Body::empty()).unwrap())
        .await
        .unwrap()
        .status()
}

fn spawn_and_read_ready(
    mut cmd: Command,
    stdin_payload: Option<&str>,
) -> (
    ChildGuard,
    ReadyEvent,
    String,
    std::thread::JoinHandle<String>,
    std::thread::JoinHandle<String>,
) {
    let mut child = ChildGuard(
        cmd.stdin(if stdin_payload.is_some() {
            Stdio::piped()
        } else {
            Stdio::null()
        })
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn bicycle-router"),
    );

    if let Some(payload) = stdin_payload {
        let mut stdin = child.0.stdin.take().expect("piped stdin");
        stdin.write_all(payload.as_bytes()).unwrap();
        stdin.flush().unwrap();
        drop(stdin);
    }

    let stdout = child.0.stdout.take().unwrap();
    let stderr = child.0.stderr.take().unwrap();

    let (line_tx, line_rx) = mpsc::channel();
    let stdout_handle = std::thread::spawn(move || {
        let mut reader = BufReader::new(stdout);
        let mut first_line = String::new();
        let res = reader.read_line(&mut first_line).map(|_| first_line);
        let _ = line_tx.send(res);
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
        .expect("timed out waiting for ready JSON")
        .expect("failed reading stdout");
    let ready: ReadyEvent =
        serde_json::from_str(first_line.trim_end()).expect("first stdout line must be JSON");
    (child, ready, first_line, stdout_handle, stderr_handle)
}

#[tokio::test]
async fn launch_control_token_isolates_control_from_pairing_and_v1_api_key() {
    let dir = temp_dir("in-process-isolation");
    let launch_token = "launch-secret-xyz";
    let api_key = "sk-api-secret";
    let (app, pairing_token) = make_app(&dir, Some(api_key), ControlToken::new(launch_token)).await;

    for path in ["/control/overview", "/control/pairing"] {
        assert_eq!(
            get_status(&app, path, Some(launch_token)).await,
            StatusCode::OK,
            "{path} must accept launch control token"
        );
        assert_eq!(
            get_status(&app, path, Some(&pairing_token)).await,
            StatusCode::UNAUTHORIZED,
            "{path} must reject pairing.json token when launch control token is set"
        );
        assert_eq!(
            get_status(&app, path, Some("wrong-token")).await,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            get_status(&app, path, None).await,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            get_status(&app, path, Some(api_key)).await,
            StatusCode::UNAUTHORIZED,
            "{path} must reject /v1 API key"
        );
    }

    assert_eq!(
        get_status(&app, "/v1/models", Some(api_key)).await,
        StatusCode::OK,
        "/v1/models must continue accepting configured API key"
    );
    assert_eq!(
        get_status(&app, "/v1/models", Some(launch_token)).await,
        StatusCode::UNAUTHORIZED,
        "/v1/models must reject launch control token"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn without_launch_control_token_pairing_token_remains_active() {
    let dir = temp_dir("in-process-default");
    let (app, pairing_token) = make_app(&dir, Some("sk-api-secret"), None).await;

    assert_eq!(
        get_status(&app, "/control/overview", Some(&pairing_token)).await,
        StatusCode::OK
    );
    assert_eq!(
        get_status(&app, "/control/overview", Some("launch-secret-xyz")).await,
        StatusCode::UNAUTHORIZED
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn cli_control_token_stdin_overrides_env_and_never_leaks_or_persists() {
    let dir = temp_dir("cli-stdin");
    write_minimal_config(&dir);

    let stdin_secret = "stdin-secret-token-e2e";
    let env_secret = "env-overridden-token-e2e";

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env(CONTROL_TOKEN_ENV, env_secret).args([
        "--bind",
        "127.0.0.1:0",
        "--data-dir",
        dir.to_str().unwrap(),
        "--control-token-stdin",
    ]);

    let (mut child, ready, ready_line, stdout_handle, stderr_handle) =
        spawn_and_read_ready(cmd, Some(&format!("{stdin_secret}\n")));

    let client = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{}/control/overview", ready.port);
    let pairing_token = read_pairing_token(&dir);

    assert_eq!(
        client.get(&url).bearer_auth(stdin_secret).send().await.unwrap().status(),
        reqwest::StatusCode::OK
    );
    assert_eq!(
        client.get(&url).bearer_auth(env_secret).send().await.unwrap().status(),
        reqwest::StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        client.get(&url).bearer_auth(&pairing_token).send().await.unwrap().status(),
        reqwest::StatusCode::UNAUTHORIZED
    );

    let _ = child.0.kill();
    let _ = child.0.wait();
    let extra_stdout = stdout_handle.join().unwrap();
    let stderr = stderr_handle.join().unwrap();
    let full_stdout = format!("{ready_line}{extra_stdout}");
    assert_secret_not_persisted_or_logged(&dir, stdin_secret, &full_stdout, &stderr);
    assert_secret_not_persisted_or_logged(&dir, env_secret, &full_stdout, &stderr);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn cli_control_token_env_works_and_never_leaks_or_persists() {
    let dir = temp_dir("cli-env");
    write_minimal_config(&dir);

    let env_secret = "env-secret-token-e2e";
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env(CONTROL_TOKEN_ENV, env_secret).args([
        "--bind",
        "127.0.0.1:0",
        "--data-dir",
        dir.to_str().unwrap(),
    ]);

    let (mut child, ready, ready_line, stdout_handle, stderr_handle) =
        spawn_and_read_ready(cmd, None);

    let client = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{}/control/overview", ready.port);
    let pairing_token = read_pairing_token(&dir);

    assert_eq!(
        client.get(&url).bearer_auth(env_secret).send().await.unwrap().status(),
        reqwest::StatusCode::OK
    );
    assert_eq!(
        client.get(&url).bearer_auth(&pairing_token).send().await.unwrap().status(),
        reqwest::StatusCode::UNAUTHORIZED
    );

    let _ = child.0.kill();
    let _ = child.0.wait();
    let extra_stdout = stdout_handle.join().unwrap();
    let stderr = stderr_handle.join().unwrap();
    let full_stdout = format!("{ready_line}{extra_stdout}");
    assert_secret_not_persisted_or_logged(&dir, env_secret, &full_stdout, &stderr);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn cli_control_token_flag_equals_overrides_env_and_never_leaks_or_persists() {
    let dir = temp_dir("cli-flag");
    write_minimal_config(&dir);

    let flag_secret = "flag-secret-token-e2e";
    let env_secret = "env-overridden-by-flag-e2e";
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env(CONTROL_TOKEN_ENV, env_secret).args([
        "--bind",
        "127.0.0.1:0",
        "--data-dir",
        dir.to_str().unwrap(),
        &format!("--control-token={flag_secret}"),
    ]);

    let (mut child, ready, ready_line, stdout_handle, stderr_handle) =
        spawn_and_read_ready(cmd, None);

    let client = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{}/control/overview", ready.port);
    let pairing_token = read_pairing_token(&dir);

    assert_eq!(
        client.get(&url).bearer_auth(flag_secret).send().await.unwrap().status(),
        reqwest::StatusCode::OK
    );
    assert_eq!(
        client.get(&url).bearer_auth(env_secret).send().await.unwrap().status(),
        reqwest::StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        client.get(&url).bearer_auth(&pairing_token).send().await.unwrap().status(),
        reqwest::StatusCode::UNAUTHORIZED
    );

    let _ = child.0.kill();
    let _ = child.0.wait();
    let extra_stdout = stdout_handle.join().unwrap();
    let stderr = stderr_handle.join().unwrap();
    let full_stdout = format!("{ready_line}{extra_stdout}");
    assert_secret_not_persisted_or_logged(&dir, flag_secret, &full_stdout, &stderr);
    assert_secret_not_persisted_or_logged(&dir, env_secret, &full_stdout, &stderr);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn cli_default_mode_without_control_token_uses_pairing_token() {
    let dir = temp_dir("cli-default");
    write_minimal_config(&dir);

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV).args([
        "--bind",
        "127.0.0.1:0",
        "--data-dir",
        dir.to_str().unwrap(),
    ]);

    let (mut child, ready, _ready_line, stdout_handle, stderr_handle) =
        spawn_and_read_ready(cmd, None);

    let client = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{}/control/overview", ready.port);
    let pairing_token = read_pairing_token(&dir);

    assert_eq!(
        client.get(&url).bearer_auth(&pairing_token).send().await.unwrap().status(),
        reqwest::StatusCode::OK
    );

    let _ = child.0.kill();
    let _ = child.0.wait();
    let _ = stdout_handle.join().unwrap();
    let _ = stderr_handle.join().unwrap();

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_rejects_conflicting_and_empty_control_tokens_without_ready_json() {
    let dir = temp_dir("cli-errors");
    write_minimal_config(&dir);

    let secret = "never-print-this-conflict-secret";
    let conflict = Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
        .env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--control-token",
            secret,
            "--control-token-stdin",
            "--data-dir",
            dir.to_str().unwrap(),
        ])
        .stdin(Stdio::null())
        .output()
        .unwrap();
    assert_eq!(conflict.status.code(), Some(2));
    assert!(conflict.stdout.is_empty());
    assert!(!String::from_utf8_lossy(&conflict.stderr).contains(secret));

    for args in [
        ["--control-token", ""].as_slice(),
        ["--control-token", "   "].as_slice(),
        ["--control-token-stdin"].as_slice(),
    ] {
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
        let output = cmd
            .env_remove(CONTROL_TOKEN_ENV)
            .args(args)
            .args(["--data-dir", dir.to_str().unwrap()])
            .stdin(Stdio::null())
            .output()
            .unwrap();
        assert!(
            !output.status.success(),
            "{args:?} should fail: status={:?}",
            output.status
        );
        assert!(output.stdout.is_empty(), "{args:?} must not emit stdout");
    }

    let empty_env = Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
        .env(CONTROL_TOKEN_ENV, "")
        .args(["--data-dir", dir.to_str().unwrap()])
        .stdin(Stdio::null())
        .output()
        .unwrap();
    assert!(!empty_env.status.success());
    assert!(empty_env.stdout.is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}
