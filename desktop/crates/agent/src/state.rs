//! Shared Agent service state injected into HTTP handlers.

use std::{path::PathBuf, sync::Arc};

use bicycle_llm::agent::store::AgentStore;

use crate::{
    config::AgentConfig,
    service::{ConversationContext, SessionRuntimes},
    store::SessionStore,
    token::AgentToken,
};

#[derive(Clone)]
pub struct AgentState {
    pub config: Arc<AgentConfig>,
    pub sessions: Arc<SessionStore>,
    pub runtimes: SessionRuntimes,
    pub token: AgentToken,
}

impl AgentState {
    pub fn agents(&self) -> AgentStore {
        AgentStore::new(self.sessions.pool())
    }

    /// All extra workspace roots allowed besides `<data_dir>/workspace`:
    /// `[agent.workspace] roots` from config plus directories added from the
    /// console, canonicalized and deduplicated.
    pub async fn workspace_roots(&self) -> Vec<PathBuf> {
        crate::workspace::workspace_roots(&self.config, &self.sessions).await
    }

    pub fn conversation_context(&self) -> ConversationContext {
        ConversationContext {
            config: self.config.clone(),
            sessions: self.sessions.clone(),
            runtimes: self.runtimes.clone(),
        }
    }
}
