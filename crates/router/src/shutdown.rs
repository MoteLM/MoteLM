//! Graceful shutdown coordination for headless `bicycle-router` and desktop
//! Sidecar launches.
//!
//! Supports OS signals (`SIGINT` / `SIGTERM`), closing `stdin` (EOF), and
//! polling a host parent process ID across Unix and Windows.

use std::{fmt, io::Read, time::Duration};

use tokio::sync::watch;

/// Default interval between parent-process liveness checks for `--parent-pid`.
pub const DEFAULT_PARENT_POLL_INTERVAL: Duration = Duration::from_millis(250);

/// Cause that initiated a graceful router shutdown.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShutdownReason {
    Signal(&'static str),
    StdinEof,
    ParentExited(u32),
    Requested,
}

impl fmt::Display for ShutdownReason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Signal(name) => write!(f, "received {name}"),
            Self::StdinEof => f.write_str("stdin reached EOF"),
            Self::ParentExited(pid) => write!(f, "parent process {pid} exited"),
            Self::Requested => f.write_str("shutdown requested"),
        }
    }
}

/// Broadcast handle used to trigger a graceful (or forced) shutdown once.
#[derive(Clone, Debug)]
pub struct ShutdownController {
    tx: watch::Sender<Option<ShutdownReason>>,
    force_tx: watch::Sender<Option<ShutdownReason>>,
}

impl ShutdownController {
    /// Create a controller/signal pair. Only the first trigger reason is kept.
    pub fn new() -> (Self, ShutdownSignal) {
        let (tx, rx) = watch::channel(None);
        let (force_tx, force_rx) = watch::channel(None);
        (Self { tx, force_tx }, ShutdownSignal { rx, force_rx })
    }

    /// Request shutdown with `reason`. Returns `true` if this call recorded the
    /// shutdown reason, or `false` if shutdown was already triggered.
    pub fn trigger(&self, reason: ShutdownReason) -> bool {
        let mut triggered = false;
        self.tx.send_if_modified(|current| {
            if current.is_none() {
                *current = Some(reason);
                triggered = true;
                true
            } else {
                false
            }
        });
        triggered
    }

    /// Immediately abort graceful draining with `reason`. Also triggers
    /// graceful shutdown if it has not been triggered yet. Returns `true` if
    /// this call recorded the first force reason.
    pub fn trigger_force(&self, reason: ShutdownReason) -> bool {
        self.trigger(reason);
        let mut triggered = false;
        self.force_tx.send_if_modified(|current| {
            if current.is_none() {
                *current = Some(reason);
                triggered = true;
                true
            } else {
                false
            }
        });
        triggered
    }

    /// Subscribe an additional [`ShutdownSignal`] listener.
    pub fn subscribe(&self) -> ShutdownSignal {
        ShutdownSignal {
            rx: self.tx.subscribe(),
            force_rx: self.force_tx.subscribe(),
        }
    }
}

/// Async listener resolved when the paired [`ShutdownController`] triggers.
#[derive(Clone, Debug)]
pub struct ShutdownSignal {
    rx: watch::Receiver<Option<ShutdownReason>>,
    force_rx: watch::Receiver<Option<ShutdownReason>>,
}

impl ShutdownSignal {
    /// Returns `true` once a shutdown reason has been recorded.
    pub fn is_triggered(&self) -> bool {
        self.rx.borrow().is_some()
    }

    /// Returns the recorded shutdown reason, if already triggered.
    pub fn reason(&self) -> Option<ShutdownReason> {
        *self.rx.borrow()
    }

    /// Returns `true` once a forced shutdown reason has been recorded.
    pub fn is_forced(&self) -> bool {
        self.force_rx.borrow().is_some()
    }

    /// Returns the recorded forced shutdown reason, if already triggered.
    pub fn force_reason(&self) -> Option<ShutdownReason> {
        *self.force_rx.borrow()
    }

    /// Wait until shutdown is triggered and return its reason.
    ///
    /// If the controller is dropped without triggering, this waits forever so
    /// dropping a handle never causes a spurious shutdown.
    pub async fn wait(mut self) -> ShutdownReason {
        loop {
            if let Some(reason) = *self.rx.borrow_and_update() {
                return reason;
            }
            if self.rx.changed().await.is_err() {
                std::future::pending::<()>().await;
            }
        }
    }

    /// Wait until forced shutdown is triggered and return its reason.
    ///
    /// If the controller is dropped without forcing, this waits forever so
    /// dropping a handle never causes a spurious abort.
    pub async fn wait_force(mut self) -> ShutdownReason {
        loop {
            if let Some(reason) = *self.force_rx.borrow_and_update() {
                return reason;
            }
            if self.force_rx.changed().await.is_err() {
                std::future::pending::<()>().await;
            }
        }
    }
}

