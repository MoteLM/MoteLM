//! Standalone `bicycle-local-worker` PC worker binary.

use std::path::PathBuf;

use bicycle_local_worker::{
    LocalWorkerConfig,
    config::{CONFIG_FILE_NAME, default_config_path},
};
use clap::Parser;
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(
    name = "bicycle-local-worker",
    version,
    about = "PC Local Worker process: serves the PC model repository over the Bicycle worker gRPC protocol."
)]
struct Cli {
    #[arg(long, value_name = "path")]
    data_dir: Option<PathBuf>,
    #[arg(long, value_name = "url")]
    router_grpc_url: Option<String>,
    #[arg(long, value_name = "path")]
    repo_path: Option<PathBuf>,
    #[arg(long, value_name = "id")]
    device_id: Option<String>,
    /// Serve all downloaded models instead of only embedding models.
    #[arg(long)]
    all_models: bool,
    #[arg(value_name = "config_path")]
    config_path: Option<PathBuf>,
}

impl Cli {
    fn resolve_config_path(&self) -> std::path::PathBuf {
        if let Some(path) = &self.config_path {
            return path.clone();
        }
        if let Some(data_dir) = &self.data_dir {
            return data_dir.join(CONFIG_FILE_NAME);
        }
        default_config_path()
    }

    fn load_config(&self) -> anyhow::Result<LocalWorkerConfig> {
        let path = self.resolve_config_path();
        let mut config = LocalWorkerConfig::load_or_default(&path)?;
        if let Some(data_dir) = &self.data_dir {
            config.data_dir = data_dir.clone();
        }
        if let Some(url) = &self.router_grpc_url {
            config.router_grpc_url = url.clone();
        }
        if let Some(repo_path) = &self.repo_path {
            config.repo_path = Some(repo_path.clone());
        }
        if let Some(device_id) = &self.device_id {
            config.device_id = device_id.clone();
        }
        if self.all_models {
            config.embedding_only = false;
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
    bicycle_local_worker::run(config).await
}
