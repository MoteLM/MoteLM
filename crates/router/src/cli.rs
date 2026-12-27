//! CLI parsing for the headless `bicycle-router` backend and desktop Sidecar launches.

use std::{
    fmt,
    io::BufRead,
    net::{IpAddr, SocketAddr},
    path::PathBuf,
};

use clap::Parser;

use crate::{
    config::{CONFIG_FILE_NAME, RouterConfig, default_config_path},
    control::access::ControlToken,
};

/// Environment variable supplying a launch-level session control token.
pub const CONTROL_TOKEN_ENV: &str = "BICYCLE_CONTROL_TOKEN";

/// Errors while resolving a launch-level control token from CLI, stdin, or env.
///
/// Variants intentionally never carry or format the raw token value.
#[derive(Debug, thiserror::Error)]
pub enum ControlTokenError {
    #[error("--control-token and --control-token-stdin cannot be used together")]
    ConflictingSources,
    #[error("control token from {origin} must not be empty or whitespace-only")]
    Empty { origin: &'static str },
    #[error("{CONTROL_TOKEN_ENV} must be valid UTF-8")]
    InvalidEnvUtf8,
    #[error("failed to read control token from stdin: {0}")]
    StdinRead(#[source] std::io::Error),
}

/// `0.1.0 (fa47b58)`: crate version plus the commit this binary was built from.
pub const VERSION: &str = concat!(
    env!("CARGO_PKG_VERSION"),
    " (",
    env!("BICYCLE_GIT_HASH"),
    ")"
);

/// Headless router CLI. Desktop Sidecar hosts pass `--bind` and `--data-dir`
/// to isolate listen address and on-disk state from the default user profile.
#[derive(Parser)]
#[command(
    name = "bicycle-router",
    version = VERSION,
    about = "Headless backend: model repository, device registry, scheduling and OpenAI-compatible API. Can also run as a desktop Sidecar.",
    after_help = "Without arguments, reads the default config path. Set BICYCLE_CONTROL_TOKEN (or pass --control-token / --control-token-stdin) to guard /control/* with a launch-level session token instead of pairing.json."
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

    /// Launch-level session control token guarding `/control/*` (overrides
    /// `pairing.json` and `BICYCLE_CONTROL_TOKEN`). Prefer `--control-token-stdin`
    /// or `BICYCLE_CONTROL_TOKEN` to avoid exposing secrets in process arguments.
    #[arg(long, value_name = "token", conflicts_with = "control_token_stdin")]
    pub control_token: Option<String>,

    /// Read a single-line launch-level session control token from stdin
    /// (trailing `\r`/`\n` trimmed). Takes precedence over `BICYCLE_CONTROL_TOKEN`
    /// and cannot be combined with `--control-token`.
    #[arg(long, conflicts_with = "control_token")]
    pub control_token_stdin: bool,

    /// Exit gracefully when standard input reaches EOF. Useful when launched
    /// as a desktop Sidecar so the router terminates when the host exits.
    /// When combined with `--control-token-stdin`, the first line is read as
    /// the token and stdin is then monitored until EOF.
    #[arg(long)]
    pub exit_on_stdin_eof: bool,

    /// Exit gracefully when the specified parent process ID is no longer alive
    /// (must be greater than 0).
    #[arg(long, value_name = "pid", value_parser = parse_parent_pid)]
    pub parent_pid: Option<u32>,

    /// Optional config file path. Defaults to `<data-dir>/config.toml` when
    /// `--data-dir` is set, otherwise the process default config path.
    #[arg(value_name = "config_path")]
    pub config_path: Option<PathBuf>,
}

impl fmt::Debug for Cli {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Cli")
            .field("bind", &self.bind)
            .field("data_dir", &self.data_dir)
            .field(
                "control_token",
                &self.control_token.as_ref().map(|_| "<redacted>"),
            )
            .field("control_token_stdin", &self.control_token_stdin)
            .field("exit_on_stdin_eof", &self.exit_on_stdin_eof)
            .field("parent_pid", &self.parent_pid)
            .field("config_path", &self.config_path)
            .finish()
    }
}

impl Cli {
    /// Resolve the optional launch-level control token from CLI flag, stdin, or
    /// `BICYCLE_CONTROL_TOKEN`. Explicit CLI input always takes precedence over
    /// the environment variable.
    pub fn resolve_control_token(&self) -> Result<Option<ControlToken>, ControlTokenError> {
        let env_token = match std::env::var(CONTROL_TOKEN_ENV) {
            Ok(value) => Ok(Some(value)),
            Err(std::env::VarError::NotPresent) => Ok(None),
            Err(std::env::VarError::NotUnicode(_)) => Err(ControlTokenError::InvalidEnvUtf8),
        };
        if self.control_token_stdin && self.control_token.is_none() {
            let stdin = std::io::stdin();
            self.resolve_control_token_from(env_token, stdin.lock())
        } else {
            self.resolve_control_token_from(env_token, std::io::empty())
        }
    }

