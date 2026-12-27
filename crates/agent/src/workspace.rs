//! Agent-side workspace configuration over the shared `bicycle-protocol` sandbox.
//!
//! Path validation, whole-file and windowed reads, recursive listings and
//! workspace selection all live in [`bicycle_protocol::workspace`]. Only the
//! agent-specific root discovery (config + `agent.db`) stays here.

use std::path::PathBuf;

pub use bicycle_protocol::workspace::*;

/// All extra workspace roots allowed besides `<data_dir>/workspace`:
/// `[agent.workspace] roots` from config plus directories authorized from the
/// console, canonicalized and deduplicated.
pub async fn workspace_roots(
    config: &crate::config::AgentConfig,
    sessions: &crate::store::SessionStore,
) -> Vec<PathBuf> {
    let stored = sessions.list_workspace_roots().await.unwrap_or_else(|err| {
        tracing::warn!(%err, "cannot load stored workspace roots");
        Vec::new()
    });
    let mut roots: Vec<PathBuf> = Vec::new();
    for root in config.workspace.roots.iter().cloned().chain(stored) {
        if let Ok(canonical) = root.canonicalize()
            && !roots.contains(&canonical)
        {
            roots.push(canonical);
        }
    }
    roots
}
