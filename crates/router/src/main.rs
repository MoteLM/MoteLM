use anyhow::Context;
use bicycle_router::{cli::Cli, logging, server, shutdown};
use clap::Parser;

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let cli = Cli::try_parse().unwrap_or_else(|err| err.exit());
    let control_token = cli
        .resolve_control_token()
        .context("resolve control token")?;
    let config = cli.load_config().context("load router config")?;
    // Keep the guard alive for the whole run so buffered log lines are flushed.
    let _log_guard = logging::init(&config.log).context("init tracing")?;
    let (_shutdown_watchers, shutdown) =
        shutdown::start_cli_watchers(cli.exit_on_stdin_eof, cli.parent_pid)
            .context("start shutdown watchers")?;

    server::run_with_options(
        config,
        server::RunOptions {
            control_token,
            shutdown: Some(shutdown),
            graceful_shutdown_timeout: None,
            runtime_api_key: None,
        },
        |bound| server::ReadyEvent::from_addr(bound.http).write_line(std::io::stdout().lock()),
    )
    .await
}
