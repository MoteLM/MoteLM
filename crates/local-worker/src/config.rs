//! Configuration for the standalone PC Local Worker process.

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

pub const CONFIG_FILE_NAME: &str = "local-worker.toml";
pub const TOKEN_FILE_NAME: &str = "local-worker-token";
pub const TOKEN_ENV: &str = "BICYCLE_LOCAL_WORKER_TOKEN";

pub fn default_data_dir() -> PathBuf {
    if let Some(home) = std::env::var_os("BICYCLE_HOME") {
        return PathBuf::from(home);
    }
    std::env::var_os("USERPROFILE")
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."))
        .join(".bicycle")
}

pub fn default_config_path() -> PathBuf {
    default_data_dir().join(CONFIG_FILE_NAME)
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
pub struct LocalWorkerConfigFile {
    #[serde(default)]
    pub local_worker: LocalWorkerConfig,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct LocalWorkerConfig {
    /// Shared Bicycle data directory (`pairing.json`, token file).
    pub data_dir: PathBuf,
    /// Router repository root; models live in `<repo_path>/models/<id>/`.
    /// `None` uses `<data_dir>/repo`.
    pub repo_path: Option<PathBuf>,
    /// Router gRPC worker endpoint (loopback), e.g. `http://127.0.0.1:8444`.
    pub router_grpc_url: String,
    /// Device id registered on the Router for this PC worker.
    pub device_id: String,
    /// Display name shown on the Router console; empty uses `PC Local Worker`.
    pub name: String,
    /// GPU layers offloaded; `<0` = auto (all layers when a GPU backend exists),
    /// `0` = CPU only.
    pub n_gpu_layers: i32,
    /// Safety bound for the worker's model store, GiB.
    pub quota_gb: u64,
    /// Embedding-only mode (default): advertise only downloaded embedding
    /// models so chat traffic never gets placed on this worker.
    pub embedding_only: bool,
    /// Optional device token override (desktop launcher injects it at runtime).
    /// Empty reads the persisted token, env `BICYCLE_LOCAL_WORKER_TOKEN`, or
    /// first-contact pairing secret from `pairing.json`.
    pub device_token: String,
    /// TLS certificate fingerprint; empty reads `pairing.json`.
    pub tls_fingerprint: Option<String>,
    /// Seconds between model repository rescans pushed to the Router.
    pub scan_interval_secs: u64,
}

impl Default for LocalWorkerConfig {
    fn default() -> Self {
        Self {
            data_dir: default_data_dir(),
            repo_path: None,
            router_grpc_url: "http://127.0.0.1:8444".into(),
            device_id: "pc-local".into(),
            name: "PC Local Worker".into(),
            n_gpu_layers: -1,
            quota_gb: 200,
            embedding_only: true,
            device_token: String::new(),
            tls_fingerprint: None,
            scan_interval_secs: 2,
        }
    }
}

impl LocalWorkerConfig {
    pub fn repo_root(&self) -> PathBuf {
        self.repo_path
            .clone()
            .unwrap_or_else(|| self.data_dir.join("repo"))
    }

    pub fn models_dir(&self) -> PathBuf {
        self.repo_root().join("models")
    }

    pub fn load_or_default(path: &Path) -> Result<Self, ConfigError> {
        if path.exists() {
            let text = std::fs::read_to_string(path)?;
            let value: toml::Value = toml::from_str(&text)?;
            if value.get("local_worker").is_some() {
                let file: LocalWorkerConfigFile = value.try_into()?;
                Ok(file.local_worker)
            } else {
                Ok(value.try_into()?)
            }
        } else {
            let config = Self::default();
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let file = LocalWorkerConfigFile {
                local_worker: config.clone(),
            };
            std::fs::write(path, toml::to_string_pretty(&file)?)?;
            Ok(config)
        }
    }
}

#[derive(Debug, thiserror::Error)]
pub enum ConfigError {
    #[error("io: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid config: {0}")]
    TomlDe(#[from] toml::de::Error),
    #[error("invalid config: {0}")]
    TomlSer(#[from] toml::ser::Error),
}
