//! Knowledge base service configuration (`~/.bicycle/kb.toml`).

use std::path::{Path, PathBuf};

use bicycle_protocol::manifest::DEFAULT_EMBEDDING_MODEL_ID;
use serde::{Deserialize, Serialize};

pub const KB_CONFIG_FILE_NAME: &str = "kb.toml";

/// Base data directory shared with the Router and Agent (`$BICYCLE_HOME` or
/// `~/.bicycle`).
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

pub fn default_kb_config_path() -> PathBuf {
    default_data_dir().join(KB_CONFIG_FILE_NAME)
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
pub struct KbConfigFile {
    #[serde(default)]
    pub kb: KbConfig,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct KbConfig {
    pub bind: String,
    pub port: u16,
    pub data_dir: PathBuf,
    pub router_url: String,
    pub router_api_key: String,
    /// Pinned default embedding model for collections that omit one or pass
    /// `"auto"`.
    pub embedding_model: String,
    pub default_max_tokens: u32,
    pub temperature: f32,
    pub top_p: f32,
    pub top_k: u32,
    pub repeat_penalty: f32,
    pub timeout_secs: u64,
    pub allowed_origins: Vec<String>,
    pub max_body_mb: usize,
}

impl Default for KbConfig {
    fn default() -> Self {
        Self {
            bind: "127.0.0.1".into(),
            port: 0,
            data_dir: default_data_dir(),
            router_url: "http://127.0.0.1:8443".into(),
            router_api_key: String::new(),
            embedding_model: DEFAULT_EMBEDDING_MODEL_ID.into(),
            default_max_tokens: 4096,
            temperature: 0.2,
            top_p: 0.95,
            top_k: 40,
            repeat_penalty: 1.1,
            timeout_secs: 3600,
            allowed_origins: [
                "tauri://localhost",
                "http://tauri.localhost",
                "http://localhost:1420",
                "http://127.0.0.1:1420",
            ]
            .into_iter()
            .map(str::to_owned)
            .collect(),
            max_body_mb: 32,
        }
    }
}

impl KbConfig {
    pub fn load_or_default(path: &Path) -> Result<Self, ConfigError> {
        if path.exists() {
            let text = std::fs::read_to_string(path)?;
            let value: toml::Value = toml::from_str(&text)?;
            if value.get("kb").is_some() {
                let file: KbConfigFile = value.try_into()?;
                Ok(file.kb)
            } else {
                Ok(value.try_into()?)
            }
        } else {
            let config = Self::default();
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let file = KbConfigFile { kb: config.clone() };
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
