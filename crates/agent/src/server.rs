//! Agent service bootstrap used by the standalone binary and the desktop host.

use std::{net::SocketAddr, sync::Arc};

use anyhow::Context;
use serde::{Deserialize, Serialize};
use tokio_util::sync::CancellationToken;

use crate::{
    api::build_router,
    config::AgentConfig,
    service::SessionRuntimes,
    state::AgentState,
    store::{DB_FILE, LEGACY_DB_FILE, SessionStore, import_legacy_sessions},
    token::AgentToken,
};

/// Runtime address resolved after binding the Agent's loopback listener.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BoundAddrs {
    pub http: SocketAddr,
}

/// Single-line machine-readable readiness payload emitted by the standalone
/// `bicycle-agent` binary.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReadyEvent {
    pub event: String,
    pub service: String,
    pub host: String,
    pub port: u16,
    pub version: String,
}

impl ReadyEvent {
    pub const EVENT_READY: &'static str = "ready";

    pub fn from_addr(addr: SocketAddr) -> Self {
        Self {
            event: Self::EVENT_READY.to_owned(),
            service: "bicycle-agent".to_owned(),
            host: addr.ip().to_string(),
            port: addr.port(),
            version: env!("CARGO_PKG_VERSION").to_owned(),
        }
    }

    pub fn write_line<W: std::io::Write>(&self, mut writer: W) -> anyhow::Result<()> {
        let line = serde_json::to_string(self).context("serialize ready event")?;
        writeln!(writer, "{line}").context("write ready event")?;
        writer.flush().context("flush ready event")?;
        Ok(())
    }
}

/// Runtime-only launch options, never persisted to `agent.toml`.
#[derive(Debug, Clone, Default)]
pub struct RunOptions {
    /// Explicit Agent token override; when absent the persistent token in
    /// `<data_dir>/agent-token.json` is loaded or generated.
    pub token: Option<AgentToken>,
    /// Optional graceful shutdown trigger.
    pub shutdown: Option<CancellationToken>,
}

/// Start the Agent service and run until the HTTP listener stops.
pub async fn run(config: AgentConfig) -> anyhow::Result<()> {
    run_with_options(config, RunOptions::default(), |_| Ok(())).await
}

/// Start the Agent service, invoking `on_ready` with the bound loopback
/// address once the HTTP listener is ready to accept connections.
pub async fn run_with_options<F>(
    mut config: AgentConfig,
    options: RunOptions,
    on_ready: F,
) -> anyhow::Result<()>
where
    F: FnOnce(BoundAddrs) -> anyhow::Result<()>,
{
    tokio::fs::create_dir_all(&config.data_dir)
        .await
        .context("create agent data dir")?;
    tokio::fs::create_dir_all(config.data_dir.join("workspace"))
        .await
        .context("create agent workspace dir")?;

    let store = Arc::new(
        SessionStore::open(config.data_dir.join(DB_FILE))
            .await
            .context("open agent database")?,
    );
    match import_legacy_sessions(&store, &config.data_dir.join(LEGACY_DB_FILE)).await {
        Ok(report) if report.already_done => {}
        Ok(report) if report.no_legacy_db => {
            tracing::info!("agent database initialized (no legacy sessions.db)");
        }
        Ok(report) => {
            tracing::info!(
                sessions = report.sessions,
                messages = report.messages,
                agents = report.agents,
                workspace_roots = report.workspace_roots,
                tool_audit = report.tool_audit,
                "imported legacy desktop data from sessions.db"
            );
        }
        Err(err) => {
            // Non-fatal: keep the fresh agent.db usable and retry next start.
            tracing::warn!(%err, "legacy sessions.db import failed; will retry on next start");
        }
    }

    let token = match options.token {
        Some(token) => token,
        None => AgentToken::load_or_create(&config.data_dir).context("load agent token")?,
    };

    let bind_addr: SocketAddr = format!("{}:{}", config.bind, config.port)
        .parse()
        .context("invalid agent bind address")?;
    let listener = tokio::net::TcpListener::bind(bind_addr)
        .await
        .with_context(|| format!("bind agent listener on {bind_addr}"))?;
    let http_addr = listener
        .local_addr()
        .context("read agent listener local address")?;
    config.port = http_addr.port();

    let state = AgentState {
        config: Arc::new(config),
        sessions: store,
        runtimes: SessionRuntimes::default(),
        token,
    };
    let app = build_router(state);

    tracing::info!(addr = %http_addr, "agent listening (http)");
    on_ready(BoundAddrs { http: http_addr })?;

    match options.shutdown {
        Some(shutdown) => {
            axum::serve(listener, app)
                .with_graceful_shutdown(async move {
                    shutdown.cancelled().await;
                })
                .await
                .context("serve agent http")?;
        }
        None => {
            axum::serve(listener, app)
                .await
                .context("serve agent http")?;
        }
    }
    Ok(())
}
