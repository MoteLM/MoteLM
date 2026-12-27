use anyhow::Context;
use bicycle_router::{cli::Cli, logging, server};
use clap::Parser;

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let cli = Cli::try_parse().unwrap_or_else(|err| err.exit());
    let config = cli.load_config().context("load router config")?;
    // Keep the guard alive for the whole run so buffered log lines are flushed.
    let _log_guard = logging::init(&config.log).context("init tracing")?;

    server::run(config).await
}
