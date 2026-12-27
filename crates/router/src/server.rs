//! Router bootstrap shared by the `bicycle-router` binary and the desktop UI.
//!
//! Starts the HTTP API (OpenAI compatibility, model files, `/control/*`) and the
//! gRPC worker link on their configured ports, then serves until the HTTP
//! server stops.

use std::{
    future::Future,
    net::SocketAddr,
    pin::Pin,
    sync::{Arc, Mutex},
    task::{Context as TaskContext, Poll, ready},
    time::Duration,
};

use anyhow::Context;
use bicycle_protocol::{tls::{TlsIdentity, install_crypto_provider}, version::PROTOCOL_VERSION};
use hyper_util::{
    rt::{TokioExecutor, TokioIo},
    server::conn::auto::Builder as HttpBuilder,
    service::TowerToHyperService,
};
use serde::{Deserialize, Serialize};
use tokio::sync::Mutex as AsyncMutex;
use tokio_rustls::TlsAcceptor;
use tokio_stream::wrappers::TcpListenerStream;

use crate::{
    api::build_router,
    config::RouterConfig,
    control::access::ControlToken,
    control::access::api_keys::ApiKeyStore,
    control::access::pairing::PairingManager,
    control::models::downloader::DownloadManager,
    control::models::repo::ModelRepository,
    control::nodes::discovery::{MdnsBroadcast, SERVICE_TYPE, UDP_DISCOVERY_PORT, UdpResponder},
    control::nodes::registry::DeviceRegistry,
    control::nodes::scheduler::Scheduler,
    control::nodes::worker_link::WorkerLink,
    conversations::{
        service::SessionRuntimes,
        store::{DB_FILE, SessionStore},
    },
    shutdown::ShutdownSignal,
    state::AppState,
};

/// Runtime addresses resolved after binding the router's listeners.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BoundAddrs {
    /// Actual HTTP API socket address (OS-assigned port when configured as `0`).
    pub http: SocketAddr,
    /// Actual worker gRPC socket address (OS-assigned port when configured as `0`).
    pub worker: SocketAddr,
}

/// Incoming TCP stream adapter that enables `TCP_NODELAY` on every accepted
/// socket so small gRPC frames are not delayed by Nagle's algorithm when using
/// `tonic::transport::Server::serve_with_incoming`.
struct TcpNodelayIncoming {
    inner: TcpListenerStream,
}

impl TcpNodelayIncoming {
    fn new(listener: tokio::net::TcpListener) -> Self {
        Self {
            inner: TcpListenerStream::new(listener),
        }
    }
}

impl tokio_stream::Stream for TcpNodelayIncoming {
    type Item = std::io::Result<tokio::net::TcpStream>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<Option<Self::Item>> {
        let item = ready!(Pin::new(&mut self.inner).poll_next(cx));
        Poll::Ready(item.map(|res| {
            res.map(|stream| {
                if let Err(err) = stream.set_nodelay(true) {
                    tracing::warn!(%err, "failed to set TCP_NODELAY on worker connection");
                }
                stream
            })
        }))
    }
}

/// Single-line machine-readable readiness payload emitted on `stdout` by
/// the standalone `bicycle-router` binary for headless / desktop Sidecar
/// integration.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReadyEvent {
    pub event: String,
    pub host: String,
    pub port: u16,
    pub version: String,
    pub protocol_version: u32,
}

impl ReadyEvent {
    pub const EVENT_READY: &'static str = "ready";

    /// Build a readiness payload from the bound HTTP listener address.
    pub fn from_addr(addr: SocketAddr) -> Self {
        Self {
            event: Self::EVENT_READY.to_owned(),
            host: addr.ip().to_string(),
            port: addr.port(),
            version: env!("CARGO_PKG_VERSION").to_owned(),
            protocol_version: PROTOCOL_VERSION,
        }
    }

    /// Serialize as a single compact JSON line (no trailing newline).
    pub fn to_json_line(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string(self)
    }