    /// Testable core of [`Self::resolve_control_token`].
    pub fn resolve_control_token_from<R: BufRead>(
        &self,
        env_token: Result<Option<String>, ControlTokenError>,
        mut stdin: R,
    ) -> Result<Option<ControlToken>, ControlTokenError> {
        if self.control_token.is_some() && self.control_token_stdin {
            return Err(ControlTokenError::ConflictingSources);
        }
        if let Some(raw) = &self.control_token {
            return ControlToken::new(raw.clone())
                .map(Some)
                .ok_or(ControlTokenError::Empty {
                    origin: "--control-token",
                });
        }
        if self.control_token_stdin {
            let mut line = String::new();
            stdin
                .read_line(&mut line)
                .map_err(ControlTokenError::StdinRead)?;
            let trimmed = line.trim_end_matches(['\r', '\n']);
            return ControlToken::new(trimmed)
                .map(Some)
                .ok_or(ControlTokenError::Empty {
                    origin: "--control-token-stdin",
                });
        }
        match env_token? {
            Some(raw) => ControlToken::new(raw)
                .map(Some)
                .ok_or(ControlTokenError::Empty {
                    origin: CONTROL_TOKEN_ENV,
                }),
            None => Ok(None),
        }
    }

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

fn parse_parent_pid(raw: &str) -> Result<u32, String> {
    let pid: u32 = raw
        .parse()
        .map_err(|_| format!("invalid parent PID '{raw}': expected a positive integer"))?;
    if pid == 0 {
        return Err("parent PID must be greater than 0".to_owned());
    }
    Ok(pid)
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
            ["bicycle-router", "--control-token"].as_slice(),
        ] {
            let err = Cli::try_parse_from(args).unwrap_err();
            assert_eq!(err.exit_code(), 2, "{args:?} should exit 2: {err}");
            assert!(err.use_stderr(), "{args:?} should print to stderr");
        }
    }

    #[test]
    fn control_token_flag_supports_separate_and_equals_forms() {
        let separate = parse(&["bicycle-router", "--control-token", "flag-secret-1"]);
        let token = separate
            .resolve_control_token_from(Ok(None), std::io::empty())
            .unwrap()
            .expect("token");
        assert!(token.matches("flag-secret-1"));

        let equals = parse(&["bicycle-router", "--control-token=flag-secret-2"]);
        let token = equals
            .resolve_control_token_from(Ok(None), std::io::empty())
            .unwrap()
            .expect("token");
        assert!(token.matches("flag-secret-2"));
    }

    #[test]
    fn control_token_reads_env_when_cli_flags_are_absent() {
        let cli = parse(&["bicycle-router"]);
        let token = cli
            .resolve_control_token_from(Ok(Some("env-secret".into())), std::io::empty())
            .unwrap()
            .expect("token");
        assert!(token.matches("env-secret"));

        let none = cli
            .resolve_control_token_from(Ok(None), std::io::empty())
            .unwrap();
        assert!(none.is_none());
    }

    #[test]
    fn control_token_stdin_reads_first_line_and_trims_newlines() {
        let cli = parse(&["bicycle-router", "--control-token-stdin"]);
        for (input, expected) in [
            ("stdin-lf\n", "stdin-lf"),
            ("stdin-crlf\r\n", "stdin-crlf"),
            ("stdin-eof", "stdin-eof"),
            ("first-line\nsecond-line\n", "first-line"),
        ] {
            let token = cli
                .resolve_control_token_from(Ok(None), std::io::Cursor::new(input))
                .unwrap()
                .expect("token");
            assert!(token.matches(expected), "input {input:?} mismatch");
        }
    }

    #[test]
    fn cli_control_token_sources_override_env_even_when_env_is_invalid() {
        let flag = parse(&["bicycle-router", "--control-token", "flag-wins"]);
        let token = flag
            .resolve_control_token_from(Ok(Some("env-loses".into())), std::io::empty())
            .unwrap()
            .expect("token");
        assert!(token.matches("flag-wins"));

        let token = flag
            .resolve_control_token_from(Err(super::ControlTokenError::InvalidEnvUtf8), std::io::empty())
            .unwrap()
            .expect("token");
        assert!(token.matches("flag-wins"));

        let stdin_cli = parse(&["bicycle-router", "--control-token-stdin"]);
        let token = stdin_cli
            .resolve_control_token_from(
                Ok(Some("env-loses".into())),
                std::io::Cursor::new("stdin-wins\n"),
            )
            .unwrap()
            .expect("token");
        assert!(token.matches("stdin-wins"));

        let token = stdin_cli
            .resolve_control_token_from(
                Err(super::ControlTokenError::InvalidEnvUtf8),
                std::io::Cursor::new("stdin-wins\n"),
            )
            .unwrap()
            .expect("token");
        assert!(token.matches("stdin-wins"));
    }

    #[test]
    fn control_token_flag_and_stdin_conflict_is_rejected_without_leaking_token() {
        let secret = "do-not-leak-this-secret";
        let err = Cli::try_parse_from([
            "bicycle-router",
            "--control-token",
            secret,
            "--control-token-stdin",
        ])
        .unwrap_err();
        assert_eq!(err.kind(), ErrorKind::ArgumentConflict);
        assert_eq!(err.exit_code(), 2);
        assert!(err.use_stderr());
        assert!(!err.to_string().contains(secret));

        let direct = Cli {
            bind: None,
            data_dir: None,
            control_token: Some(secret.into()),
            control_token_stdin: true,
            exit_on_stdin_eof: false,
            parent_pid: None,
            config_path: None,
        };
        let err = direct
            .resolve_control_token_from(Ok(None), std::io::empty())
            .unwrap_err();
        assert!(matches!(err, super::ControlTokenError::ConflictingSources));
        assert!(!err.to_string().contains(secret));
    }

    #[test]
    fn empty_or_whitespace_control_token_is_rejected_from_every_source() {
        for raw in ["", "   ", "\t "] {
            let flag = parse(&["bicycle-router", "--control-token", raw]);
            // Must reject instead of falling back to a valid env token.
            let err = flag
                .resolve_control_token_from(Ok(Some("valid-env".into())), std::io::empty())
                .unwrap_err();
            assert!(matches!(
                err,
                super::ControlTokenError::Empty {
                    origin: "--control-token"
                }
            ));
        }

        let stdin_cli = parse(&["bicycle-router", "--control-token-stdin"]);
        for input in ["", "\n", "\r\n", "  \t\n"] {
            let err = stdin_cli
                .resolve_control_token_from(
                    Ok(Some("valid-env".into())),
                    std::io::Cursor::new(input),
                )
                .unwrap_err();
            assert!(matches!(
                err,
                super::ControlTokenError::Empty {
                    origin: "--control-token-stdin"
                }
            ));
        }

        let env_cli = parse(&["bicycle-router"]);
        for raw in ["", "   ", "\t\n"] {
            let err = env_cli
                .resolve_control_token_from(Ok(Some(raw.into())), std::io::empty())
                .unwrap_err();
            assert!(matches!(
                err,
                super::ControlTokenError::Empty {
                    origin: super::CONTROL_TOKEN_ENV
                }
            ));
        }

        let err = env_cli
            .resolve_control_token_from(
                Err(super::ControlTokenError::InvalidEnvUtf8),
                std::io::empty(),
            )
            .unwrap_err();
        assert!(matches!(err, super::ControlTokenError::InvalidEnvUtf8));
    }

    #[test]
    fn cli_debug_redacts_control_token() {
        let secret = "debug-redaction-secret";
        let cli = parse(&["bicycle-router", "--control-token", secret]);
        let rendered = format!("{cli:?}");
        assert!(rendered.contains("<redacted>"));
        assert!(!rendered.contains(secret));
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
            "::1"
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

    #[test]
    fn shutdown_flags_default_to_disabled() {
        let cli = parse(&["bicycle-router"]);
        assert!(!cli.exit_on_stdin_eof);
        assert_eq!(cli.parent_pid, None);
    }

    #[test]
    fn exit_on_stdin_eof_and_parent_pid_parse_valid_values() {
        let cli = parse(&["bicycle-router", "--exit-on-stdin-eof"]);
        assert!(cli.exit_on_stdin_eof);
        assert_eq!(cli.parent_pid, None);

        let separate = parse(&["bicycle-router", "--parent-pid", "12345"]);
        assert_eq!(separate.parent_pid, Some(12345));

        let equals = parse(&["bicycle-router", "--parent-pid=12345"]);
        assert_eq!(equals.parent_pid, Some(12345));
    }

    #[test]
    fn invalid_parent_pid_values_are_usage_errors() {
        for args in [
            ["bicycle-router", "--parent-pid", "0"].as_slice(),
            ["bicycle-router", "--parent-pid=0"].as_slice(),
            ["bicycle-router", "--parent-pid", "-1"].as_slice(),
            ["bicycle-router", "--parent-pid", "abc"].as_slice(),
            ["bicycle-router", "--parent-pid"].as_slice(),
        ] {
            let err = Cli::try_parse_from(args).unwrap_err();
            assert_eq!(err.exit_code(), 2, "{args:?} should exit 2: {err}");
            assert!(err.use_stderr(), "{args:?} should print to stderr");
        }
    }

    #[test]
    fn control_token_stdin_combines_with_exit_on_stdin_eof_and_parent_pid() {
        let cli = parse(&[
            "bicycle-router",
            "--control-token-stdin",
            "--exit-on-stdin-eof",
            "--parent-pid",
            "42",
        ]);
        assert!(cli.control_token_stdin);
        assert!(cli.exit_on_stdin_eof);
        assert_eq!(cli.parent_pid, Some(42));

        let token = cli
            .resolve_control_token_from(Ok(None), std::io::Cursor::new("combo-secret\n"))
            .unwrap()
            .expect("token");
        assert!(token.matches("combo-secret"));
    }
}