/// Owns the controller and background watcher tasks for a CLI router process.
///
/// Dropping this aborts async signal/parent watcher tasks. The optional stdin
/// EOF watcher runs on a dedicated OS thread so an open pipe never stalls
/// Tokio runtime shutdown.
pub struct ShutdownWatchers {
    _controller: ShutdownController,
    tasks: Vec<tokio::task::JoinHandle<()>>,
}

impl Drop for ShutdownWatchers {
    fn drop(&mut self) {
        for task in &self.tasks {
            task.abort();
        }
    }
}

/// Start OS signal watchers plus optional stdin-EOF and parent-PID watchers.
///
/// Callers combining `--control-token-stdin` with `exit_on_stdin_eof` must read
/// the control token line from stdin before calling this function.
pub fn start_cli_watchers(
    exit_on_stdin_eof: bool,
    parent_pid: Option<u32>,
) -> std::io::Result<(ShutdownWatchers, ShutdownSignal)> {
    let (controller, signal) = ShutdownController::new();
    let mut tasks = vec![spawn_signal_watcher(controller.clone())];

    if exit_on_stdin_eof {
        spawn_stdin_eof_watcher(controller.clone())?;
    }
    if let Some(pid) = parent_pid {
        tasks.push(spawn_parent_pid_watcher(
            pid,
            DEFAULT_PARENT_POLL_INTERVAL,
            controller.clone(),
        ));
    }

    Ok((
        ShutdownWatchers {
            _controller: controller,
            tasks,
        },
        signal,
    ))
}

/// Spawn a task that triggers graceful shutdown on the first `SIGINT` (or
/// `SIGTERM` on Unix) and triggers forced shutdown if another signal arrives
/// while draining (including when graceful shutdown was initiated by stdin EOF
/// or parent-PID exit).
pub fn spawn_signal_watcher(controller: ShutdownController) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        #[cfg(unix)]
        {
            use tokio::signal::unix::{SignalKind, signal};

            let mut sigint = match signal(SignalKind::interrupt()) {
                Ok(stream) => Some(stream),
                Err(err) => {
                    tracing::warn!(%err, "failed to listen for SIGINT");
                    None
                }
            };
            let mut sigterm = match signal(SignalKind::terminate()) {
                Ok(stream) => Some(stream),
                Err(err) => {
                    tracing::warn!(%err, "failed to listen for SIGTERM");
                    None
                }
            };
            if sigint.is_none() && sigterm.is_none() {
                return;
            }

            loop {
                let name = match (sigint.as_mut(), sigterm.as_mut()) {
                    (Some(int_stream), Some(term_stream)) => {
                        tokio::select! {
                            res = int_stream.recv() => {
                                if res.is_none() { return; }
                                "SIGINT"
                            }
                            res = term_stream.recv() => {
                                if res.is_none() { return; }
                                "SIGTERM"
                            }
                        }
                    }
                    (Some(int_stream), None) => {
                        if int_stream.recv().await.is_none() {
                            return;
                        }
                        "SIGINT"
                    }
                    (None, Some(term_stream)) => {
                        if term_stream.recv().await.is_none() {
                            return;
                        }
                        "SIGTERM"
                    }
                    (None, None) => return,
                };
                let reason = ShutdownReason::Signal(name);
                if controller.trigger(reason) {
                    tracing::info!(%reason, "shutdown signal received; starting graceful drain");
                } else {
                    tracing::warn!(
                        %reason,
                        "second shutdown signal received; aborting graceful drain"
                    );
                    controller.trigger_force(reason);
                    break;
                }
            }
        }

        #[cfg(not(unix))]
        {
            loop {
                if let Err(err) = tokio::signal::ctrl_c().await {
                    tracing::warn!(%err, "failed to listen for SIGINT");
                    return;
                }
                let reason = ShutdownReason::Signal("SIGINT");
                if controller.trigger(reason) {
                    tracing::info!(%reason, "shutdown signal received; starting graceful drain");
                } else {
                    tracing::warn!(
                        %reason,
                        "second shutdown signal received; aborting graceful drain"
                    );
                    controller.trigger_force(reason);
                    break;
                }
            }
        }
    })
}

/// Drain `reader` until EOF or a non-interrupt I/O error.
pub fn wait_for_eof<R: Read>(mut reader: R) {
    let mut buf = [0u8; 256];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(_) => continue,
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => {
                tracing::debug!(%err, "stdin reader ended with error; treating as EOF");
                break;
            }
        }
    }
}

