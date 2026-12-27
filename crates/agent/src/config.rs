//! Agent service configuration, stored at `~/.bicycle/agent.toml`.

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

pub const AGENT_CONFIG_FILE_NAME: &str = "agent.toml";

/// Base data directory shared with the Router: `$BICYCLE_HOME`, else
/// `$USERPROFILE/.bicycle` (Windows) or `$HOME/.bicycle`.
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

pub fn default_agent_config_path() -> PathBuf {
    default_data_dir().join(AGENT_CONFIG_FILE_NAME)
}

/// Top-level `agent.toml` shape (`[agent]` table).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
pub struct AgentConfigFile {
    #[serde(default)]
    pub agent: AgentConfig,
}

/// Configuration owned by `bicycle-agent`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct AgentConfig {
    /// Loopback listen address. The Agent service is a PC-local service and
    /// should never be exposed to the LAN.
    pub bind: String,
    /// HTTP port; `0` asks the OS for an ephemeral port at startup.
    pub port: u16,
    /// Shared Bicycle data directory (`agent.db`, `workspace/`, token file).
    pub data_dir: PathBuf,
    /// Base URL of the local Router HTTP API (with or without `/v1`).
    pub router_url: String,
    /// Router `/v1` API key injected by the PC launcher (runtime-only) or read
    /// from config. Empty means the Router `/v1` API is open (development).
    pub router_api_key: String,
    pub workspace: WorkspaceConfig,
    /// Context window budget used for the agent's own context manager.
    pub default_ctx: u32,
    /// Default output token budget when a request does not override it.
    pub default_max_tokens: u32,
    pub sampling: SamplingConfig,
    pub retry: RetryConfig,
    /// SLM cascade orchestration (`auto` sessions start on `slm_model` and
    /// escalate to `escalation_model` when verification rejects the answer).
    pub slm_model: String,
    pub escalation_model: String,
    /// Upstream provider timeout, seconds.
    pub timeout_secs: u64,
    /// Browser origins allowed by CORS. Empty = any origin (development).
    pub allowed_origins: Vec<String>,
    /// Maximum request body size, MiB.
    pub max_body_mb: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct WorkspaceConfig {
    /// Extra directories a session may use as its workspace, besides
    /// `<data_dir>/workspace`.
    pub roots: Vec<PathBuf>,
}

impl Default for WorkspaceConfig {
    fn default() -> Self {
        Self { roots: Vec::new() }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct SamplingConfig {
    pub temperature: f32,
    pub top_p: f32,
    pub top_k: u32,
    pub repeat_penalty: f32,
}

impl Default for SamplingConfig {
    fn default() -> Self {
        Self {
            temperature: 0.8,
            top_p: 0.95,
            top_k: 40,
            repeat_penalty: 1.1,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct RetryConfig {
    pub max_retries: usize,
    pub base_delay_ms: u64,
    pub max_delay_ms: u64,
}

impl Default for RetryConfig {
    fn default() -> Self {
        Self {
            max_retries: 3,
            base_delay_ms: 1000,
            max_delay_ms: 8000,
        }
    }
}

impl Default for AgentConfig {
    fn default() -> Self {
        let data_dir = default_data_dir();
        Self {
            bind: "127.0.0.1".into(),
            port: 0,
            data_dir,
            router_url: "http://127.0.0.1:8443".into(),
            router_api_key: String::new(),
            workspace: WorkspaceConfig::default(),
            default_ctx: 8192,
            default_max_tokens: 4096,
            sampling: SamplingConfig::default(),
            retry: RetryConfig::default(),
            slm_model: String::new(),
            escalation_model: String::new(),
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
            max_body_mb: 16,
        }
    }
}

impl AgentConfig {
    /// True when both `slm_model` and a distinct `escalation_model` are set.
    pub fn cascade_enabled(&self) -> bool {
        !self.slm_model.trim().is_empty()
            && !self.escalation_model.trim().is_empty()
            && self.slm_model.trim() != self.escalation_model.trim()
    }

    /// Load `agent.toml` (accepting either a `[agent]` table or flat top-level
    /// fields), writing defaults first if it does not exist.
    pub fn load_or_default(path: &Path) -> Result<Self, ConfigError> {
        if path.exists() {
            let text = std::fs::read_to_string(path)?;
            let value: toml::Value = toml::from_str(&text)?;
            if value.get("agent").is_some() {
                let file: AgentConfigFile = value.try_into()?;
                Ok(file.agent)
            } else {
                Ok(value.try_into()?)
            }
        } else {
            let config = Self::default();
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let file = AgentConfigFile {
                agent: config.clone(),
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_roundtrip_and_load_agent_table() {
        let config = AgentConfig::default();
        assert_eq!(config.bind, "127.0.0.1");
        assert_eq!(config.port, 0);
        let file = AgentConfigFile {
            agent: config.clone(),
        };
        let text = toml::to_string_pretty(&file).unwrap();
        let parsed: AgentConfigFile = toml::from_str(&text).unwrap();
        assert_eq!(parsed.agent, config);
    }

    #[test]
    fn cascade_requires_two_distinct_models() {
        let mut config = AgentConfig::default();
        assert!(!config.cascade_enabled());
        config.slm_model = "slm".into();
        config.escalation_model = "big".into();
        assert!(config.cascade_enabled());
        config.escalation_model = "slm".into();
        assert!(!config.cascade_enabled());
    }
}
