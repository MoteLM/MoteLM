//! End-to-end checks for graceful shutdown triggered by `--exit-on-stdin-eof`,
//! `--parent-pid`, and OS signals in `bicycle-router`.

use std::{
    io::{BufRead, BufReader, Read, Write},
    path::{Path, PathBuf},
    process::{Child, Command, ExitStatus, Stdio},
    sync::mpsc,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use bicycle_router::{cli::CONTROL_TOKEN_ENV, server::ReadyEvent};

fn temp_dir(label: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "bicycle-parent-exit-{label}-{}-{nanos}",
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

fn wait_for_exit(child: &mut Child, timeout: Duration) -> ExitStatus {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(status) = child.try_wait().expect("try_wait failed") {
            return status;
        }
        assert!(
            Instant::now() < deadline,
            "child process did not exit within {timeout:?}"
        );
        std::thread::sleep(Duration::from_millis(25));
    }
}

fn spawn_router_with_piped_stdout(
    mut cmd: Command,
) -> (
    ChildGuard,
    std::thread::JoinHandle<std::io::Result<String>>,
    std::thread::JoinHandle<String>,
    std::thread::JoinHandle<String>,
) {
    let mut child = ChildGuard(
        cmd.stdout(Stdio::piped())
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
    let first_line_handle = std::thread::spawn(move || {
        line_rx
            .recv_timeout(Duration::from_secs(15))
            .expect("timed out waiting for ready JSON on stdout")
    });

    (child, first_line_handle, stdout_handle, stderr_handle)
}

fn read_ready(first_line_handle: std::thread::JoinHandle<std::io::Result<String>>) -> (ReadyEvent, String) {
    let line = first_line_handle
        .join()
        .unwrap()
        .expect("failed reading ready JSON from stdout");
    let ready: ReadyEvent =
        serde_json::from_str(line.trim_end()).expect("first stdout line must be valid JSON");
    (ready, line)
}

fn spawn_helper_process() -> ChildGuard {
    #[cfg(unix)]
    let child = Command::new("sleep")
        .arg("30")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn sleep helper");

    #[cfg(windows)]
    let child = Command::new("ping")
        .args(["-n", "30", "127.0.0.1"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn ping helper");

    ChildGuard(child)
}

fn spawn_exited_helper_pid() -> u32 {
    #[cfg(unix)]
    let mut child = Command::new("true")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn true helper");

    #[cfg(windows)]
    let mut child = Command::new("cmd")
        .args(["/C", "exit", "0"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn cmd exit helper");

    let pid = child.id();
    let status = child.wait().expect("wait for exited helper");
    assert!(status.success());
    pid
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
        if let Ok(text) = std::fs::read_to_string(&path) {
            assert!(
                !text.contains(secret),
                "secret must not be persisted in {}",
                path.display()
            );
        }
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

#[tokio::test]
async fn exit_on_stdin_eof_exits_cleanly_with_code_zero() {
    let dir = temp_dir("stdin-eof");
    write_minimal_config(&dir);

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--exit-on-stdin-eof",
        ])
        .stdin(Stdio::piped());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let stdin = child.0.stdin.take().expect("piped stdin");
    let (ready, _) = read_ready(first_line_handle);

    // Keep reqwest::Client alive to verify idle keep-alive connections do not stall shutdown.
    let client = reqwest::Client::new();
    let health = client
        .get(format!("http://127.0.0.1:{}/healthz", ready.port))
        .send()
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);
    let health_body: serde_json::Value = health.json().await.unwrap();
    assert_eq!(health_body["status"], "ok");

    assert!(
        child.0.try_wait().unwrap().is_none(),
        "router must stay running while stdin is open"
    );

    drop(stdin);
    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    assert_eq!(status.code(), Some(0), "expected clean exit code 0");

    let extra_stdout = stdout_handle.join().unwrap();
    let _stderr = stderr_handle.join().unwrap();
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );
    drop(client);
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn parent_pid_exits_cleanly_after_helper_process_terminates() {
    let dir = temp_dir("parent-pid-live");
    write_minimal_config(&dir);

    let mut helper = spawn_helper_process();
    let helper_pid = helper.0.id();

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--parent-pid",
            &helper_pid.to_string(),
        ])
        .stdin(Stdio::null());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let (ready, _) = read_ready(first_line_handle);

    let client = reqwest::Client::new();
    let health = client
        .get(format!("http://127.0.0.1:{}/healthz", ready.port))
        .send()
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);
    let health_body: serde_json::Value = health.json().await.unwrap();
    assert_eq!(health_body["status"], "ok");

    tokio::time::sleep(Duration::from_millis(400)).await;
    assert!(
        child.0.try_wait().unwrap().is_none(),
        "router must remain alive while monitored helper PID is running"
    );

    let _ = helper.0.kill();
    let _ = helper.0.wait();

    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    assert_eq!(status.code(), Some(0), "expected clean exit code 0");

    let extra_stdout = stdout_handle.join().unwrap();
    let _stderr = stderr_handle.join().unwrap();
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );
    drop(client);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn parent_pid_already_exited_exits_cleanly_with_code_zero() {
    let dir = temp_dir("parent-pid-dead");
    write_minimal_config(&dir);

    let dead_pid = spawn_exited_helper_pid();
    let output = Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
        .env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--parent-pid",
            &dead_pid.to_string(),
        ])
        .stdin(Stdio::null())
        .output()
        .expect("run bicycle-router with dead parent PID");

    assert_eq!(
        output.status.code(),
        Some(0),
        "expected clean exit code 0 for dead parent PID, stderr: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn control_token_stdin_combined_with_exit_on_stdin_eof_keeps_running_until_eof() {
    let dir = temp_dir("token-and-eof");
    write_minimal_config(&dir);

    let secret = "sidecar-combo-secret-e2e";
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--control-token-stdin",
            "--exit-on-stdin-eof",
        ])
        .stdin(Stdio::piped());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let mut stdin = child.0.stdin.take().expect("piped stdin");
    stdin.write_all(format!("{secret}\n").as_bytes()).unwrap();
    stdin.flush().unwrap();

    let (ready, ready_line) = read_ready(first_line_handle);

    let client = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{}/control/overview", ready.port);
    let pairing_token = read_pairing_token(&dir);

    assert_eq!(
        client
            .get(&url)
            .bearer_auth(secret)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::OK
    );
    assert_eq!(
        client
            .get(&url)
            .bearer_auth(&pairing_token)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::UNAUTHORIZED
    );

    assert!(
        child.0.try_wait().unwrap().is_none(),
        "router must remain alive until stdin reaches EOF"
    );

    drop(stdin);
    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    assert_eq!(status.code(), Some(0), "expected clean exit code 0");

    let extra_stdout = stdout_handle.join().unwrap();
    let stderr = stderr_handle.join().unwrap();
    let full_stdout = format!("{ready_line}{extra_stdout}");
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );
    assert_secret_not_persisted_or_logged(&dir, secret, &full_stdout, &stderr);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn control_token_stdin_combined_with_immediate_eof_exits_cleanly() {
    let dir = temp_dir("token-immediate-eof");
    write_minimal_config(&dir);

    let secret = "sidecar-immediate-eof-secret";
    let mut child = ChildGuard(
        Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
            .env_remove(CONTROL_TOKEN_ENV)
            .args([
                "--bind",
                "127.0.0.1:0",
                "--data-dir",
                dir.to_str().unwrap(),
                "--control-token-stdin",
                "--exit-on-stdin-eof",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .expect("spawn bicycle-router"),
    );

    let mut stdin = child.0.stdin.take().expect("piped stdin");
    stdin.write_all(format!("{secret}\n").as_bytes()).unwrap();
    stdin.flush().unwrap();
    drop(stdin);

    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    let mut stdout = String::new();
    let mut stderr = String::new();
    if let Some(mut out) = child.0.stdout.take() {
        let _ = out.read_to_string(&mut stdout);
    }
    if let Some(mut err) = child.0.stderr.take() {
        let _ = err.read_to_string(&mut stderr);
    }

    assert_eq!(
        status.code(),
        Some(0),
        "expected clean exit code 0 after immediate EOF, stderr: {stderr}"
    );
    assert_secret_not_persisted_or_logged(&dir, secret, &stdout, &stderr);

    let _ = std::fs::remove_dir_all(&dir);
}

#[cfg(unix)]
#[tokio::test]
async fn sigterm_exits_cleanly_even_with_open_stdin_eof_watcher() {
    let dir = temp_dir("sigterm-open-stdin");
    write_minimal_config(&dir);

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--exit-on-stdin-eof",
        ])
        .stdin(Stdio::piped());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let _stdin = child.0.stdin.take().expect("piped stdin kept open");
    let (ready, _) = read_ready(first_line_handle);

    let client = reqwest::Client::new();
    let health = client
        .get(format!("http://127.0.0.1:{}/healthz", ready.port))
        .send()
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);

    let rc = unsafe { libc::kill(child.0.id() as libc::pid_t, libc::SIGTERM) };
    assert_eq!(rc, 0, "failed to send SIGTERM to bicycle-router");

    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    assert_eq!(
        status.code(),
        Some(0),
        "expected clean exit code 0 on SIGTERM even with open stdin watcher"
    );

    let extra_stdout = stdout_handle.join().unwrap();
    let _stderr = stderr_handle.join().unwrap();
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );
    drop(client);
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn exit_on_stdin_eof_exits_within_drain_timeout_with_open_sse_stream() {
    let dir = temp_dir("stdin-eof-open-sse");
    write_minimal_config(&dir);

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
            "--exit-on-stdin-eof",
        ])
        .stdin(Stdio::piped());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let stdin = child.0.stdin.take().expect("piped stdin");
    let (ready, _) = read_ready(first_line_handle);
    let pairing_token = read_pairing_token(&dir);

    let client = reqwest::Client::new();
    let sse_resp = client
        .get(format!(
            "http://127.0.0.1:{}/control/downloads/events",
            ready.port
        ))
        .bearer_auth(&pairing_token)
        .send()
        .await
        .unwrap();
    assert_eq!(sse_resp.status(), reqwest::StatusCode::OK);
    let content_type = sse_resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(
        content_type.starts_with("text/event-stream"),
        "expected text/event-stream content-type, got {content_type:?}"
    );

    assert!(
        child.0.try_wait().unwrap().is_none(),
        "router must stay running while stdin is open and SSE stream is active"
    );

    let shutdown_start = Instant::now();
    drop(stdin);
    let status = wait_for_exit(&mut child.0, Duration::from_secs(10));
    let elapsed = shutdown_start.elapsed();
    assert_eq!(
        status.code(),
        Some(0),
        "expected clean exit code 0 when stdin closes with open SSE stream"
    );
    assert!(
        elapsed < Duration::from_secs(8),
        "expected bounded drain exit within 8s, took {elapsed:?}"
    );

    let extra_stdout = stdout_handle.join().unwrap();
    let _stderr = stderr_handle.join().unwrap();
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );

    drop(sse_resp);
    drop(client);
    let _ = std::fs::remove_dir_all(&dir);
}

