//! Standalone `bicycle-agent` PC service binary.

use std::{net::SocketAddr, path::PathBuf};

use bicycle_agent::{
    config::{AGENT_CONFIG_FILE_NAME, AgentConfig, default_agent_config_path},
    server::{self, ReadyEvent},
};
use clap::Parser;
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(
    name = "bicycle-agent",
    version,
    about = "PC-side Agent service: desktop sessions, agent profiles, workspace tools and HTTP provider to the local Router /v1 API."
)]
struct Cli {
    /// HTTP listen address (`ip:port`) on loopback. Overrides config bind/port.
    #[arg(long, value_name = "ip:port")]
    bind: Option<SocketAddr>,
    /// Isolated data root (`<data-dir>/agent.toml`, `agent.db`, `workspace/`).
    #[arg(long, value_name = "path")]
    data_dir: Option<PathBuf>,
    /// Router HTTP base URL (with or without `/v1`).
    #[arg(long, value_name = "url")]
    router_url: Option<String>,
    /// Optional config file path.
    #[arg(value_name = "config_path")]
    config_path: Option<PathBuf>,
}

impl Cli {
    fn resolve_config_path(&self) -> PathBuf {
        if let Some(path) = &self.config_path {
            return path.clone();
        }
        if let Some(data_dir) = &self.data_dir {
            return data_dir.join(AGENT_CONFIG_FILE_NAME);
        }
        default_agent_config_path()
    }

    fn load_config(&self) -> anyhow::Result<AgentConfig> {
        let mut config = AgentConfig::load_or_default(&self.resolve_config_path())?;
        if let Some(data_dir) = &self.data_dir {
            config.data_dir = data_dir.clone();
        }
        if let Some(bind) = self.bind {
            config.bind = match bind.ip() {
                std::net::IpAddr::V4(v4) => v4.to_string(),
                std::net::IpAddr::V6(v6) => format!("[{v6}]"),
            };
            config.port = bind.port();
        }
        if let Some(router_url) = &self.router_url {
            config.router_url = router_url.clone();
        }
        Ok(config)
    }
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let cli = Cli::parse();
    let config = cli.load_config()?;
    let filter = match std::env::var("RUST_LOG") {
        Ok(_) => EnvFilter::try_from_default_env()?,
        Err(_) => EnvFilter::new("info"),
    };
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_target(false)
        .with_writer(std::io::stderr)
        .init();

    server::run_with_options(config, server::RunOptions::default(), |bound| {
        ReadyEvent::from_addr(bound.http).write_line(std::io::stdout().lock())
    })
    .await
}
