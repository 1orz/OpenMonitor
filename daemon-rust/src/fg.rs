//! Foreground package / screen-state collector.
//!
//! Runs in its own thread (`om-fg`) with a 2-second cadence and is the
//! authoritative writer of `snapshot.focus`. Detects the current foreground
//! package via `dumpsys activity activities` (primary, filtered through
//! [`crate::focus`] so small-window modes like PiP and OEM 分屏小窗 do not
//! flip the reported app) or `dumpsys window displays` (fallback), and screen
//! wakefulness via `dumpsys power`. Each dump goes through
//! [`crate::binder::dumpsys`] (binder `dump()`, `dumpsys` fallback) with a
//! hard 5-second timeout.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::binder;
use crate::focus::{self, FocusInfo};
use crate::snapshot::SnapshotStore;

/// 5 s ceiling for every dumpsys query (binder dump or subprocess).
const CMD_TIMEOUT: Duration = Duration::from_secs(5);

/// Spawn the foreground-detection thread. Returns immediately.
pub fn start(store: SnapshotStore, exit: Arc<AtomicBool>) {
    thread::Builder::new()
        .name("om-fg".into())
        .spawn(move || run_loop(store, exit))
        .expect("spawn fg thread");
}

fn run_loop(store: SnapshotStore, exit: Arc<AtomicBool>) {
    log::info!("fg: foreground collector started, 2 s cadence");

    loop {
        if exit.load(Ordering::Acquire) {
            log::info!("fg: exit flag set, stopping");
            return;
        }

        let (focus_info, screen_on) = detect();
        store.update(|d| {
            // Preserve the previous pkg/user when the activity dump is empty
            // or pure-PiP: callers (battery sampler, thread monitor, FPS)
            // prefer a sticky "main" app over a blank gap.
            if let Some(info) = focus_info {
                d.focus.pkg = info.pkg;
                d.focus.user_id = info.user_id;
            }
            d.focus.screen_on = screen_on;
        });

        // 2 s cadence — sleep in short ticks to honour the exit flag faster.
        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline {
            if exit.load(Ordering::Acquire) {
                return;
            }
            thread::sleep(Duration::from_millis(100));
        }
    }
}

/// Detect the foreground app and screen-on state.
fn detect() -> (Option<FocusInfo>, bool) {
    let info = get_focused();
    let screen_on = get_screen_on();
    (info, screen_on)
}

// ── Foreground package detection ────────────────────────────────────

fn get_focused() -> Option<FocusInfo> {
    let out = binder::dumpsys("activity", &["activities"], CMD_TIMEOUT);
    let text = String::from_utf8_lossy(&out);
    if let Some(info) = focus::detect_from_activity_dump(&text) {
        return Some(info);
    }

    // Fallback: no usable activity dump. `dumpsys window displays` has no
    // task-mode metadata, so small-window filtering is lost here, but this
    // path only triggers when the primary dump is unavailable.
    let out = binder::dumpsys("window", &["displays"], CMD_TIMEOUT);
    let text = String::from_utf8_lossy(&out);
    focus::detect_from_window_dump(&text)
}

// ── Screen-on detection ─────────────────────────────────────────────

/// Check `dumpsys power` for `mWakefulness=Awake` / `mWakefulness=Asleep`.
/// On failure, default to `true` (screen on).
fn get_screen_on() -> bool {
    let out = binder::dumpsys("power", &[], CMD_TIMEOUT);
    if out.is_empty() {
        return true; // default
    }
    let text = String::from_utf8_lossy(&out);
    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("mWakefulness=") {
            return !rest.starts_with("Asleep");
        }
    }
    true // default if field not found
}

// ── Tests ───────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    #[test]
    fn screen_on_parsing() {
        // `get_screen_on` shells out, so we can only exercise the parser
        // shape here. The substantive parser tests live in `focus` module.
        let awake_line = "mWakefulness=Awake";
        assert!(!awake_line
            .trim()
            .strip_prefix("mWakefulness=")
            .unwrap()
            .starts_with("Asleep"));

        let asleep_line = "mWakefulness=Asleep";
        assert!(asleep_line
            .trim()
            .strip_prefix("mWakefulness=")
            .unwrap()
            .starts_with("Asleep"));
    }
}
