//! App-liveness watchdog.
//!
//! When the float monitor is on, the app asks the daemon (via IPC
//! `watchdog_start`) to keep an eye on its process. Every 5 s the watchdog
//! polls `pidof com.cloudorz.openmonitor`; if the app is gone it fires an
//! `am broadcast` at the app's `BootReceiver`, which re-starts
//! `FloatMonitorService` when `float_service_active=true` was persisted in
//! SharedPreferences.
//!
//! The watchdog runs only while the app explicitly holds a subscription —
//! the daemon does not wake up a dead app unprompted.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::subproc;

const APP_PACKAGE: &str = "com.cloudorz.openmonitor";
const BOOT_RECEIVER: &str =
    "com.cloudorz.openmonitor/com.cloudorz.openmonitor.service.BootReceiver";
const ACTION_RESTART: &str = "com.cloudorz.openmonitor.WATCHDOG_RESTART";
const POLL_INTERVAL: Duration = Duration::from_secs(5);
const CMD_TIMEOUT: Duration = Duration::from_secs(5);

/// After this many consecutive "app dead" polls the watchdog self-terminates.
/// Covers the case where `float_service_active=false` (user disabled the
/// float window) so [BootReceiver] ignores our broadcast — no point polling
/// forever in that case. With `POLL_INTERVAL=5s` this gives BootReceiver
/// ~15 s to bring the app back before we give up.
const MAX_CONSECUTIVE_MISSES: u32 = 3;

/// Cloneable handle — all clones share the same running state and thread.
#[derive(Clone)]
pub struct Watchdog {
    inner: Arc<Inner>,
}

struct Inner {
    running: AtomicBool,
    stop: AtomicBool,
    join: Mutex<Option<thread::JoinHandle<()>>>,
}

impl Watchdog {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Inner {
                running: AtomicBool::new(false),
                stop: AtomicBool::new(false),
                join: Mutex::new(None),
            }),
        }
    }

    /// Idempotent. Returns `true` iff this call started a new thread.
    pub fn start(&self) -> bool {
        if self.inner.running.load(Ordering::Acquire) {
            return false;
        }
        let mut guard = self.inner.join.lock().unwrap();
        if self.inner.running.load(Ordering::Acquire) {
            return false;
        }
        if let Some(h) = guard.take() {
            let _ = h.join();
        }
        self.inner.stop.store(false, Ordering::Release);
        self.inner.running.store(true, Ordering::Release);

        let inner = self.inner.clone();
        let handle = thread::Builder::new()
            .name("om-watchdog".into())
            .spawn(move || watchdog_loop(inner))
            .expect("spawn watchdog thread");
        *guard = Some(handle);
        log::info!("watchdog: started (poll {POLL_INTERVAL:?})");
        true
    }

    /// Request a running watchdog to stop. Returns `true` iff it was running.
    pub fn stop(&self) -> bool {
        if !self.inner.running.load(Ordering::Acquire) {
            return false;
        }
        self.inner.stop.store(true, Ordering::Release);
        log::info!("watchdog: stop requested");
        true
    }

    pub fn is_running(&self) -> bool {
        self.inner.running.load(Ordering::Acquire)
    }
}

impl Default for Watchdog {
    fn default() -> Self {
        Self::new()
    }
}

fn watchdog_loop(inner: Arc<Inner>) {
    let tick = Duration::from_millis(250);
    let mut next_poll = Instant::now();
    let mut consecutive_misses: u32 = 0;
    while !inner.stop.load(Ordering::Acquire) {
        let now = Instant::now();
        if now >= next_poll {
            if app_alive() {
                consecutive_misses = 0;
            } else {
                consecutive_misses += 1;
                log::info!(
                    "watchdog: {APP_PACKAGE} not running, broadcasting restart \
                     (miss {consecutive_misses}/{MAX_CONSECUTIVE_MISSES})"
                );
                broadcast_restart();
                if consecutive_misses >= MAX_CONSECUTIVE_MISSES {
                    log::info!(
                        "watchdog: {MAX_CONSECUTIVE_MISSES} consecutive misses — \
                         BootReceiver probably declined (float disabled). Self-stopping."
                    );
                    break;
                }
            }
            next_poll = now + POLL_INTERVAL;
        }
        thread::sleep(tick);
    }
    inner.running.store(false, Ordering::Release);
    log::info!("watchdog: stopped");
}

fn app_alive() -> bool {
    let (out, ok) = subproc::run(&["pidof", APP_PACKAGE], CMD_TIMEOUT);
    if !ok {
        return false;
    }
    !String::from_utf8_lossy(&out).trim().is_empty()
}

fn broadcast_restart() {
    let (out, ok) = subproc::run(
        &["am", "broadcast", "-a", ACTION_RESTART, "-n", BOOT_RECEIVER],
        CMD_TIMEOUT,
    );
    if ok {
        log::debug!("watchdog: broadcast sent ({} bytes stdout)", out.len());
    } else {
        log::warn!(
            "watchdog: broadcast failed: {}",
            String::from_utf8_lossy(&out).trim()
        );
    }
}
