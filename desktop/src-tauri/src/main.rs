// Prevents an extra console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::{
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::{Arc, Mutex},
};

use bicycle_agent::{
    config::{AGENT_CONFIG_FILE_NAME, AgentConfig},
    server as agent_server,
    token::AgentToken,
};
use bicycle_kb::server::{
    self as kb_server,
    config::{KB_CONFIG_FILE_NAME, KbConfig},
    token::KbToken,
};
use bicycle_router::{
    config::{RouterConfig, default_config_path},
    control::{
        access::pairing::{PairingManager, TOKEN_BYTES, random_hex},
        nodes::registry::{DeviceEntry, DeviceRegistry},
    },
    logging,
    server::{self as router_server, RunOptions as RouterRunOptions},
};
use serde::Serialize;
use tauri::Manager;
use tauri_plugin_dialog::DialogExt;
use tokio::sync::watch;

/// Holds the tracing file writer for the app's lifetime.
struct LogState(#[allow(dead_code)] logging::LogGuard);

/// Launcher-visible access endpoints and credentials for the local services.
/// Services bind asynchronously, so commands wait on watch channels until each
/// endpoint is resolved (supporting `port = 0`).
struct AccessState {
    router: watch::Receiver<Option<String>>,
    agent: watch::Receiver<Option<String>>,
    kb: watch::Receiver<Option<String>>,
    router_token: String,
    agent_token: String,
    kb_token: String,
}

#[derive(Serialize)]
struct ServiceAccess {
    endpoint: String,
    token: String,
}

async fn wait_endpoint(mut rx: watch::Receiver<Option<String>>) -> Result<String, String> {
    loop {
        if let Some(endpoint) = rx.borrow().clone() {
            return Ok(endpoint);
        }
        if rx.changed().await.is_err() {
            return Err("local service stopped before becoming ready".to_owned());
        }
    }
}

#[tauri::command]
async fn router_access(state: tauri::State<'_, AccessState>) -> Result<ServiceAccess, String> {
    let endpoint = wait_endpoint(state.router.clone()).await?;
    Ok(ServiceAccess {
        endpoint,
        token: state.router_token.clone(),
    })
}

#[tauri::command]
async fn agent_access(state: tauri::State<'_, AccessState>) -> Result<ServiceAccess, String> {
    let endpoint = wait_endpoint(state.agent.clone()).await?;
    Ok(ServiceAccess {
        endpoint,
        token: state.agent_token.clone(),
    })
}

#[tauri::command]
async fn kb_access(state: tauri::State<'_, AccessState>) -> Result<ServiceAccess, String> {
    let endpoint = wait_endpoint(state.kb.clone()).await?;
    Ok(ServiceAccess {
        endpoint,
        token: state.kb_token.clone(),
    })
}

/// Open the native folder picker and return the chosen directory's absolute
/// path (`None` when the user cancels). Runs on an async worker thread because
/// `blocking_pick_folder` must not run on the main thread.
#[tauri::command]
async fn pick_directory(app: tauri::AppHandle) -> Result<Option<String>, String> {
    let picked = app
        .dialog()
        .file()
        .set_title("选择工作目录")
        .blocking_pick_folder();
    Ok(match picked {
        Some(file_path) => Some(
            file_path
                .into_path()
                .map_err(|err| err.to_string())?
                .to_string_lossy()
                .into_owned(),
        ),
        None => None,
    })
}

/// Owns the PC Local Worker child process and stops it when the app exits.
struct LocalWorkerChild(Arc<Mutex<Option<Child>>>);

impl Drop for LocalWorkerChild {
    fn drop(&mut self) {
        if let Ok(mut slot) = self.0.lock()
            && let Some(mut child) = slot.take()
        {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}

#[derive(Debug, Clone)]
struct LocalWorkerLauncher {
    device_id: String,
    token: String,
    repo_path: PathBuf,
    embedding_only: bool,
}

/// Read the small subset of `local-worker.toml` the launcher needs to
/// pre-register the device token before the Router starts.
fn local_worker_launcher(
    data_dir: &Path,
    router_repo: &Path,
) -> Result<LocalWorkerLauncher, Box<dyn std::error::Error>> {
    let path = data_dir.join("local-worker.toml");
    let value = match std::fs::read_to_string(&path) {
        Ok(text) => toml::from_str::<toml::Value>(&text)?,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            toml::Value::Table(Default::default())
        }
        Err(err) => return Err(Box::new(err)),
    };
    let section = value.get("local_worker");
    let get_str = |key: &str| {
        section
            .and_then(|s| s.get(key))
            .and_then(toml::Value::as_str)
            .map(str::to_owned)
    };
    let device_id = get_str("device_id")
        .filter(|id| !id.trim().is_empty())
        .unwrap_or_else(|| "pc-local".to_owned());
    let repo_path = get_str("repo_path")
        .map(PathBuf::from)
        .unwrap_or_else(|| router_repo.to_path_buf());
    let embedding_only = section
        .and_then(|s| s.get("embedding_only"))
        .and_then(toml::Value::as_bool)
        .unwrap_or(true);

    // Reuse an existing device token or mint a fresh one and persist it in
    // devices.json before the Router loads the registry.
    std::fs::create_dir_all(data_dir)?;
    let registry_path = data_dir.join("devices.json");
    let mut registry = DeviceRegistry::load(registry_path)?;
    let token = get_str("device_token")
        .map(|token| token.trim().to_owned())
        .filter(|token| !token.is_empty())
        .or_else(|| {
            registry
                .get(&device_id)
                .map(|entry| entry.token.clone())
                .filter(|token| !token.is_empty())
        })
        .unwrap_or_else(|| random_hex(TOKEN_BYTES));
    registry.upsert(DeviceEntry {
        id: device_id.clone(),
        name: "PC Local Worker".to_owned(),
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
    registry.save()?;
    Ok(LocalWorkerLauncher {
        device_id,
        token,
        repo_path,
        embedding_only,
    })
}

fn local_worker_exe_name() -> &'static str {
    if cfg!(windows) {
        "bicycle-local-worker.exe"
    } else {
        "bicycle-local-worker"
    }
}

/// Locate `bicycle-local-worker` beside the desktop executable. Debug builds
/// may also look in this checkout's `core/target/{debug,release}` after the
/// workspace split; packaged release builds never walk ancestor directories.
fn find_local_worker_exe() -> Option<PathBuf> {
    let exe_name = local_worker_exe_name();
    let current = std::env::current_exe().ok()?;
    if let Some(dir) = current.parent() {
        let beside = dir.join(exe_name);
        if beside.is_file() {
            return Some(beside);
        }
    }

    if !cfg!(debug_assertions) {
        return None;
    }

    let profiles: &[&str] = &["debug", "release"];
    for ancestor in current.ancestors() {
        let looks_like_repo = ancestor.join("core").join("Cargo.toml").is_file()
            && ancestor.join("desktop").join("Cargo.toml").is_file()
            && ancestor
                .join("core")
                .join("crates")
                .join("local-worker")
                .join("Cargo.toml")
                .is_file();
        if !looks_like_repo {
            continue;
        }
        for profile in profiles {
            let candidate = ancestor
                .join("core")
                .join("target")
                .join(profile)
                .join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        break;
    }
    None
}

fn spawn_local_worker(
    data_dir: &Path,
    worker_addr: std::net::SocketAddr,
    launcher: &LocalWorkerLauncher,
) -> Option<Child> {
    let Some(exe) = find_local_worker_exe() else {
        tracing::warn!("bicycle-local-worker binary not found; PC local inference disabled");
        return None;
    };
    let mut command = Command::new(&exe);
    command
        .arg("--data-dir")
        .arg(data_dir)
        .arg("--router-grpc-url")
        .arg(format!("http://127.0.0.1:{}", worker_addr.port()))
        .arg("--repo-path")
        .arg(&launcher.repo_path)
        .arg("--device-id")
        .arg(&launcher.device_id)
        .env("BICYCLE_LOCAL_WORKER_TOKEN", &launcher.token)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::inherit());
    if !launcher.embedding_only {
        command.arg("--all-models");
    }
    match command.spawn() {
        Ok(child) => {
            tracing::info!(path = %exe.display(), device_id = %launcher.device_id, "spawned PC Local Worker");
            Some(child)
        }
        Err(err) => {
            tracing::warn!(%err, path = %exe.display(), "failed to spawn PC Local Worker");
            None
        }
    }
}

fn main() -> tauri::Result<()> {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .setup(|app| {
            // The desktop app hosts the local services: Router owns worker
            // routing and the model repository; Agent owns desktop sessions;
            // the KB service owns kb.db/RAG; the Local Worker runs as a
            // separate process serving the PC model repository over gRPC.
            let router_config = RouterConfig::load_or_default(&default_config_path())?;
            let agent_config_path = router_config.data_dir.join(AGENT_CONFIG_FILE_NAME);
            let mut agent_config = AgentConfig::load_or_default(&agent_config_path)?;
            agent_config.data_dir = router_config.data_dir.clone();
            let kb_config_path = router_config.data_dir.join(KB_CONFIG_FILE_NAME);
            let mut kb_config = KbConfig::load_or_default(&kb_config_path)?;
            kb_config.data_dir = router_config.data_dir.clone();
            let local_worker =
                local_worker_launcher(&router_config.data_dir, &router_config.repo.path)?;

            // Without this the desktop app had no logs at all (no console in
            // release builds); the guard keeps the file writer alive.
            let log_guard = logging::init(&router_config.log)?;
            app.manage(LogState(log_guard));

            let pairing = PairingManager::load_or_create(
                &router_config.data_dir,
                &router_config.router_name,
            )?;
            let router_token = pairing.identity().token.clone();
            let agent_token = AgentToken::load_or_create(&router_config.data_dir)
                .map_err(|err| std::io::Error::other(err.to_string()))?;
            let agent_secret = agent_token.secret().to_owned();
            let kb_token = KbToken::load_or_create(&router_config.data_dir)
                .map_err(|err| std::io::Error::other(err.to_string()))?;
            let kb_secret = kb_token.secret().to_owned();

            // Runtime-only `/v1` key shared by the Router, Agent and KB
            // service; never persisted to `api_keys.json` or service configs.
            let runtime_api_key = format!("sk-bicycle-{}", random_hex(32));
            agent_config.router_api_key = runtime_api_key.clone();
            kb_config.router_api_key = runtime_api_key.clone();

            let (router_tx, router_rx) = watch::channel(None);
            let (agent_tx, agent_rx) = watch::channel(None);
            let (kb_tx, kb_rx) = watch::channel(None);
            app.manage(AccessState {
                router: router_rx,
                agent: agent_rx,
                kb: kb_rx,
                router_token,
                agent_token: agent_secret,
                kb_token: kb_secret,
            });
            let child_slot: Arc<Mutex<Option<Child>>> = Arc::new(Mutex::new(None));
            app.manage(LocalWorkerChild(child_slot.clone()));

            let data_dir = router_config.data_dir.clone();
            tauri::async_runtime::spawn(async move {
                let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
                let router_ready_sender = router_tx.clone();
                let router_task = tokio::spawn(async move {
                    let mut ready_tx = Some(ready_tx);
                    let result = router_server::run_with_options(
                        router_config,
                        RouterRunOptions {
                            runtime_api_key: Some(runtime_api_key),
                            ..RouterRunOptions::default()
                        },
                        move |bound| {
                            if let Some(tx) = ready_tx.take() {
                                let _ = tx.send(bound);
                            }
                            let _ = router_ready_sender
                                .send(Some(format!("http://127.0.0.1:{}", bound.http.port())));
                            Ok(())
                        },
                    )
                    .await;
                    if let Err(err) = result {
                        tracing::error!("bicycle router stopped: {err:#}");
                    }
                });

                let bound = match ready_rx.await {
                    Ok(bound) => bound,
                    Err(_) => {
                        tracing::error!(
                            "bicycle router failed to start; local services not launched"
                        );
                        return;
                    }
                };

                // Start the independent PC Local Worker process right away.
                if let Some(child) = spawn_local_worker(&data_dir, bound.worker, &local_worker)
                    && let Ok(mut slot) = child_slot.lock()
                {
                    *slot = Some(child);
                }

                let router_http = format!("http://127.0.0.1:{}", bound.http.port());
                agent_config.router_url = router_http.clone();
                kb_config.router_url = router_http;

                let kb_sender = kb_tx.clone();
                tokio::spawn(async move {
                    if let Err(err) = kb_server::run_with_options(
                        kb_config,
                        kb_server::RunOptions {
                            token: Some(kb_token),
                            shutdown: None,
                        },
                        move |bound| {
                            let _ = kb_sender
                                .send(Some(format!("http://127.0.0.1:{}", bound.http.port())));
                            Ok(())
                        },
                    )
                    .await
                    {
                        tracing::error!("bicycle kb service stopped: {err:#}");
                    }
                });

                if let Err(err) = agent_server::run_with_options(
                    agent_config,
                    agent_server::RunOptions {
                        token: Some(agent_token),
                        shutdown: None,
                    },
                    move |bound| {
                        let _ =
                            agent_tx.send(Some(format!("http://127.0.0.1:{}", bound.http.port())));
                        Ok(())
                    },
                )
                .await
                {
                    tracing::error!("bicycle agent stopped: {err:#}");
                }
                let _ = router_task.await;
            });

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            router_access,
            agent_access,
            kb_access,
            pick_directory
        ])
        .run(tauri::generate_context!())
}
