//! CLI parsing for the headless `bicycle-router` backend and desktop Sidecar launches.

use std::{
    net::{IpAddr, SocketAddr},
    path::PathBuf,
};

use clap::Parser;

use crate::config::{CONFIG_FILE_NAME, RouterConfig, default_config_path};

/// `0.1.0 (fa47b58)`: crate version plus the commit this binary was built from.
pub const VERSION: &str = concat!(
    env!("CARGO_PKG_VERSION"),
    " (",
    env!("BICYCLE_GIT_HASH"),
    ")"
);

/// Headless router CLI. Desktop Sidecar hosts pass `--bind` and `--data-dir`
/// to isolate listen address and on-disk state from the default user profile.
#[derive(Debug, Parser)]
#[command(
    name = "bicycle-router",
    version = VERSION,
    about = "Headless backend: model repository, device registry, scheduling and OpenAI-compatible API. Can also run as a desktop Sidecar.",
    after_help = "Without arguments, reads the default config path."
)]
pub struct Cli {
    /// HTTP listen address (`ip:port`). Overrides config `bind` and `port`.
    /// Use `127.0.0.1:0` to bind an ephemeral localhost port.
    #[arg(long, value_name = "ip:port")]
    pub bind: Option<SocketAddr>,

    /// Isolated data root for Sidecar launches. Config defaults to
    /// `<data-dir>/config.toml` unless a positional config path is given.
    /// Also overrides `data_dir`, `repo.path` (`<data-dir>/repo`) and
    /// `log.dir` (`<data-dir>/logs`).
    #[arg(long, value_name = "path")]
    pub data_dir: Option<PathBuf>,

    /// Optional config file path. Defaults to `<data-dir>/config.toml` when
    /// `--data-dir` is set, otherwise the process default config path.
    #[arg(value_name = "config_path")]
    pub config_path: Option<PathBuf>,
}

impl Cli {
    /// Config file to load: positional path, else `<data-dir>/config.toml`,
    /// else the process default (`$BICYCLE_HOME` or `~/.bicycle/config.toml`).
    pub fn resolve_config_path(&self) -> PathBuf {
        if let Some(path) = &self.config_path {
            return path.clone();
        }
        if let Some(data_dir) = &self.data_dir {
            return data_dir.join(CONFIG_FILE_NAME);
        }
        default_config_path()
    }

    /// Load the resolved config file, then apply `--data-dir` and `--bind`.
    pub fn load_config(&self) -> Result<RouterConfig, crate::config::ConfigError> {
        let mut config = RouterConfig::load_or_default(&self.resolve_config_path())?;
        self.apply_overrides(&mut config);
        Ok(config)
    }

    /// Apply Sidecar overrides on top of a loaded config. CLI flags win.
    pub fn apply_overrides(&self, config: &mut RouterConfig) {
        if let Some(data_dir) = &self.data_dir {
            config.data_dir = data_dir.clone();
            config.repo.path = data_dir.join("repo");
            config.log.dir = data_dir.join("logs");
        }
        if let Some(bind) = self.bind {
            config.bind = format_bind_ip(bind.ip());
            config.port = bind.port();
        }
    }
}

/// `RouterConfig.bind` is later joined as `{bind}:{port}`. IPv6 literals need
/// brackets so that string parses as a [`SocketAddr`].
fn format_bind_ip(ip: IpAddr) -> String {
    match ip {
        IpAddr::V4(v4) => v4.to_string(),
        IpAddr::V6(v6) => format!("[{v6}]"),
    }
}

#[cfg(test)]
mod tests {
    use std::{
        net::SocketAddr,
        path::{Path, PathBuf},
        time::{SystemTime, UNIX_EPOCH},
    };

    use clap::{Parser, error::ErrorKind};

    use super::Cli;
    use crate::config::{CONFIG_FILE_NAME, RouterConfig, default_config_path};

    fn parse(args: &[&str]) -> Cli {
        Cli::try_parse_from(args).unwrap_or_else(|err| panic!("parse {args:?}: {err}"))
    }

    fn temp_dir(label: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "bicycle-router-cli-{label}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn no_args_keeps_default_config_path_and_omits_overrides() {
        let cli = parse(&["bicycle-router"]);
        assert_eq!(cli.config_path, None);
        assert_eq!(cli.bind, None);
        assert_eq!(cli.data_dir, None);
        assert_eq!(cli.resolve_config_path(), default_config_path());
    }

    #[test]
    fn positional_config_path_is_preserved() {
        let cli = parse(&["bicycle-router", "/tmp/custom-router.toml"]);
        assert_eq!(
            cli.config_path.as_deref(),
            Some(Path::new("/tmp/custom-router.toml"))
        );
        assert_eq!(
            cli.resolve_config_path(),
            PathBuf::from("/tmp/custom-router.toml")
        );
    }

    #[test]
    fn bind_parses_ipv4_ephemeral_port() {
        let cli = parse(&["bicycle-router", "--bind", "127.0.0.1:0"]);
        assert_eq!(cli.bind, Some("127.0.0.1:0".parse::<SocketAddr>().unwrap()));
    }

    #[test]
    fn bind_parses_ipv6_socket_addr() {
        let cli = parse(&["bicycle-router", "--bind", "[::1]:8443"]);
        assert_eq!(cli.bind, Some("[::1]:8443".parse::<SocketAddr>().unwrap()));
    }

