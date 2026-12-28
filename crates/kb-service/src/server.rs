//! Knowledge base service bootstrap shared by the standalone binary and the
//! desktop host.

use std::{net::SocketAddr, sync::Arc, time::Duration};

use anyhow::Context;
use bicycle_kb::KbStore;
use serde::{Deserialize, Serialize};
use tokio_util::sync::CancellationToken;

use crate::{
    api::build_router, config::KbConfig, host::HttpKbHost, state::KbState, token::KbToken,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BoundAddrs {
    pub http: SocketAddr,
}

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
            service: "bicycle-kb-service".to_owned(),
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

#[derive(Debug, Clone, Default)]
pub struct RunOptions {
    pub token: Option<KbToken>,
    pub shutdown: Option<CancellationToken>,
}

pub async fn run(config: KbConfig) -> anyhow::Result<()> {
    run_with_options(config, RunOptions::default(), |_| Ok(())).await
}

pub async fn run_with_options<F>(
    mut config: KbConfig,
    options: RunOptions,
    on_ready: F,
) -> anyhow::Result<()>
where
    F: FnOnce(BoundAddrs) -> anyhow::Result<()>,
{
    tokio::fs::create_dir_all(&config.data_dir)
        .await
        .context("create kb data dir")?;
    let store = Arc::new(
        KbStore::open(config.data_dir.join(bicycle_kb::DB_FILE))
            .await
            .context("open knowledge base")?,
    );
    let token = match options.token {
        Some(token) => token,
        None => KbToken::load_or_create(&config.data_dir).context("load kb token")?,
    };
    let host = Arc::new(HttpKbHost::new(&config));
    if let Err(err) = host.refresh_catalog().await {
        tracing::debug!(%err, "could not load router model catalog at KB startup");
    }

    let bind_addr: SocketAddr = format!("{}:{}", config.bind, config.port)
        .parse()
        .context("invalid kb bind address")?;
    let listener = tokio::net::TcpListener::bind(bind_addr)
        .await
        .with_context(|| format!("bind kb listener on {bind_addr}"))?;
    let http_addr = listener
        .local_addr()
        .context("read kb listener local address")?;
    config.port = http_addr.port();

    let state = KbState {
        config: Arc::new(config),
        store,
        host: host.clone(),
        token,
    };
    let app = build_router(state);

    // Keep the model catalog fresh as models are downloaded/deleted on the
    // Router. Failure just keeps the previous snapshot.
    let ticker_host = host;
    let ticker_shutdown = options.shutdown.clone().unwrap_or_default();
    let ticker = tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_secs(2));
        loop {
            tokio::select! {
                _ = ticker_shutdown.cancelled() => return,
                _ = ticker.tick() => {
                    let _ = ticker_host.refresh_catalog().await;
                }
            }
        }
    });

    tracing::info!(addr = %http_addr, "kb service listening (http)");
    on_ready(BoundAddrs { http: http_addr })?;

    match options.shutdown {
        Some(shutdown) => {
            axum::serve(listener, app)
                .with_graceful_shutdown(async move {
                    shutdown.cancelled().await;
                })
                .await
                .context("serve kb http")?;
        }
        None => {
            axum::serve(listener, app).await.context("serve kb http")?;
        }
    }
    ticker.abort();
    Ok(())
}
