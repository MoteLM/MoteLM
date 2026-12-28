//! PC Local Worker process.
//!
//! Runs the same `worker-core` session + `worker-llama` engine stack as a
//! phone, connecting back to the local Router over loopback gRPC. Keeping it
//! out of the Router crate removes `llama.cpp` from the Router's default build
//! and process while preserving the single worker protocol.

pub mod config;

use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use bicycle_protocol::{
    manifest::{ModelManifest, ModelType},
    v1::Backend,
};
use bicycle_worker_core::session::{Session, SessionConfig};
use bicycle_worker_llama::LlamaEngine;
use serde::Deserialize;

pub use config::LocalWorkerConfig;

#[derive(Debug, thiserror::Error)]
pub enum LocalWorkerError {
    #[error("invalid worker config: {0}")]
    Config(String),
    #[error("worker session failed: {0}")]
    Session(#[from] bicycle_worker_core::session::SessionError),
}

#[derive(Debug, Default, Deserialize)]
struct PairingFile {
    #[serde(default)]
    pairing_secret: String,
    #[serde(default)]
    cert_fingerprint: Option<String>,
}

fn read_pairing(data_dir: &Path) -> PairingFile {
    std::fs::read_to_string(data_dir.join("pairing.json"))
        .ok()
        .and_then(|text| serde_json::from_str(&text).ok())
        .unwrap_or_default()
}

fn resolve_auth(config: &LocalWorkerConfig) -> (String, String, Option<String>) {
    let pairing = read_pairing(&config.data_dir);
    let token_file = config.data_dir.join(config::TOKEN_FILE_NAME);
    let token = if !config.device_token.trim().is_empty() {
        config.device_token.trim().to_owned()
    } else if let Ok(env_token) = std::env::var(config::TOKEN_ENV) {
        if !env_token.trim().is_empty() {
            env_token.trim().to_owned()
        } else {
            fallback_token(&token_file, &pairing)
        }
    } else {
        fallback_token(&token_file, &pairing)
    };
    let pairing_secret = if token.is_empty() {
        pairing.pairing_secret.clone()
    } else {
        String::new()
    };
    let fingerprint = config
        .tls_fingerprint
        .clone()
        .filter(|value| !value.trim().is_empty())
        .or(pairing.cert_fingerprint);
    (token, pairing_secret, fingerprint)
}

fn fallback_token(token_file: &Path, pairing: &PairingFile) -> String {
    if let Ok(token) = std::fs::read_to_string(token_file) {
        let token = token.trim();
        if !token.is_empty() {
            return token.to_owned();
        }
    }
    let _ = pairing;
    String::new()
}

/// Downloaded model ids in the repository, optionally restricted to embedding
/// models for the dedicated embedding node.
pub fn scan_downloaded_models(models_dir: &Path, embedding_only: bool) -> Vec<String> {
    let mut models = Vec::new();
    let Ok(entries) = std::fs::read_dir(models_dir) else {
        return models;
    };
    for entry in entries.flatten() {
        let dir = entry.path();
        if !dir.is_dir() {
            continue;
        }
        let Ok(text) = std::fs::read_to_string(dir.join("manifest.json")) else {
            continue;
        };
        let Ok(manifest) = serde_json::from_str::<ModelManifest>(&text) else {
            continue;
        };
        if embedding_only && manifest.model_type != ModelType::Embedding {
            continue;
        }
        if dir.join(&manifest.file).is_file() {
            models.push(manifest.id);
        }
    }
    models.sort();
    models
}

/// Backend label advertised by a PC worker.
pub fn pc_backend(n_gpu_layers: i32) -> Backend {
    if n_gpu_layers == 0 || !LlamaEngine::gpu_offload_supported() {
        return Backend::Cpu;
    }
    if cfg!(target_os = "macos") {
        Backend::Metal
    } else {
        Backend::Vulkan
    }
}

/// Build the worker session configuration from local worker settings.
pub fn build_session_config(config: &LocalWorkerConfig) -> SessionConfig {
    let name = if config.name.trim().is_empty() {
        "PC Local Worker".to_owned()
    } else {
        config.name.trim().to_owned()
    };
    let (token, pairing_secret, tls_fingerprint) = resolve_auth(config);
    let models_dir = config.models_dir();
    let installed = scan_downloaded_models(&models_dir, config.embedding_only);
    let mut session_config = SessionConfig::new(
        config.router_grpc_url.clone(),
        config.device_id.clone(),
        token,
        name,
    );
    session_config.pairing_secret = pairing_secret;
    session_config.tls_fingerprint = tls_fingerprint;
    session_config.installed_models = installed;
    // Models already live in the PC repository: disable phone-style copies.
    session_config.model_dir = PathBuf::new();
    session_config.backend = pc_backend(config.n_gpu_layers);
    session_config.quota_bytes = config.quota_gb << 30;
    session_config.reconnect = true;
    session_config.device_token_file = Some(config.data_dir.join(config::TOKEN_FILE_NAME));
    session_config.device.platform = "pc".to_owned();
    session_config.device.os_version =
        format!("{} {}", std::env::consts::OS, std::env::consts::ARCH);
    session_config.device.device_model = "PC".to_owned();
    session_config.device.app_version = env!("CARGO_PKG_VERSION").to_owned();
    session_config.device.cpu_abi = std::env::consts::ARCH.to_owned();
    session_config
}

/// Run the local worker session, keeping the advertised model list in sync
/// with the PC repository. Reconnects until the Router becomes available.
pub async fn run(config: LocalWorkerConfig) -> anyhow::Result<()> {
    if config.device_id.trim().is_empty() {
        return Err(anyhow::anyhow!("device_id must not be empty"));
    }
    let models_dir = config.models_dir();
    let session_config = build_session_config(&config);
    let engine = LlamaEngine::new(models_dir.clone())
        .with_gpu_layers(config.n_gpu_layers)
        .with_embedding_only(config.embedding_only);
    let session = Session::new(session_config, Box::new(engine));
    let installed = session.installed_models_handle();
    let embedding_only = config.embedding_only;
    let scan_interval = Duration::from_secs(config.scan_interval_secs.max(1));
    let scan_dir = models_dir;
    let scan_task = tokio::spawn(async move {
        let mut ticker = tokio::time::interval(scan_interval);
        loop {
            ticker.tick().await;
            installed.set(scan_downloaded_models(&scan_dir, embedding_only));
        }
    });
    let result = session.run().await;
    scan_task.abort();
    result?;
    Ok(())
}

/// Spawn the local worker as an async task (used by tests and embedders that
/// explicitly want in-process execution; the desktop launches the standalone
/// binary in a separate process).
pub fn spawn(config: LocalWorkerConfig) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        if let Err(err) = run(config).await {
            tracing::warn!(%err, "local worker stopped");
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pc_backend_matches_gpu_layers_setting() {
        assert_eq!(super::pc_backend(0), Backend::Cpu);
        if super::pc_backend(-1) != Backend::Cpu {
            assert_eq!(super::pc_backend(99), super::pc_backend(-1));
            if cfg!(target_os = "macos") {
                assert_eq!(super::pc_backend(-1), Backend::Metal);
            }
        }
    }
}