    #[test]
    fn data_dir_without_positional_reads_config_under_that_root() {
        let cli = parse(&["bicycle-router", "--data-dir", "/tmp/sidecar-data"]);
        assert_eq!(
            cli.resolve_config_path(),
            PathBuf::from("/tmp/sidecar-data").join(CONFIG_FILE_NAME)
        );
    }

    #[test]
    fn positional_config_path_wins_over_data_dir_for_the_file_location() {
        let cli = parse(&[
            "bicycle-router",
            "--data-dir",
            "/tmp/sidecar-data",
            "/tmp/explicit.toml",
        ]);
        assert_eq!(
            cli.resolve_config_path(),
            PathBuf::from("/tmp/explicit.toml")
        );
    }

    #[test]
    fn help_and_version_flags_are_recognized() {
        let help = Cli::try_parse_from(["bicycle-router", "--help"]).unwrap_err();
        assert_eq!(help.kind(), ErrorKind::DisplayHelp);
        assert_eq!(help.exit_code(), 0);
        let help_short = Cli::try_parse_from(["bicycle-router", "-h"]).unwrap_err();
        assert_eq!(help_short.kind(), ErrorKind::DisplayHelp);

        let version = Cli::try_parse_from(["bicycle-router", "--version"]).unwrap_err();
        assert_eq!(version.kind(), ErrorKind::DisplayVersion);
        assert_eq!(version.exit_code(), 0);
        let rendered = version.render().to_string();
        assert!(
            rendered.contains("bicycle-router"),
            "version output keeps the bicycle-router name: {rendered}"
        );
        let version_short = Cli::try_parse_from(["bicycle-router", "-V"]).unwrap_err();
        assert_eq!(version_short.kind(), ErrorKind::DisplayVersion);
    }

    #[test]
    fn invalid_arguments_are_usage_errors() {
        for args in [
            ["bicycle-router", "--unknown"].as_slice(),
            ["bicycle-router", "--bind", "not-an-address"].as_slice(),
            ["bicycle-router", "--bind"].as_slice(),
            ["bicycle-router", "--data-dir"].as_slice(),
        ] {
            let err = Cli::try_parse_from(args).unwrap_err();
            assert_eq!(err.exit_code(), 2, "{args:?} should exit 2: {err}");
            assert!(err.use_stderr(), "{args:?} should print to stderr");
        }
    }

    #[test]
    fn bind_overrides_config_bind_and_port() {
        let mut config = RouterConfig {
            bind: "0.0.0.0".into(),
            port: 8443,
            ..RouterConfig::default()
        };
        let cli = parse(&["bicycle-router", "--bind", "127.0.0.1:0"]);
        cli.apply_overrides(&mut config);
        assert_eq!(config.bind, "127.0.0.1");
        assert_eq!(config.port, 0);
    }

    #[test]
    fn ipv6_bind_override_keeps_a_parseable_listen_address() {
        let mut config = RouterConfig::default();
        let cli = parse(&["bicycle-router", "--bind", "[::1]:9000"]);
        cli.apply_overrides(&mut config);
        let listen: SocketAddr = format!("{}:{}", config.bind, config.port)
            .parse()
            .expect("HTTP listen address must parse");
        assert_eq!(listen, "[::1]:9000".parse::<SocketAddr>().unwrap());
        assert_eq!(
            crate::control::nodes::discovery::advertise_host(&config),
            "[::1]"
        );
    }

    #[test]
    fn data_dir_overrides_config_repo_and_log_paths() {
        let data_dir = PathBuf::from("/tmp/sidecar-isolated");
        let mut config = RouterConfig::default();
        config.repo.path = PathBuf::from("/elsewhere/repo");
        config.log.dir = PathBuf::from("/elsewhere/logs");
        let cli = parse(&["bicycle-router", "--data-dir", data_dir.to_str().unwrap()]);
        cli.apply_overrides(&mut config);
        assert_eq!(config.data_dir, data_dir);
        assert_eq!(config.repo.path, data_dir.join("repo"));
        assert_eq!(config.log.dir, data_dir.join("logs"));
    }

    #[test]
    fn bind_takes_priority_over_config_file_bind_and_port() {
        let dir = temp_dir("bind-priority");
        let config_path = dir.join("config.toml");
        std::fs::write(
            &config_path,
            "bind = \"0.0.0.0\"\nport = 8443\nworker_port = 8444\n",
        )
        .unwrap();

        let cli = parse(&[
            "bicycle-router",
            "--bind",
            "127.0.0.1:19001",
            config_path.to_str().unwrap(),
        ]);
        let config = cli.load_config().unwrap();
        assert_eq!(config.bind, "127.0.0.1");
        assert_eq!(config.port, 19001);
        assert_eq!(config.worker_port, 8444);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn data_dir_loads_or_creates_isolated_config_and_paths() {
        let dir = temp_dir("data-dir-load");
        let cli = parse(&["bicycle-router", "--data-dir", dir.to_str().unwrap()]);
        let config = cli.load_config().unwrap();
        assert!(dir.join(CONFIG_FILE_NAME).exists());
        assert_eq!(config.data_dir, dir);
        assert_eq!(config.repo.path, dir.join("repo"));
        assert_eq!(config.log.dir, dir.join("logs"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
