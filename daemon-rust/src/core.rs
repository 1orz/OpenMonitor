//! Shared daemon lifecycle: spawn sampler + fps → serve TCP IPC.
//!
//! TCP bind on `127.0.0.1:9876` is the singleton guard — a second daemon
//! attempting to start fails with EADDRINUSE before doing any work.

use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::activity::Activity;
use crate::auth::AuthConfig;
use crate::battery::BatteryController;
use crate::ipc;
use crate::ipc::DaemonInfo;
use crate::snapshot::{SnapshotStore, TopicStore};
use crate::watchdog::Watchdog;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LaunchMode {
    Libsu,
    Shizuku,
    Adb,
}

#[derive(Debug, Clone, Default)]
pub struct DaemonConfig {
    pub data_dir: Option<std::path::PathBuf>,
    /// Detected launcher path (see [`crate::launcher::classify`]). Threaded
    /// down into [`ipc::DaemonInfo`] so the App side displays daemon-truth
    /// instead of its own local "which button did the user press" memory.
    pub launcher: &'static str,
}

pub fn run_daemon(mode: LaunchMode, config: DaemonConfig) -> Result<(), DaemonError> {
    log::info!("run_daemon mode={mode:?} config={config:?}");

    let store = SnapshotStore::new();
    let topics = TopicStore::new();
    let exit_flag: Arc<AtomicBool> = Arc::new(AtomicBool::new(false));

    // Who is connected / is the screen on — collectors slow down or park
    // while nobody is looking (see crate::activity).
    let activity = Activity::new();
    // Created before the collectors: `om-fg` keeps probing focus for the
    // archiver's per-app rows while recording, even with no client.
    let battery_ctrl = config.data_dir.clone().map(BatteryController::new);

    crate::collectors::start_sampler(store.clone(), topics.clone(), activity.clone(), exit_flag.clone());
    crate::collectors::start_proc_sampler(store.clone(), topics.clone(), activity.clone(), exit_flag.clone());
    crate::fg::start(store.clone(), activity.clone(), battery_ctrl.clone(), exit_flag.clone());
    crate::fps::start(store.clone(), activity.clone(), exit_flag.clone());
    if mode == LaunchMode::Libsu {
        // Modem stream: our DCI client connects to the vendor diag-router,
        // sends the activation sequence (SWITCH_LOGGING + DCI register +
        // per-equip_id LOG_CONFIG SET_MASK, see `diag_dci::wire`) and
        // publishes the resulting log packets to diag_log_stream::global().
        //
        // Env override:
        //   OPENMONITOR_DCI_DISABLE=1  — skip the DCI consumer
        #[cfg(target_os = "android")]
        crate::diag_dci::start(exit_flag.clone());
    }
    crate::events::start();
    match (&battery_ctrl, config.data_dir.clone()) {
        (Some(ctrl), Some(data_dir)) => {
            crate::battery::start(ctrl.clone(), store.clone(), exit_flag.clone());
            crate::logtap::start(data_dir, exit_flag.clone());
        }
        _ => log::warn!("run_daemon: no data_dir; battery + logtap disabled"),
    }

    println!("openmonitor-daemon: tcp 127.0.0.1:{}", ipc::TCP_PORT);

    let runner = match mode {
        LaunchMode::Libsu => "root",
        LaunchMode::Shizuku | LaunchMode::Adb => "shell",
    };
    let start_time_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let info = DaemonInfo {
        daemon_version: env!("OPENMONITOR_BUILD_VERSION"),
        git_commit: env!("OPENMONITOR_BUILD_COMMIT"),
        runner,
        launcher: config.launcher,
        pid: std::process::id(),
        start_time_ms,
    };

    // App identity is the APK signing certificate baked in at build time
    // (no shared secret). Same policy for every launch mode; SELinux is not
    // in the loop because the transport is TCP. See [`crate::auth`].
    let auth_cfg = AuthConfig::from_build();

    let watchdog = Watchdog::new();
    ipc::serve(auth_cfg, store, topics, activity, battery_ctrl, config.data_dir, info, watchdog, exit_flag)
        .map_err(DaemonError::Ipc)?;

    log::info!("run_daemon: clean shutdown");
    Ok(())
}

#[derive(Debug)]
pub enum DaemonError {
    Ipc(std::io::Error),
}

impl std::error::Error for DaemonError {}
impl std::fmt::Display for DaemonError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DaemonError::Ipc(e) => write!(f, "ipc failed: {e}"),
        }
    }
}
