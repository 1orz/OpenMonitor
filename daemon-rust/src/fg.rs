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

/// Check `dumpsys power` for the wakefulness state. On failure, default to
/// `true` (screen on).
fn get_screen_on() -> bool {
    let out = binder::dumpsys("power", &[], CMD_TIMEOUT);
    if out.is_empty() {
        return true; // default
    }
    parse_screen_on(&String::from_utf8_lossy(&out))
}

/// Parse `mWakefulness=` (or `mWakefulnessRaw=` on some builds). Awake is
/// interactive and Dreaming is a lit screensaver; Dozing (AOD / ambient
/// display) and Asleep count as screen off.
fn parse_screen_on(text: &str) -> bool {
    for line in text.lines() {
        let t = line.trim();
        let rest = t
            .strip_prefix("mWakefulness=")
            .or_else(|| t.strip_prefix("mWakefulnessRaw="));
        if let Some(rest) = rest {
            return rest.starts_with("Awake") || rest.starts_with("Dreaming");
        }
    }
    true // default if field not found
}

// ── Tests ───────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::parse_screen_on;

    #[test]
    fn screen_on_parsing() {
        assert!(parse_screen_on("Power Manager State:\n  mWakefulness=Awake\n"));
        assert!(parse_screen_on("  mWakefulness=Dreaming"));
        assert!(!parse_screen_on("  mWakefulness=Dozing"));
        assert!(!parse_screen_on("  mWakefulness=Asleep"));
        assert!(!parse_screen_on("  mWakefulnessRaw=Dozing"));
        assert!(parse_screen_on("no such field")); // default
    }
}
