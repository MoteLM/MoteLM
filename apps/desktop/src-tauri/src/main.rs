// Prevents an extra console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use bicycle_agent::{
    config::{AGENT_CONFIG_FILE_NAME, AgentConfig},
    server as agent_server,
    token::AgentToken,
};
use bicycle_router::{
    config::{RouterConfig, default_config_path},
    control::access::pairing::PairingManager,
    logging,
    server::{self as router_server, RunOptions as RouterRunOptions},
};
use serde::Serialize;
use tauri::Manager;
use tauri_plugin_dialog::DialogExt;
use tokio::sync::watch;

/// Holds the tracing file writer for the app's lifetime.
struct LogState(#[allow(dead_code)] logging::LogGuard);

/// Launcher-visible access endpoints and credentials for the two local
/// services. Both services bind asynchronously, so commands wait on the watch
/// channels until each endpoint is resolved (supporting `port = 0`).
struct AccessState {
    router: watch::Receiver<Option<String>>,
    agent: watch::Receiver<Option<String>>,
    router_token: String,
    agent_token: String,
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

fn main() -> tauri::Result<()> {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .setup(|app| {
            // The desktop app is the PC host: Router owns worker routing and the
            // model repository; Agent owns desktop sessions/profiles/workspace
            // and calls the Router only through `/v1` HTTP.
            let router_config = RouterConfig::load_or_default(&default_config_path())?;
            let agent_config_path = router_config.data_dir.join(AGENT_CONFIG_FILE_NAME);
            let mut agent_config = AgentConfig::load_or_default(&agent_config_path)?;
            agent_config.data_dir = router_config.data_dir.clone();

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

            // Runtime-only `/v1` key shared by the Router and the local Agent;
            // never persisted to `api_keys.json` or `agent.toml`.
            let runtime_api_key = format!(
                "sk-bicycle-{}",
                bicycle_router::control::access::pairing::random_hex(32)
            );
            agent_config.router_api_key = runtime_api_key.clone();

            let (router_tx, router_rx) = watch::channel(None);
            let (agent_tx, agent_rx) = watch::channel(None);
            app.manage(AccessState {
                router: router_rx,
                agent: agent_rx,
                router_token,
                agent_token: agent_secret,
            });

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
                        tracing::error!("bicycle router failed to start; Agent not launched");
                        return;
                    }
                };

                agent_config.router_url = format!("http://127.0.0.1:{}", bound.http.port());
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
            pick_directory
        ])
        .run(tauri::generate_context!())
}