/// Spawn a dedicated OS thread that monitors `std::io::stdin()` for EOF.
///
/// Using an OS thread instead of `tokio::task::spawn_blocking` ensures that
/// Tokio runtime teardown does not hang waiting for an open `stdin` pipe when
/// shutdown is triggered by `SIGINT`, `SIGTERM`, or `--parent-pid`.
/// Reading through `std::io::stdin()` also shares the standard buffer with
/// `Cli::resolve_control_token`, so buffered bytes and immediate EOF after
/// `--control-token-stdin` are handled cleanly.
pub fn spawn_stdin_eof_watcher(controller: ShutdownController) -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("router-stdin-eof".into())
        .spawn(move || {
            wait_for_eof(std::io::stdin());
            let reason = ShutdownReason::StdinEof;
            tracing::info!(%reason, "shutdown trigger received");
            controller.trigger(reason);
        })?;
    Ok(())
}

/// Tracks liveness of a configured host parent process ID.
#[derive(Debug, Clone, Copy)]
pub struct ParentMonitor {
    pid: u32,
    #[cfg(unix)]
    watching_actual_parent: bool,
}

impl ParentMonitor {
    /// Construct a monitor for `pid`.
    ///
    /// On Unix, if `pid` matches the current process's parent PID at startup,
    /// reparenting (`getppid() != pid`) is also treated as parent exit.
    pub fn new(pid: u32) -> Self {
        #[cfg(unix)]
        let watching_actual_parent =
            libc::pid_t::try_from(pid).ok().is_some_and(|raw| raw > 0 && unsafe { libc::getppid() } == raw);

        Self {
            pid,
            #[cfg(unix)]
            watching_actual_parent,
        }
    }

    /// Return `true` if the monitored process is still alive.
    pub fn is_alive(&self) -> bool {
        #[cfg(unix)]
        {
            self.is_alive_unix()
        }
        #[cfg(windows)]
        {
            self.is_alive_windows()
        }
        #[cfg(not(any(unix, windows)))]
        {
            true
        }
    }

    #[cfg(unix)]
    fn is_alive_unix(&self) -> bool {
        let Ok(raw_pid) = libc::pid_t::try_from(self.pid) else {
            return false;
        };
        if raw_pid <= 0 {
            return false;
        }
        if self.watching_actual_parent && unsafe { libc::getppid() } != raw_pid {
            return false;
        }
        let rc = unsafe { libc::kill(raw_pid, 0) };
        let alive_by_signal = if rc == 0 {
            true
        } else {
            matches!(
                std::io::Error::last_os_error().raw_os_error(),
                Some(libc::EPERM)
            )
        };
        #[cfg(target_os = "linux")]
        {
            if !alive_by_signal {
                return false;
            }
            let stat_path = format!("/proc/{raw_pid}/stat");
            match std::fs::read_to_string(&stat_path) {
                Ok(stat) => {
                    if let Some(state) = parse_linux_proc_stat_state(&stat)
                        && matches!(state, 'Z' | 'X' | 'x')
                    {
                        return false;
                    }
                }
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                    if std::path::Path::new("/proc/self/stat").exists() {
                        return false;
                    }
                }
                Err(_) => {}
            }
            true
        }
        #[cfg(not(target_os = "linux"))]
        {
            alive_by_signal
        }
    }

    #[cfg(windows)]
    fn is_alive_windows(&self) -> bool {
        if self.pid == 0 {
            return false;
        }
        const PROCESS_SYNCHRONIZE: u32 = 0x0010_0000;
        const WAIT_TIMEOUT: u32 = 0x0000_0102;
        const ERROR_ACCESS_DENIED: u32 = 5;

        #[link(name = "kernel32")]
        unsafe extern "system" {
            fn OpenProcess(
                desired_access: u32,
                inherit_handle: i32,
                process_id: u32,
            ) -> *mut std::ffi::c_void;
            fn WaitForSingleObject(handle: *mut std::ffi::c_void, milliseconds: u32) -> u32;
            fn CloseHandle(handle: *mut std::ffi::c_void) -> i32;
            fn GetLastError() -> u32;
        }

        let handle = unsafe { OpenProcess(PROCESS_SYNCHRONIZE, 0, self.pid) };
        if handle.is_null() {
            return unsafe { GetLastError() } == ERROR_ACCESS_DENIED;
        }
        let wait = unsafe { WaitForSingleObject(handle, 0) };
        let _ = unsafe { CloseHandle(handle) };
        wait == WAIT_TIMEOUT
    }
}

/// Parse the single-character process state from Linux `/proc/<pid>/stat`.
///
/// The command name in field 2 is wrapped in parentheses and may contain spaces
/// or nested parentheses, so we split from the last `)`.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn parse_linux_proc_stat_state(stat: &str) -> Option<char> {
    let (_, after_comm) = stat.rsplit_once(')')?;
    after_comm.trim_start().chars().next()
}