#[cfg(unix)]
#[tokio::test]
async fn second_sigterm_aborts_drain_immediately_with_open_sse_stream() {
    let dir = temp_dir("second-sigterm-sse");
    write_minimal_config(&dir);

    let mut cmd = Command::new(env!("CARGO_BIN_EXE_bicycle-router"));
    cmd.env_remove(CONTROL_TOKEN_ENV)
        .args([
            "--bind",
            "127.0.0.1:0",
            "--data-dir",
            dir.to_str().unwrap(),
        ])
        .stdin(Stdio::null());

    let (mut child, first_line_handle, stdout_handle, stderr_handle) =
        spawn_router_with_piped_stdout(cmd);
    let (ready, _) = read_ready(first_line_handle);
    let pairing_token = read_pairing_token(&dir);

    let client = reqwest::Client::new();
    let sse_resp = client
        .get(format!(
            "http://127.0.0.1:{}/control/downloads/events",
            ready.port
        ))
        .bearer_auth(&pairing_token)
        .send()
        .await
        .unwrap();
    assert_eq!(sse_resp.status(), reqwest::StatusCode::OK);
    let content_type = sse_resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(
        content_type.starts_with("text/event-stream"),
        "expected text/event-stream content-type, got {content_type:?}"
    );

    let rc = unsafe { libc::kill(child.0.id() as libc::pid_t, libc::SIGTERM) };
    assert_eq!(rc, 0, "failed to send first SIGTERM to bicycle-router");

    // Wait until the listener stops accepting new connections so we know the
    // first SIGTERM has been handled and the router is inside its drain window
    // (avoids OS signal coalescing).
    let connect_deadline = Instant::now() + Duration::from_secs(2);
    loop {
        match tokio::net::TcpStream::connect(("127.0.0.1", ready.port)).await {
            Err(_) => break,
            Ok(stream) => drop(stream),
        }
        assert!(
            Instant::now() < connect_deadline,
            "listener did not stop accepting connections after first SIGTERM"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }

    assert!(
        child.0.try_wait().unwrap().is_none(),
        "router should still be draining while SSE stream is held open"
    );

    let second_signal_at = Instant::now();
    let rc = unsafe { libc::kill(child.0.id() as libc::pid_t, libc::SIGTERM) };
    assert_eq!(rc, 0, "failed to send second SIGTERM to bicycle-router");

    let status = wait_for_exit(&mut child.0, Duration::from_secs(5));
    let elapsed = second_signal_at.elapsed();
    assert_eq!(
        status.code(),
        Some(0),
        "expected clean exit code 0 on second SIGTERM"
    );
    assert!(
        elapsed < Duration::from_secs(2),
        "expected second SIGTERM to abort drain promptly, took {elapsed:?}"
    );

    let extra_stdout = stdout_handle.join().unwrap();
    let _stderr = stderr_handle.join().unwrap();
    assert!(
        extra_stdout.is_empty(),
        "unexpected stdout after ready JSON: {extra_stdout:?}"
    );

    drop(sse_resp);
    drop(client);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_rejects_zero_parent_pid_without_ready_json() {
    let dir = temp_dir("zero-parent-pid");
    write_minimal_config(&dir);

    let output = Command::new(env!("CARGO_BIN_EXE_bicycle-router"))
        .env_remove(CONTROL_TOKEN_ENV)
        .args(["--parent-pid", "0", "--data-dir", dir.to_str().unwrap()])
        .stdin(Stdio::null())
        .output()
        .expect("run bicycle-router --parent-pid 0");

    assert_eq!(output.status.code(), Some(2));
    assert!(output.stdout.is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}