    /// Write a single JSON line followed by `\n` and immediately flush.
    pub fn write_line<W: std::io::Write>(&self, mut writer: W) -> anyhow::Result<()> {
        let line = self.to_json_line().context("serialize ready event")?;
        writeln!(writer, "{line}").context("write ready event")?;
        writer.flush().context("flush ready event")?;
        Ok(())
    }
}

/// Runtime-only launch options that are never persisted to `config.toml` or
/// `pairing.json`.
#[derive(Debug, Clone, Default)]
pub struct RunOptions {
    /// When set, `/control/*` accepts only this session-level token instead of
    /// the persistent token in `pairing.json`.
    pub control_token: Option<ControlToken>,
    /// Optional shutdown signal triggering graceful teardown of the HTTP
    /// listener, worker gRPC listener, and background tasks.
    pub shutdown: Option<ShutdownSignal>,
}

struct BackgroundTasks {
    worker_grpc: Option<tokio::task::JoinHandle<()>>,
    #[cfg(feature = "local-embeddings")]
    local_worker: Option<tokio::task::JoinHandle<()>>,
    #[cfg(feature = "local-embeddings")]
    warmup: Option<tokio::task::JoinHandle<()>>,
}

impl BackgroundTasks {
    async fn shutdown(mut self, wait_grpc: bool) {
        #[cfg(feature = "local-embeddings")]
        {
            if let Some(handle) = self.warmup.take() {
                handle.abort();
                let _ = handle.await;
            }
            if let Some(handle) = self.local_worker.take() {
                handle.abort();
                let _ = handle.await;
            }
        }
        if let Some(mut handle) = self.worker_grpc.take() {
            if wait_grpc {
                let abort = handle.abort_handle();
                if tokio::time::timeout(Duration::from_secs(2), &mut handle)
                    .await
                    .is_err()
                {
                    tracing::debug!("worker gRPC shutdown timed out; aborting");
                    abort.abort();
                    let _ = handle.await;
                }
            } else {
                handle.abort();
                let _ = handle.await;
            }
        }
    }
}

impl Drop for BackgroundTasks {
    fn drop(&mut self) {
        #[cfg(feature = "local-embeddings")]
        {
            if let Some(handle) = self.warmup.take() {
                handle.abort();
            }
            if let Some(handle) = self.local_worker.take() {
                handle.abort();
            }
        }
        if let Some(handle) = self.worker_grpc.take() {
            handle.abort();
        }
    }
}

async fn wait_for_shutdown(signal: Option<ShutdownSignal>, log_reason: bool) {
    match signal {
        Some(signal) => {
            let reason = signal.wait().await;
            if log_reason {
                tracing::info!(%reason, "shutting down router");
            }
        }
        None => std::future::pending::<()>().await,
    }
}

/// Start every router service. Runs until the HTTP listener fails.
pub async fn run(config: RouterConfig) -> anyhow::Result<()> {
    run_with_options(config, RunOptions::default(), |_| Ok(())).await
}

/// Start every router service, invoking `on_ready` with the actual bound
/// addresses once the HTTP listener is ready to serve.
pub async fn run_with_ready<F>(config: RouterConfig, on_ready: F) -> anyhow::Result<()>
where
    F: FnOnce(BoundAddrs) -> anyhow::Result<()>,
{
    run_with_options(config, RunOptions::default(), on_ready).await
}