/// Spawn a periodic poller that triggers shutdown when `pid` exits.
///
/// The first check runs immediately so an already-exited PID triggers shutdown
/// without waiting for a full poll interval.
pub fn spawn_parent_pid_watcher(
    pid: u32,
    interval: Duration,
    controller: ShutdownController,
) -> tokio::task::JoinHandle<()> {
    let monitor = ParentMonitor::new(pid);
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(interval);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if !monitor.is_alive() {
                let reason = ShutdownReason::ParentExited(pid);
                tracing::info!(%reason, "shutdown trigger received");
                controller.trigger(reason);
                break;
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use std::io::Cursor;

    use super::*;

    #[tokio::test]
    async fn shutdown_controller_triggers_before_wait() {
        let (controller, signal) = ShutdownController::new();
        assert!(!signal.is_triggered());
        assert!(controller.trigger(ShutdownReason::StdinEof));
        assert!(signal.is_triggered());
        assert_eq!(signal.reason(), Some(ShutdownReason::StdinEof));
        assert_eq!(signal.wait().await, ShutdownReason::StdinEof);
    }

    #[tokio::test]
    async fn shutdown_controller_triggers_after_wait_and_keeps_first_reason() {
        let (controller, signal) = ShutdownController::new();
        let waiter = tokio::spawn(signal.wait());

        assert!(controller.trigger(ShutdownReason::ParentExited(42)));
        assert!(!controller.trigger(ShutdownReason::StdinEof));

        assert_eq!(waiter.await.unwrap(), ShutdownReason::ParentExited(42));
    }

    #[tokio::test]
    async fn shutdown_controller_supports_force_after_graceful() {
        let (controller, signal) = ShutdownController::new();
        let force_waiter = tokio::spawn(signal.clone().wait_force());

        assert!(controller.trigger(ShutdownReason::Signal("SIGTERM")));
        assert!(signal.is_triggered());
        assert!(!signal.is_forced());
        assert_eq!(signal.force_reason(), None);
        assert!(!controller.trigger(ShutdownReason::StdinEof));

        assert!(controller.trigger_force(ShutdownReason::Signal("SIGINT")));
        assert!(signal.is_forced());
        assert_eq!(signal.reason(), Some(ShutdownReason::Signal("SIGTERM")));
        assert_eq!(
            signal.force_reason(),
            Some(ShutdownReason::Signal("SIGINT"))
        );
        assert!(!controller.trigger_force(ShutdownReason::Signal("SIGTERM")));
        assert_eq!(
            signal.force_reason(),
            Some(ShutdownReason::Signal("SIGINT"))
        );
        assert_eq!(
            force_waiter.await.unwrap(),
            ShutdownReason::Signal("SIGINT")
        );
    }

    #[tokio::test]
    async fn shutdown_controller_trigger_force_also_triggers_graceful() {
        let (controller, signal) = ShutdownController::new();
        assert!(controller.trigger_force(ShutdownReason::Signal("SIGINT")));
        assert!(signal.is_triggered());
        assert!(signal.is_forced());
        assert_eq!(signal.reason(), Some(ShutdownReason::Signal("SIGINT")));
        assert_eq!(
            signal.force_reason(),
            Some(ShutdownReason::Signal("SIGINT"))
        );
    }

    #[test]
    fn wait_for_eof_drains_empty_and_non_empty_readers() {
        wait_for_eof(Cursor::new(b""));
        wait_for_eof(Cursor::new(b"hello\nworld\n"));
        wait_for_eof(Cursor::new(vec![b'x'; 1024]));
    }

    #[test]
    fn parent_monitor_reports_current_process_alive() {
        let monitor = ParentMonitor::new(std::process::id());
        assert!(monitor.is_alive());
    }

    #[test]
    fn parse_linux_proc_stat_state_handles_normal_zombie_and_parens() {
        assert_eq!(
            parse_linux_proc_stat_state("123 (bicycle-router) S 1 123 123 0 -1"),
            Some('S')
        );
        assert_eq!(
            parse_linux_proc_stat_state("124 (my (weird) proc) R 1 124 124 0 -1"),
            Some('R')
        );
        assert_eq!(
            parse_linux_proc_stat_state("125 (dead-helper) Z 1 125 125 0 -1"),
            Some('Z')
        );
        assert_eq!(
            parse_linux_proc_stat_state("126 (exiting) X 1 126 126 0 -1"),
            Some('X')
        );
        assert_eq!(
            parse_linux_proc_stat_state("127 (exiting-lower) x 1 127 127 0 -1"),
            Some('x')
        );
        assert_eq!(parse_linux_proc_stat_state("malformed"), None);
    }
}
