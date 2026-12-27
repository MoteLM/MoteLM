//! Independent bearer token guarding the Agent service `/control/*` API.

use std::{
    fmt,
    path::{Path, PathBuf},
    sync::Arc,
};

use serde::{Deserialize, Serialize};

pub const TOKEN_FILE: &str = "agent-token.json";

/// Agent control-plane token, kept opaque so it cannot be logged accidentally.
#[derive(Clone)]
pub struct AgentToken(Arc<str>);

#[derive(Debug, Serialize, Deserialize)]
struct TokenFile {
    token: String,
}

impl AgentToken {
    pub fn new(raw: impl Into<String>) -> Option<Self> {
        let raw = raw.into();
        if raw.trim().is_empty() {
            return None;
        }
        Some(Self(Arc::from(raw)))
    }

    /// Load the persistent Agent token from `<data_dir>/agent-token.json`,
    /// generating and saving a fresh token on first start.
    pub fn load_or_create(data_dir: &Path) -> Result<Self, TokenError> {
        let path: PathBuf = data_dir.join(TOKEN_FILE);
        match std::fs::read_to_string(&path) {
            Ok(text) => {
                let file: TokenFile = serde_json::from_str(&text)?;
                Self::new(file.token).ok_or(TokenError::Empty)
            }
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                std::fs::create_dir_all(data_dir)?;
                let token = format!(
                    "agent-{}{}",
                    bicycle_protocol::session::new_request_id(),
                    bicycle_protocol::session::new_request_id()
                );
                let file = TokenFile {
                    token: token.clone(),
                };
                std::fs::write(&path, serde_json::to_string_pretty(&file)?)?;
                Self::new(token).ok_or(TokenError::Empty)
            }
            Err(err) => Err(TokenError::Io(err)),
        }
    }

    pub fn matches(&self, candidate: &str) -> bool {
        constant_time_eq(candidate, &self.0)
    }

    /// Raw token value, for handing to the desktop webview via IPC.
    pub fn secret(&self) -> &str {
        &self.0
    }
}

impl fmt::Debug for AgentToken {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("AgentToken(<redacted>)")
    }
}

pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let a = a.as_bytes();
    let b = b.as_bytes();
    let mut diff = a.len() ^ b.len();
    let len = a.len().max(b.len());
    for i in 0..len {
        let x = a.get(i).copied().unwrap_or(0);
        let y = b.get(i).copied().unwrap_or(0);
        diff |= usize::from(x ^ y);
    }
    diff == 0
}

#[derive(Debug, thiserror::Error)]
pub enum TokenError {
    #[error("io: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid token file: {0}")]
    Json(#[from] serde_json::Error),
    #[error("agent token must not be empty")]
    Empty,
}
