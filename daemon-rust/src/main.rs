//! Standalone daemon binary.
//!
//! No CLI flags — launch mode and data directory are derived from `getuid()`:
//!
//!   uid 0    (root via libsu)         → LaunchMode::Libsu, /data/data/<pkg>/files
//!   uid 2000 (shell via Shizuku/adb)  → LaunchMode::Adb,   /data/local/tmp/openmonitor
//!
//! Double-forks into the background, writes xLog-style pipe logs to
//! `<data_dir>/daemon/daemon.log`, and serves length-prefixed JSON frames on
//! `127.0.0.1:9876`. Mutual HMAC handshake is required before any frame other
//! than `hello` / `server_hello` is honoured (see [`openmonitor_daemon::auth`]).

use std::path::PathBuf;
use std::process::ExitCode;

use openmonitor_daemon::core::{LaunchMode, DaemonConfig};

const APP_PACKAGE: &str = "com.cloudorz.openmonitor";

fn main() -> ExitCode {
    // ---- argv parsing (minimal, no clap dep for binary size) ----
    for arg in std::env::args().skip(1) {
        match arg.as_str() {
            "--help" | "-h" => {
                eprintln!(
                    "openmonitor-daemon\n\nFlags:\n  --help, -h    show this help"
                );
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("openmonitor-daemon: unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }

    // UID whitelist: root (0) and shell (2000) are the only allowed launchers.
    let uid = unsafe { libc::getuid() };
    if uid != 0 && uid != 2000 {
        eprintln!("openmonitor-daemon: refused — uid {uid} not in [0, 2000]");
        return ExitCode::from(2);
    }

    let (launch_mode, data_dir) = if uid == 0 {
        (
            LaunchMode::Libsu,
            PathBuf::from(format!("/data/data/{APP_PACKAGE}/files")),
        )
    } else {
        (
            LaunchMode::Adb,
            PathBuf::from("/data/local/tmp/openmonitor"),
        )
    };

    openmonitor_daemon::logging::init("openmonitor-daemon");

    // IMPORTANT: read launcher signals *before* daemonize(). The double-fork
    // reparents us to PID 1 and the parent cmdline / environ / supp-groups
    // we want to inspect are inherited at exec time and visible only via
    // the original process tree.
    let signals = openmonitor_daemon::launcher::read_signals();
    let launcher = openmonitor_daemon::launcher::classify(signals.as_view());
    let has_readproc = signals.supplementary_groups.contains(&3009);
    log::info!(
        "openmonitor-daemon starting: uid={uid} mode={launch_mode:?} launcher={launcher} \
         ppid={ppid} parent={parent:?} groups={groups:?} readproc={has_readproc} \
         data_dir={data_dir:?}",
        ppid = signals.ppid,
        parent = signals.parent_cmdline,
        groups = signals.supplementary_groups,
    );
    if uid == 2000 && !has_readproc {
        log::warn!(
            "supplementary group 3009 (readproc) missing — under hidepid=invisible \
             the daemon will only see its own pid. This typically means the launcher \
             dropped supplementary groups (detected as launcher={launcher}). Use a \
             real `adb shell` entry point or root mode for full process visibility."
        );
    }

    if let Err(e) = daemonize(&data_dir) {
        log::error!("daemonize failed: {e}");
        return ExitCode::from(3);
    }

    let config = DaemonConfig {
        data_dir: Some(data_dir),
        launcher,
    };
    match openmonitor_daemon::core::run_daemon(launch_mode, config) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            log::error!("daemon exited with error: {e}");
            ExitCode::from(1)
        }
    }
}

/// POSIX double-fork daemonize. Closes inherited stdio so the launching shell
/// (libsu / Shizuku UserService) sees EOF immediately — otherwise the
/// Runtime.exec reader on the Android side blocks forever on the pipe.
///
/// stdout / stderr are redirected to `<data_dir>/logs/stdio.log` (append) so
/// Rust panics and any native `eprintln!` still land somewhere grep-able.
/// This file is *not* the primary log: the `logtap` thread subscribes to
/// `logd` and writes filtered logs to `<data_dir>/logs/<ts>.log`. The stdio
/// sink only catches what can't go through `__android_log_print`.
fn daemonize(data_dir: &std::path::Path) -> std::io::Result<()> {
    use nix::unistd::{fork, setsid, ForkResult};
    use std::os::unix::io::AsRawFd;

    match unsafe { fork() }.map_err(io_err)? {
        ForkResult::Parent { .. } => std::process::exit(0),
        ForkResult::Child => {}
    }

    setsid().map_err(io_err)?;

    match unsafe { fork() }.map_err(io_err)? {
        ForkResult::Parent { .. } => std::process::exit(0),
        ForkResult::Child => {}
    }

    std::env::set_current_dir("/").ok();

    if let Ok(null) = std::fs::OpenOptions::new().read(true).open("/dev/null") {
        unsafe { libc::dup2(null.as_raw_fd(), 0); }
    }

    let logs_dir = data_dir.join("logs");
    let _ = std::fs::create_dir_all(&logs_dir);
    let log_path = logs_dir.join("stdio.log");
    let log_file = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path)
        .or_else(|_| std::fs::OpenOptions::new().write(true).open("/dev/null"));
    if let Ok(f) = log_file {
        unsafe {
            libc::dup2(f.as_raw_fd(), 1);
            libc::dup2(f.as_raw_fd(), 2);
        }
    }

    Ok(())
}

fn io_err<E: std::fmt::Display>(e: E) -> std::io::Error {
    std::io::Error::other(e.to_string())
}