/// Start every router service with runtime-only [`RunOptions`], invoking
/// `on_ready` with the actual bound addresses once the HTTP listener is ready
/// to serve.
pub async fn run_with_options<F>(
    mut config: RouterConfig,
    options: RunOptions,
    on_ready: F,
) -> anyhow::Result<()>
where
    F: FnOnce(BoundAddrs) -> anyhow::Result<()>,
{
    tokio::fs::create_dir_all(&config.data_dir)
        .await
        .context("create data dir")?;
    let api_keys = ApiKeyStore::load_or_create(&config.data_dir).context("load api keys")?;
    if config.api.key.is_none() && config.auth_token.is_none() && api_keys.allows_anonymous() {
        tracing::warn!("no API key configured: /v1 is reachable by anyone who can reach this port");
    }
    let api_keys = Arc::new(api_keys);
    tokio::fs::create_dir_all(config.repo.path.join("models"))
        .await
        .context("create model repo dir")?;

    let repo = ModelRepository::open(config.repo.path.clone()).context("open model repository")?;
    match repo.load_catalog() {
        Ok(models) => tracing::info!(models, "model catalog loaded"),
        Err(err) => tracing::warn!(%err, "model catalog skipped"),
    }
    tracing::info!(
        models = repo.len(),
        path = %config.repo.path.display(),
        "model repository loaded"
    );
    let repo = Arc::new(repo);
    let downloads = DownloadManager::new(repo.clone(), config.repo.max_size_gb)
        .context("start model downloader")?
        .with_local_dirs(config.repo.local_dirs.clone());

    let registry = DeviceRegistry::load(config.data_dir.join("devices.json"))
        .context("load device registry")?;
    tracing::info!(devices = registry.len(), "device registry loaded");
    let registry = Arc::new(Mutex::new(registry));

    let pairing = Arc::new(
        PairingManager::load_or_create(&config.data_dir, &config.router_name)
            .context("load pairing identity")?,
    );
    tracing::info!(router_id = %pairing.identity().router_id, "pairing identity ready");

    // TLS identity: generated on first run, pinned by workers via the QR code.
    install_crypto_provider();
    let tls_identity =
        TlsIdentity::load_or_create(&config.data_dir).context("load TLS identity")?;
    let tls_fingerprint = config.tls.then(|| tls_identity.fingerprint.clone());
    // The HTTP API reuses the same identity when it serves TLS itself.
    let http_tls_identity = config.http_tls.then(|| tls_identity.clone());
    pairing
        .set_cert_fingerprint(tls_fingerprint.clone())
        .context("save certificate fingerprint")?;
    tracing::info!(fingerprint = %tls_identity.fingerprint, tls = config.tls, "TLS identity ready");

    let sessions = Arc::new(
        SessionStore::open(config.data_dir.join(DB_FILE))
            .await
            .context("open session history")?,
    );
    let kb = Arc::new(
        bicycle_kb::KbStore::open(config.data_dir.join(bicycle_kb::DB_FILE))
            .await
            .context("open knowledge base")?,
    );

    // Bind listeners before constructing advertised info, model pull URLs and
    // AppState so ephemeral port `0` resolves to the OS-assigned port everywhere.
    if config.port != 0 && config.port == config.worker_port {
        anyhow::bail!(
            "HTTP port and worker_port must differ when non-zero (both are {})",
            config.port
        );
    }
    let http_bind_addr: SocketAddr = format!("{}:{}", config.bind, config.port)
        .parse()
        .context("invalid bind address")?;
    let http_listener = tokio::net::TcpListener::bind(http_bind_addr)
        .await
        .context("bind listener")?;
    let http_addr = http_listener
        .local_addr()
        .context("read listener local address")?;
    config.port = http_addr.port();

    let worker_bind_addr: SocketAddr = format!("{}:{}", config.bind, config.worker_port)
        .parse()
        .context("invalid worker address")?;
    let worker_listener = tokio::net::TcpListener::bind(worker_bind_addr)
        .await
        .with_context(|| format!("bind worker listener on {worker_bind_addr}"))?;
    let worker_addr = worker_listener
        .local_addr()
        .context("read worker listener local address")?;
    config.worker_port = worker_addr.port();

    // Clone the identity out of the lock: a MutexGuard held across an await
    // makes the whole future non-Send, which breaks the Tauri runtime spawn.
    let identity = pairing.identity().clone();

    // Address phones dial for this PC. mDNS publishes it as an A record only:
    // an IPv6 address resolved by the phone cannot reach the IPv4 worker port.
    let advertise_host = crate::control::nodes::discovery::advertise_host(&config);
    let advertise_ip = advertise_host
        .parse::<std::net::Ipv4Addr>()
        .ok()
        .or_else(crate::control::nodes::discovery::default_route_ip);

    // mDNS: advertise the worker endpoint so phones can find this PC. Kept
    // alive for the whole run; failure only loses automatic discovery.
    let _mdns = if config.mdns {
        match MdnsBroadcast::start(&identity, config.worker_port, advertise_ip) {
            Ok(mdns) => {
                tracing::info!(
                    service = SERVICE_TYPE,
                    fullname = mdns.fullname(),
                    port = config.worker_port,
                    "mDNS broadcast started"
                );
                Some(mdns)
            }
            Err(err) => {
                tracing::warn!(%err, "mDNS broadcast unavailable; falling back to cached address or QR pairing");
                None
            }
        }
    } else {
        None
    };

    // UDP fallback: phones broadcast when the network filters mDNS. Kept
    // alive for the whole run; failure only loses one discovery path.
    let _udp = if config.udp_discovery {
        match UdpResponder::start(&identity, config.worker_port).await {
            Ok(udp) => {
                tracing::info!(port = UDP_DISCOVERY_PORT, "UDP discovery responder started");
                Some(udp)
            }
            Err(err) => {
                tracing::warn!(%err, "UDP discovery unavailable");
                None
            }
        }
    } else {
        None
    };

    // Worker link: phones dial this gRPC endpoint and stay connected.
    let scheduler = Arc::new(AsyncMutex::new(Scheduler::default()));
    let model_pull = crate::control::nodes::model_pull::ModelPull {
        repo: repo.clone(),
        downloads: downloads.clone(),
        advertise_host,
        port: config.port,
        queue: Default::default(),
    };
    let worker_link = WorkerLink::new(pairing.clone(), registry.clone(), scheduler.clone())
        .with_model_pull(model_pull)
        .with_pairing_approval(
            config.pairing.approval,
            Duration::from_secs(config.pairing.approval_timeout_secs.max(5)),
        );
    let workers = worker_link.connections.clone();
    let worker_server = worker_link.into_server();
    let shutdown = options.shutdown;
    let grpc_shutdown = shutdown.clone();
    let tls_identity = config.tls.then_some(tls_identity);
    let worker_grpc_task = tokio::spawn(async move {
        tracing::info!(%worker_addr, tls = tls_identity.is_some(), "worker link listening (grpc)");
        let mut builder = tonic::transport::Server::builder();
        if let Some(identity) = &tls_identity {
            let tls = tonic::transport::ServerTlsConfig::new().identity(
                tonic::transport::Identity::from_pem(&identity.cert_pem, &identity.key_pem),
            );
            builder = match builder.tls_config(tls) {
                Ok(builder) => builder,
                Err(err) => {
                    tracing::error!(%err, "invalid worker TLS config");
                    return;
                }
            };
        }
        if let Err(err) = builder
            .add_service(worker_server)
            .serve_with_incoming_shutdown(
                TcpNodelayIncoming::new(worker_listener),
                wait_for_shutdown(grpc_shutdown, false),
            )
            .await
        {
            tracing::error!(%err, "worker link stopped");
        }
    });

    // Dedicated local embedding worker for the knowledge base. Unlike chat,
    // embeddings run locally by default so building a knowledge base never
    // depends on a phone being online.
    #[cfg(feature = "local-embeddings")]
    let local_worker_task = if config.local_worker.enabled && config.kb.local_embedding {
        let handle = crate::control::nodes::local_worker::spawn_embedding_node(
            &config,
            &registry,
            repo.clone(),
            downloads.clone(),
            tls_fingerprint.clone(),
        );
        tracing::info!(
            device = %config.local_worker.device_id,
            model = %config.kb.embedding_model,
            "local PC embedding node started"
        );
        Some(handle)
    } else {
        None
    };

    if options.control_token.is_some() {
        tracing::info!("launch-level control token configured for /control/*");
    }
    workers.load_sampling_patches(config.data_dir.join("device-sampling.json"));
    let state = AppState {
        config: Arc::new(config),
        repo,
        registry,
        workers,
        scheduler,
        pairing,
        control_token: options.control_token,
        api_keys,
        sessions,
        kb,
        runtimes: SessionRuntimes::default(),
        downloads,
    };
    // Pre-warm the pinned default embedding model on the local embedding node
    // once it is online and the GGUF is present, so the first document upload
    // does not pay cold model-load latency. Best-effort: never blocks startup.
    #[cfg(feature = "local-embeddings")]
    let warmup_task = if state.config.local_worker.enabled && state.config.kb.local_embedding {
        let warm_state = state.clone();
        Some(tokio::spawn(async move {
            let model_id = warm_state
                .repo
                .preferred_embedding_model(Some(&warm_state.config.kb.embedding_model))
                .map(|m| m.id)
                .unwrap_or_default();
            if model_id.is_empty() {
                return;
            }
            let device_id = warm_state.config.local_worker.device_id.clone();
            // Wait for model file on disk (up to 15 minutes to cover background download).
            for _ in 0..1800 {
                if warm_state
                    .repo
                    .get(&model_id)
                    .is_some_and(|m| warm_state.repo.is_downloaded(&m))
                {
                    break;
                }
                tokio::time::sleep(Duration::from_secs(1)).await;
            }
            if !warm_state
                .repo
                .get(&model_id)
                .is_some_and(|m| warm_state.repo.is_downloaded(&m))
            {
                tracing::info!(model = %model_id, "default embedding model not downloaded yet; warm-up deferred");
                return;
            }
            for _ in 0..120 {
                if warm_state.workers.is_online(&device_id).await {
                    let request = bicycle_protocol::v1::EmbedRequest {
                        model_id: model_id.clone(),
                        inputs: vec!["warmup".to_owned()],
                    };
                    let result = tokio::time::timeout(
                        Duration::from_secs(120),
                        crate::inference::embeddings::dispatch_embed_on(
                            &warm_state.inference(),
                            &request,
                            Some(device_id.clone()),
                        ),
                    )
                    .await;
                    match result {
                        Ok(Ok(_)) => tracing::info!(
                            model = %model_id,
                            device = %device_id,
                            "local embedding model loaded and warm"
                        ),
                        Ok(Err(err)) => tracing::warn!(
                            model = %model_id,
                            %err,
                            "local embedding model warm-up failed (will load on first request)"
                        ),
                        Err(_) => tracing::warn!(
                            model = %model_id,
                            "local embedding model warm-up timed out"
                        ),
                    }
                    return;
                }
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
        }))
    } else {
        None
    };

    let background_tasks = BackgroundTasks {
        worker_grpc: Some(worker_grpc_task),
        #[cfg(feature = "local-embeddings")]
        local_worker: local_worker_task,
        #[cfg(feature = "local-embeddings")]
        warmup: warmup_task,
    };

    let app = build_router(state);

    if let Some(reason) = shutdown.as_ref().and_then(ShutdownSignal::reason) {
        tracing::info!(%reason, "shutdown requested before server became ready");
        background_tasks.shutdown(true).await;
        return Ok(());
    }

    tracing::info!(
        addr = %http_addr,
        tls = http_tls_identity.is_some(),
        "router listening (http)"
    );
    on_ready(BoundAddrs {
        http: http_addr,
        worker: worker_addr,
    })?;
    let result = serve_http_with_shutdown(
        app,
        http_listener,
        http_tls_identity,
        wait_for_shutdown(shutdown, true),
    )
    .await;
    background_tasks.shutdown(result.is_ok()).await;
    result
}

/// Serve the HTTP API on `listener`, over TLS when an identity is given.
///
/// The TLS identity is the router's self-signed certificate, shared with the
/// worker link; clients pin its fingerprint (see `bicycle_protocol::tls`).
pub async fn serve_http(
    app: axum::Router,
    listener: tokio::net::TcpListener,
    tls: Option<TlsIdentity>,
) -> anyhow::Result<()> {
    serve_http_with_shutdown(app, listener, tls, std::future::pending()).await
}

/// Serve the HTTP API on `listener` until `shutdown` resolves.
///
/// Plain HTTP delegates directly to `axum::serve(...).with_graceful_shutdown`.
/// TLS stops accepting new connections when `shutdown` completes and waits
/// briefly for active connections to finish before aborting them.
pub async fn serve_http_with_shutdown<F>(
    app: axum::Router,
    listener: tokio::net::TcpListener,
    tls: Option<TlsIdentity>,
    shutdown: F,
) -> anyhow::Result<()>
where
    F: Future<Output = ()> + Send + 'static,
{
    let Some(identity) = tls else {
        axum::serve(listener, app)
            .with_graceful_shutdown(shutdown)
            .await
            .context("serve")?;
        return Ok(());
    };
    let acceptor = TlsAcceptor::from(std::sync::Arc::new(
        identity.http_server_config().context("HTTP TLS config")?,
    ));
    let mut connections = tokio::task::JoinSet::new();
    tokio::pin!(shutdown);
    loop {
        while connections.try_join_next().is_some() {}
        let (stream, peer) = tokio::select! {
            biased;
            () = &mut shutdown => break,
            accepted = listener.accept() => accepted.context("accept")?,
        };
        let acceptor = acceptor.clone();
        let app = app.clone();
        connections.spawn(async move {
            let Ok(stream) = acceptor.accept(stream).await else {
                return;
            };
            let service = TowerToHyperService::new(app);
            if let Err(err) = HttpBuilder::new(TokioExecutor::new())
                .serve_connection_with_upgrades(TokioIo::new(stream), service)
                .await
            {
                tracing::debug!(%peer, %err, "HTTP TLS connection ended");
            }
        });
    }
    drop(listener);
    if tokio::time::timeout(Duration::from_secs(5), async {
        while connections.join_next().await.is_some() {}
    })
    .await
    .is_err()
    {
        tracing::debug!("HTTP TLS graceful shutdown timed out; aborting active connections");
        connections.abort_all();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ready_event_serializes_single_line_json_for_ipv4() {
        let addr: SocketAddr = "127.0.0.1:43210".parse().unwrap();
        let event = ReadyEvent::from_addr(addr);
        let line = event.to_json_line().unwrap();
        assert!(!line.contains('\n'), "ready JSON must be a single line");

        let value: serde_json::Value = serde_json::from_str(&line).unwrap();
        let obj = value.as_object().unwrap();
        assert_eq!(obj.len(), 5);
        assert_eq!(obj["event"], "ready");
        assert_eq!(obj["host"], "127.0.0.1");
        assert_eq!(obj["port"], 43210);
        assert_eq!(obj["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(obj["protocol_version"], PROTOCOL_VERSION);

        let mut buf = Vec::new();
        event.write_line(&mut buf).unwrap();
        let output = String::from_utf8(buf).unwrap();
        assert_eq!(output, format!("{line}\n"));
    }

    #[test]
    fn ready_event_uses_bare_ipv6_host() {
        let addr: SocketAddr = "[::1]:45678".parse().unwrap();
        let event = ReadyEvent::from_addr(addr);
        assert_eq!(event.event, "ready");
        assert_eq!(event.host, "::1");
        assert_eq!(event.port, 45678);
        assert_eq!(event.protocol_version, PROTOCOL_VERSION);
    }

    #[tokio::test]
    async fn tcp_nodelay_incoming_enables_nodelay_on_accepted_streams() {
        use tokio_stream::StreamExt as _;

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let mut incoming = TcpNodelayIncoming::new(listener);

        let _client = tokio::net::TcpStream::connect(addr).await.unwrap();
        let accepted = incoming.next().await.unwrap().unwrap();
        assert!(accepted.nodelay().unwrap());
    }
}
