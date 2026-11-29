//! FPS collector — port of `reference/go-daemon/collector/fps.go`.
//!
//! Runs in its own thread (`om-fps`), sampling SurfaceFlinger timestats every
//! 500 ms while a client that wants FPS looks at a live screen; otherwise it
//! parks with timestats disabled (see [`crate::activity`]). Uses the same
//! sticky-layer, BLAST-priority, `--latency` fallback, and PerfDog jank
//! algorithm as the validated Go daemon.
//!
//! Every SurfaceFlinger query goes through [`sf_dump`]: a direct binder
//! `dump()` (see [`crate::binder`]) with a hard 5-second timeout so a slow
//! SurfaceFlinger cannot stall the main data plane; `dumpsys` is the
//! fallback when libbinder_ndk is unusable.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::activity::{interest, Activity};
use crate::binder;
use crate::focus;
use crate::snapshot::SnapshotStore;

/// 5 s ceiling for every SurfaceFlinger / dumpsys query.
const CMD_TIMEOUT: Duration = Duration::from_secs(5);

/// `dumpsys SurfaceFlinger <args>` — straight binder `dump()` into a pipe
/// (no fork+exec per call), `dumpsys` subprocess as fallback.
fn sf_dump(args: &[&str]) -> Vec<u8> {
    binder::dumpsys("SurfaceFlinger", args, CMD_TIMEOUT)
}

/// One frame at 60 Hz — the PerfDog baseline (ms).
const JANK_BASELINE_MS: f64 = 1000.0 / 60.0;

/// Spawn the FPS collector thread. Returns immediately.
pub fn start(store: SnapshotStore, activity: Activity, exit: Arc<AtomicBool>) {
    thread::Builder::new()
        .name("om-fps".into())
        .spawn(move || run_loop(store, activity, exit))
        .expect("spawn fps thread");
}

// ── Internal state ──────────────────────────────────────────────────

struct JankState {
    /// Last processed `actualPresentTime` (ns since boot).
    prev_ts: i64,
    /// Previous frame time (ms).
    prev_frame_time_ms: f64,
    /// Frame time before that (ms).
    prev2_frame_time_ms: f64,
}

impl Default for JankState {
    fn default() -> Self {
        Self { prev_ts: 0, prev_frame_time_ms: 0.0, prev2_frame_time_ms: 0.0 }
    }
}

struct State {
    prev_counts: HashMap<String, i64>,
    prev_time: Option<Instant>,
    prev_focus_pkg: String,

    tracked_layer: String,

    jank: JankState,
    /// Cumulative jank counts for the current app session.
    jank_count: i32,
    big_jank_count: i32,

    zero_streak: u32,
    last_frame_ns: i64,

    consecutive_errors: u32,
    last_reenable: Instant,

    /// Last time we re-probed the tracked layer's active-buffer dimensions
    /// and the display's active refresh rate. `None` = never. Throttled to
    /// avoid running a full `dumpsys SurfaceFlinger` (a few hundred KB on
    /// most devices) every 500 ms.
    last_meta_probe: Option<Instant>,
    /// Layer name in effect at the last meta probe. Re-probe immediately
    /// if the tracked layer changes — buffer geometry typically does too.
    last_meta_layer: String,
    /// A live panel-rate source answered last tick; the meta probe's
    /// nominal active-mode rate must not overwrite it.
    live_refresh: bool,
}

impl State {
    fn new() -> Self {
        Self {
            prev_counts: HashMap::new(),
            prev_time: None,
            prev_focus_pkg: String::new(),
            tracked_layer: String::new(),
            jank: JankState::default(),
            jank_count: 0,
            big_jank_count: 0,
            zero_streak: 0,
            last_frame_ns: 0,
            consecutive_errors: 0,
            last_reenable: Instant::now(),
            last_meta_probe: None,
            last_meta_layer: String::new(),
            live_refresh: false,
        }
    }
}

/// Re-probe layer buffer size + active refresh rate at most this often.
const META_PROBE_INTERVAL: Duration = Duration::from_secs(10);

// ── Main loop ───────────────────────────────────────────────────────

fn run_loop(store: SnapshotStore, activity: Activity, exit: Arc<AtomicBool>) {
    let mut state = State::new();
    // Starts paused: timestats is only switched on once a client that wants
    // FPS is looking at a live screen.
    let mut paused = true;

    loop {
        if exit.load(Ordering::Acquire) {
            log::info!("fps: exit flag set, stopping");
            return;
        }

        // No client, screen off, or nobody asked for FPS: every tick would be
        // two SurfaceFlinger dumps for nobody. Park until that changes.
        let gen = activity.generation();
        if !activity.view().active_for(interest::FPS) {
            if !paused {
                pause(&mut state, &store);
                paused = true;
            }
            activity.wait_since(gen, PAUSED_RECHECK, &exit);
            continue;
        }
        if paused {
            resume(&mut state);
            paused = false;
        }

        sample(&mut state, &store);
        sample_live_refresh(&mut state, &store);

        // 500 ms cadence — sleep in short ticks to honour the exit flag faster.
        let deadline = Instant::now() + Duration::from_millis(500);
        while Instant::now() < deadline {
            if exit.load(Ordering::Acquire) {
                return;
            }
            thread::sleep(Duration::from_millis(50));
        }
    }
}

/// Upper bound on a paused `om-fps` wait; changes normally wake it sooner.
const PAUSED_RECHECK: Duration = Duration::from_secs(30);

/// Stop sampling: switch SurfaceFlinger timestats off (it costs SF work on
/// every frame while enabled) and blank the FPS block so a client arriving
/// later does not read a stale rate.
fn pause(state: &mut State, store: &SnapshotStore) {
    log::info!("fps: nobody watching, pausing (timestats off)");
    sf_dump(&["--timestats", "-disable"]);
    state.zero_streak = 0;
    store.update(|d| {
        d.fps.x100 = 0;
        d.fps.frame_time_avg_x100 = -1;
        d.fps.frame_time_max_x100 = -1;
        d.fps.frame_times_x100 = Vec::new();
    });
}

/// Restart sampling with fresh baselines — deltas must not span the pause.
fn resume(state: &mut State) {
    enable_timestats();
    log::info!("fps: timestats enabled, sampling every 500 ms");
    state.last_reenable = Instant::now();
    state.consecutive_errors = 0;
    state.prev_counts.clear();
    state.prev_time = None;
    state.last_frame_ns = 0;
}

// ── Timestats enable / recovery ─────────────────────────────────────

fn enable_timestats() {
    sf_dump(&["--timestats", "-enable"]);
    sf_dump(&["--timestats", "-clear"]);
}

/// Error-triggered re-enables also `-clear`, so rate-limit them: a screen
/// that stays off/static with an empty dump must not wipe stats every 3 s.
const ERROR_REENABLE_MIN_INTERVAL: Duration = Duration::from_secs(30);

fn reenable_if_needed(state: &mut State) {
    let since = state.last_reenable.elapsed();
    if (state.consecutive_errors >= 6 && since >= ERROR_REENABLE_MIN_INTERVAL)
        || since > Duration::from_secs(600)
    {
        log::info!(
            "fps: re-enabling timestats (errors={}, last_reenable={:.0}s ago)",
            state.consecutive_errors,
            state.last_reenable.elapsed().as_secs_f64()
        );
        enable_timestats();
        state.consecutive_errors = 0;
        state.last_reenable = Instant::now();
        state.prev_counts.clear();
        state.prev_time = None;
    }
}

// ── Core sample cycle ───────────────────────────────────────────────

fn sample(state: &mut State, store: &SnapshotStore) {
    reenable_if_needed(state);

    // Prefer the shared focus state (written by `crate::fg` at 2 s cadence).
    // Falling through to our own `dumpsys` keeps FPS samplable even before
    // `fg` has produced a snapshot or when the activity dump briefly returns
    // nothing (e.g. mid-transition).
    let info = {
        let snap = store.read();
        if !snap.focus.pkg.is_empty() {
            Some((snap.focus.pkg, snap.focus.user_id))
        } else {
            None
        }
    };
    let (pkg, user_id) = match info.or_else(|| get_focused().map(|f| (f.pkg, f.user_id))) {
        Some(f) => f,
        None => {
            state.consecutive_errors += 1;
            return;
        }
    };

    store.update(|d| {
        d.focus.pkg = pkg.clone();
        d.focus.user_id = user_id;
    });

    let counts = match parse_timestats(&pkg) {
        Some(c) => c,
        None => {
            // Dump failed or timestats is disabled (e.g. SurfaceFlinger
            // restart, another profiler ran `-disable`): count toward the
            // re-enable, and try --latency for the same app meanwhile.
            state.consecutive_errors += 1;
            if !(pkg == state.prev_focus_pkg && probe_latency(state, store)) {
                mark_idle(state, store);
            }
            return;
        }
    };
    state.consecutive_errors = 0;

    let now = Instant::now();

    // No matching layers for foreground package — count as idle.
    if counts.is_empty() {
        if pkg == state.prev_focus_pkg && probe_latency(state, store) {
            return;
        }
        mark_idle(state, store);
        return;
    }

    // ── App switch: full reset ──
    if pkg != state.prev_focus_pkg {
        log::info!("fps: app switch: {} → {}", state.prev_focus_pkg, pkg);
        state.prev_focus_pkg = pkg;
        state.prev_counts.clear();
        state.tracked_layer.clear();
        state.prev_time = None;
        state.zero_streak = 0;
        state.last_frame_ns = 0;
        state.jank = JankState::default();
        state.jank_count = 0;
        state.big_jank_count = 0;
        state.last_meta_probe = None;
        state.last_meta_layer.clear();

        for (k, v) in &counts {
            state.prev_counts.insert(k.clone(), *v);
        }
        state.prev_time = Some(now);

        store.update(|d| {
            d.fps.x100 = 0;
            d.fps.jank = 0;
            d.fps.big_jank = 0;
            d.fps.layer.clear();
            d.fps.render_w = -1;
            d.fps.render_h = -1;
            d.fps.frame_time_avg_x100 = -1;
            d.fps.frame_time_max_x100 = -1;
            d.fps.frame_times_x100 = Vec::new();
            // refresh_hz_x100 is a display-level value, not tied to the app —
            // keep the previous reading until the next probe rather than
            // briefly flickering to "unavailable" on every app switch.
        });
        return;
    }

    let prev_time = match state.prev_time {
        Some(t) => t,
        None => {
            for (k, v) in &counts {
                state.prev_counts.insert(k.clone(), *v);
            }
            state.prev_time = Some(now);
            return;
        }
    };

    let dt = now.duration_since(prev_time).as_secs_f64();
    state.prev_time = Some(now);
    if dt <= 0.0 {
        return;
    }

    // ── Compute delta for ALL layers ──
    let mut deltas: HashMap<String, i64> = HashMap::new();
    for (layer, cur_count) in &counts {
        let prev_count = state.prev_counts.get(layer).copied().unwrap_or(0);
        let delta = cur_count - prev_count;
        if delta > 0 {
            deltas.insert(layer.clone(), delta);
        }
        state.prev_counts.insert(layer.clone(), *cur_count);
    }

    let (best_layer, best_delta) = select_layer(&state.tracked_layer, &deltas);

    if best_delta <= 0 {
        // Timestats delta=0 — probe --latency to distinguish frozen counter from idle.
        if probe_latency(state, store) {
            return;
        }
        mark_idle(state, store);
        return;
    }

    state.zero_streak = 0;
    state.last_frame_ns = 0; // reset latency baseline when timestats is working

    if best_layer != state.tracked_layer && !state.tracked_layer.is_empty() {
        log::info!(
            "fps: layer switch: {} → {} (delta={})",
            state.tracked_layer,
            best_layer,
            best_delta
        );
    }
    state.tracked_layer = best_layer.clone();

    let raw_fps = best_delta as f64 / dt;
    let x100 = (raw_fps * 100.0).round() as i32;

    // ── PerfDog jank detection from per-frame --latency timestamps ──
    // Same per-frame timestamps also yield the real avg/max + per-frame series.
    let (frame_time_avg_x100, frame_time_max_x100, frame_times_x100) = detect_jank_perfdog(state);

    store.update(|d| {
        d.fps.x100 = x100;
        d.fps.jank = state.jank_count;
        d.fps.big_jank = state.big_jank_count;
        d.fps.layer = best_layer;
        // Only overwrite when this window produced fresh per-frame data; a
        // transient empty `--latency` shouldn't blank the frame-time chart.
        if frame_time_max_x100 > 0 {
            d.fps.frame_time_avg_x100 = frame_time_avg_x100;
            d.fps.frame_time_max_x100 = frame_time_max_x100;
            d.fps.frame_times_x100 = frame_times_x100;
        }
    });

    maybe_probe_meta(state, store, now);
}

// ── Layer buffer size + display refresh rate probe ─────────────────
//
// Both values come from `dumpsys SurfaceFlinger` (no args). That dump is
// hundreds of KB on modern devices, so we throttle: probe immediately on
// layer change, otherwise at most every [`META_PROBE_INTERVAL`].

fn maybe_probe_meta(state: &mut State, store: &SnapshotStore, now: Instant) {
    if state.tracked_layer.is_empty() {
        return;
    }
    let layer_changed = state.last_meta_layer != state.tracked_layer;
    let due = state
        .last_meta_probe
        .map(|t| now.duration_since(t) >= META_PROBE_INTERVAL)
        .unwrap_or(true);
    if !(layer_changed || due) {
        return;
    }

    let out = sf_dump(&[]);
    let text = String::from_utf8_lossy(&out);

    let layer_name = state
        .tracked_layer
        .strip_prefix("layerName = ")
        .unwrap_or(&state.tracked_layer);
    let (rw, rh) = parse_layer_buffer(&text, layer_name);
    let hz_x100 = parse_active_refresh_x100(&text);

    state.last_meta_probe = Some(now);
    state.last_meta_layer = state.tracked_layer.clone();

    store.update(|d| {
        if rw > 0 && rh > 0 {
            d.fps.render_w = rw;
            d.fps.render_h = rh;
        }
        if hz_x100 > 0 && !state.live_refresh {
            d.fps.refresh_hz_x100 = hz_x100;
        }
    });
}

/// Real panel refresh rate (LTPO-aware) where the device exposes one — see
/// [`crate::refresh::live_hz_x100`]. Cheap: one sysfs read or one binder call.
fn sample_live_refresh(state: &mut State, store: &SnapshotStore) {
    let live = crate::refresh::live_hz_x100();
    state.live_refresh = live.is_some();
    if let Some(hz) = live {
        store.update(|d| d.fps.refresh_hz_x100 = hz);
    }
}

/// Find the tracked layer's active buffer dimensions in a SurfaceFlinger dump.
///
/// SurfaceFlinger's layer block format varies across Android versions, so we
/// scan a small window (≤ 60 lines) below the layer header for any of the
/// known buffer-dimension lines:
///   - `activeBuffer=[ 1080x 2400:1088, 1]`         (BufferQueueLayer)
///   - `BufferState=[1080x2400 ...]`                 (BufferStateLayer, A11+)
///   - `Buffer: 0xb40... 1080x2400`                  (older releases)
///   - `bufferSize=[1080x2400]`                      (some OEMs)
fn parse_layer_buffer(text: &str, layer: &str) -> (i32, i32) {
    if layer.is_empty() {
        return (-1, -1);
    }
    let mut lines = text.lines().peekable();
    while let Some(line) = lines.next() {
        if !line.contains(layer) {
            continue;
        }
        // Header found — scan the next ~60 lines for any buffer-dim form.
        for _ in 0..60 {
            let l = match lines.next() {
                Some(s) => s,
                None => break,
            };
            // A line that starts a NEW layer block ends our search early.
            let trimmed = l.trim_start();
            if trimmed.starts_with("+ Layer")
                || trimmed.starts_with("+ BufferStateLayer")
                || trimmed.starts_with("+ BufferQueueLayer")
                || trimmed.starts_with("+ EffectLayer")
                || trimmed.starts_with("+ ContainerLayer")
                || trimmed.starts_with("+ BLAST")
            {
                break;
            }
            if let Some((w, h)) = match_buffer_dims(l) {
                if w > 0 && h > 0 {
                    return (w, h);
                }
            }
        }
        // Don't return on the first match's failed window — there can be
        // multiple references to the layer name in the dump (e.g. parents).
    }
    (-1, -1)
}

fn match_buffer_dims(line: &str) -> Option<(i32, i32)> {
    // `activeBuffer=[  1080x  2400 : ...]` — whitespace varies; numbers
    // may be padded. Extract the first two integers after the keyword.
    for kw in ["activeBuffer=[", "BufferState=[", "bufferSize=[", "Buffer:"] {
        if let Some(idx) = line.find(kw) {
            let tail = &line[idx + kw.len()..];
            if let Some(d) = extract_w_x_h(tail) {
                return Some(d);
            }
        }
    }
    None
}

/// Pull the first sane `<int> [ws]* x [ws]* <int>` pair out of `s`.
/// Skips matches where either dimension is < 16 (e.g. the `0x...` hex
/// pointer in legacy `Buffer:` lines, where `0` would otherwise be parsed
/// as a width and `b...` as a non-numeric height).
fn extract_w_x_h(s: &str) -> Option<(i32, i32)> {
    let bytes = s.as_bytes();
    let n = bytes.len();
    let mut cursor = 0;
    while cursor < n {
        // Find next digit run.
        while cursor < n && !bytes[cursor].is_ascii_digit() {
            cursor += 1;
        }
        let w_start = cursor;
        while cursor < n && bytes[cursor].is_ascii_digit() {
            cursor += 1;
        }
        if cursor == w_start {
            break;
        }
        let w: i32 = match s[w_start..cursor].parse() {
            Ok(v) => v,
            Err(_) => continue,
        };
        let after_w = cursor;
        // Tolerate spaces, then require literal `x`.
        let mut j = after_w;
        while j < n && bytes[j] == b' ' {
            j += 1;
        }
        if j >= n || bytes[j] != b'x' {
            // Not a `WxH` token — skip past this digit run and retry.
            continue;
        }
        j += 1;
        while j < n && bytes[j] == b' ' {
            j += 1;
        }
        let h_start = j;
        while j < n && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j == h_start {
            continue;
        }
        let h: i32 = match s[h_start..j].parse() {
            Ok(v) => v,
            Err(_) => continue,
        };
        if w >= 16 && h >= 16 {
            return Some((w, h));
        }
        // Too small — likely a hex artefact; keep scanning.
    }
    None
}

/// Parse the display's active refresh rate, returning Hz × 100.
///
/// Patterns we accept (first match wins):
///   - `   1080 x 2400 @ 120.000 Hz (active)`        (modern)
///   - `   1080x2400 @ 60.0Hz (active)`              (variant)
///   - `refresh-rate: 120.000`                        (older summary line)
///   - `currentRefreshRate=120.0`                     (legacy)
fn parse_active_refresh_x100(text: &str) -> i32 {
    // First pass — explicit `(active)` marker.
    for line in text.lines() {
        if !line.contains("(active)") {
            continue;
        }
        if let Some(at) = line.find('@') {
            if let Some(hz) = parse_hz_after(&line[at + 1..]) {
                return hz;
            }
        }
    }
    // Fallbacks.
    for line in text.lines() {
        let trimmed = line.trim_start();
        if let Some(rest) = trimmed.strip_prefix("refresh-rate:") {
            if let Some(hz) = parse_hz_after(rest) {
                return hz;
            }
        }
        if let Some(rest) = trimmed.strip_prefix("currentRefreshRate=") {
            if let Some(hz) = parse_hz_after(rest) {
                return hz;
            }
        }
    }
    -1
}

/// Read the first floating-point number from `s` and return it × 100, or
/// `None` if no parseable number is present. Tolerates trailing `Hz`,
/// commas, and whitespace.
fn parse_hz_after(s: &str) -> Option<i32> {
    let bytes = s.as_bytes();
    let n = bytes.len();
    let mut i = 0;
    while i < n && !bytes[i].is_ascii_digit() {
        i += 1;
    }
    let start = i;
    while i < n && (bytes[i].is_ascii_digit() || bytes[i] == b'.') {
        i += 1;
    }
    if i == start {
        return None;
    }
    let hz: f64 = s[start..i].parse().ok()?;
    if hz <= 0.0 || hz > 1000.0 {
        return None;
    }
    Some((hz * 100.0).round() as i32)
}

// ── Foreground detection (fallback if snapshot.focus is still empty) ──
//
// Shares the task-block parser (small-window filtered) with `crate::fg` so
// freeform / pinned PiP windows do not flip the tracked FPS target.

fn get_focused() -> Option<focus::FocusInfo> {
    let out = binder::dumpsys("activity", &["activities"], CMD_TIMEOUT);
    let text = String::from_utf8_lossy(&out);
    if let Some(info) = focus::detect_from_activity_dump(&text) {
        return Some(info);
    }

    let out = binder::dumpsys("window", &["displays"], CMD_TIMEOUT);
    let text = String::from_utf8_lossy(&out);
    focus::detect_from_window_dump(&text)
}

// ── Sticky layer selection ──────────────────────────────────────────

fn select_layer(tracked: &str, deltas: &HashMap<String, i64>) -> (String, i64) {
    if deltas.is_empty() {
        return (tracked.to_string(), 0);
    }

    let tracked_delta = deltas.get(tracked).copied().unwrap_or(0);

    if tracked_delta > 0 {
        // Check if another layer has >2x the tracked layer's delta.
        for (layer, &delta) in deltas {
            if layer != tracked && delta > tracked_delta * 2 {
                return (layer.clone(), delta);
            }
        }
        return (tracked.to_string(), tracked_delta);
    }

    // Tracked layer has zero delta (or not tracked yet) — pick best from scratch.
    let mut best_layer = String::new();
    let mut best_delta: i64 = 0;
    let mut best_is_blast = false;

    for (layer, &delta) in deltas {
        let is_blast = is_blast_layer(layer);
        if delta > best_delta || (delta == best_delta && is_blast && !best_is_blast) {
            best_layer = layer.clone();
            best_delta = delta;
            best_is_blast = is_blast;
        }
    }
    (best_layer, best_delta)
}

fn is_blast_layer(name: &str) -> bool {
    name.contains("SurfaceView") && name.contains("BLAST")
}

/// No frames this tick: after two in a row, report FPS 0 / no frame times.
fn mark_idle(state: &mut State, store: &SnapshotStore) {
    state.zero_streak += 1;
    if state.zero_streak >= 2 {
        store.update(|d| {
            d.fps.x100 = 0;
            d.fps.frame_time_avg_x100 = -1;
            d.fps.frame_time_max_x100 = -1;
            d.fps.frame_times_x100 = Vec::new();
        });
    }
}

// ── Latency probe (fallback when timestats delta=0) ────────────────

/// Returns `true` if frames were found (FPS updated or baseline set).
fn probe_latency(state: &mut State, store: &SnapshotStore) -> bool {
    if state.tracked_layer.is_empty() {
        return false;
    }

    let layer_name = state
        .tracked_layer
        .strip_prefix("layerName = ")
        .unwrap_or(&state.tracked_layer);

    let timestamps = parse_latency(layer_name);
    if timestamps.is_empty() {
        return false;
    }

    let latest = timestamps.iter().copied().max().unwrap_or(0);
    let new_count = if state.last_frame_ns > 0 {
        timestamps.iter().filter(|&&ts| ts > state.last_frame_ns).count()
    } else {
        0
    };

    // First probe: establish baseline, hold previous FPS.
    if state.last_frame_ns == 0 {
        state.last_frame_ns = latest;
        return true;
    }

    if new_count == 0 {
        return false;
    }

    let baseline = state.last_frame_ns;
    let dt = (latest - state.last_frame_ns) as f64 / 1e9;
    state.last_frame_ns = latest;

    if dt >= 0.01 {
        let fps = new_count as f64 / dt;
        let x100 = (fps * 100.0).round() as i32;
        let frame_times_x100 = window_frame_times_x100(&timestamps, baseline);
        let (frame_time_avg_x100, frame_time_max_x100) = stats_x100(&frame_times_x100);
        let layer = state.tracked_layer.clone();
        state.zero_streak = 0;

        log::info!(
            "fps: latency: {} new frames in {:.3}s → {:.1} fps",
            new_count,
            dt,
            fps
        );

        store.update(|d| {
            d.fps.x100 = x100;
            d.fps.layer = layer;
            if frame_time_max_x100 > 0 {
                d.fps.frame_time_avg_x100 = frame_time_avg_x100;
                d.fps.frame_time_max_x100 = frame_time_max_x100;
                d.fps.frame_times_x100 = frame_times_x100;
            }
        });
        return true;
    }
    false
}

/// Run `dumpsys SurfaceFlinger --latency <layer>` and return valid
/// `actualPresentTime` values (nanoseconds since boot).
fn parse_latency(layer: &str) -> Vec<i64> {
    let out = sf_dump(&["--latency", layer]);
    let text = String::from_utf8_lossy(&out);
    let text = text.trim();
    if text.is_empty() {
        return Vec::new();
    }

    let mut timestamps = Vec::new();
    for (i, line) in text.lines().enumerate() {
        if i == 0 {
            continue; // skip vsync period line
        }
        let fields: Vec<&str> = line.split_whitespace().collect();
        if fields.len() < 2 {
            continue;
        }
        if let Ok(ts) = fields[1].parse::<i64>() {
            if ts > 0 && (ts as f64) < 1e18 {
                timestamps.push(ts);
            }
        }
    }
    timestamps
}

// ── PerfDog jank detection ─────────────────────────────────────────

/// Present-to-present frame-time stats over `timestamps` strictly newer than
/// `since_ns`, as `(avg_x100, max_x100)` in ms × 100. Sorts defensively (the
/// `--latency` ring is not guaranteed ordered) and bounds each interval to
/// `(0, 500]` ms so a pause/idle gap can't masquerade as a giant frame time.
/// `(-1, -1)` = no valid interval.
///
/// This is the *real* frame time — the metric a frame-time / jank chart must
/// plot — as opposed to `1000/fps`, which is the reciprocal of a windowed
/// *average* and therefore erases exactly the spikes we care about. Both the
/// baseline (avg) and the worst frame (max) are returned: max surfaces jank,
/// avg shows the typical pacing that a lone max spike would otherwise hide.
/// Chronological per-frame present-to-present times for the window (ms × 100),
/// newer than `since_ns`, filtered to `(0, 500]` ms and capped to the most
/// recent [`MAX_WINDOW_FRAMES`] so the on-wire list stays small. This is the
/// raw series a per-frame (PerfDog-style) bar chart draws.
fn window_frame_times_x100(timestamps: &[i64], since_ns: i64) -> Vec<i32> {
    let mut ts: Vec<i64> = timestamps.iter().copied().filter(|&t| t > 0).collect();
    ts.sort_unstable();
    let mut out: Vec<i32> = Vec::new();
    for w in ts.windows(2) {
        if w[1] <= since_ns {
            continue;
        }
        let ft = (w[1] - w[0]) as f64 / 1e6;
        if ft > 0.0 && ft <= 500.0 {
            out.push((ft * 100.0).round() as i32);
        }
    }
    // A 500 ms window holds ~30 frames @60 Hz, ~60 @120 Hz; cap well above that.
    // Mirrored as `FpsSessionMetrics.DAEMON_MAX_WINDOW_FRAMES` (app side), which
    // restarts the jank history on a capped window since its oldest frames are
    // gone. Intervals > 500 ms never reach the list, so session metrics can't
    // count such freezes; the app documents that limit.
    const MAX_WINDOW_FRAMES: usize = 128;
    if out.len() > MAX_WINDOW_FRAMES {
        out.drain(0..out.len() - MAX_WINDOW_FRAMES);
    }
    out
}

/// `(avg_x100, max_x100)` over a per-frame list, or `(-1, -1)` if empty.
fn stats_x100(list: &[i32]) -> (i32, i32) {
    if list.is_empty() {
        return (-1, -1);
    }
    let sum: i64 = list.iter().map(|&x| x as i64).sum();
    let avg = (sum as f64 / list.len() as f64).round() as i32;
    let max = *list.iter().max().unwrap_or(&-1);
    (avg, max)
}

/// Convenience: window frame-time stats straight from raw timestamps.
/// Test-only — production reads `window_frame_times_x100` + `stats_x100`
/// directly so it can forward the raw per-frame list as well.
#[cfg(test)]
fn frame_time_stats_x100(timestamps: &[i64], since_ns: i64) -> (i32, i32) {
    stats_x100(&window_frame_times_x100(timestamps, since_ns))
}

/// Runs the PerfDog jank state machine over the newest `--latency` frames and
/// returns `(avg_x100, max_x100, per_frame_x100)` present-to-present frame time
/// for this window, or `(-1, -1, empty)` when no fresh interval was available.
fn detect_jank_perfdog(state: &mut State) -> (i32, i32, Vec<i32>) {
    if state.tracked_layer.is_empty() {
        return (-1, -1, Vec::new());
    }

    let layer_name = state
        .tracked_layer
        .strip_prefix("layerName = ")
        .unwrap_or(&state.tracked_layer);

    let timestamps = parse_latency(layer_name);
    if timestamps.len() < 2 {
        return (-1, -1, Vec::new());
    }

    // Frames this window are exactly those newer than the jank baseline; grab
    // it before the loop advances `prev_ts` so the max covers the same set.
    let baseline = state.jank.prev_ts;

    for i in 1..timestamps.len() {
        let ts = timestamps[i];
        if ts <= state.jank.prev_ts {
            continue;
        }

        let prev = timestamps[i - 1];
        if prev <= 0 {
            state.jank.prev_ts = ts;
            continue;
        }

        let frame_time_ms = (ts - prev) as f64 / 1e6;
        if frame_time_ms <= 0.0 || frame_time_ms > 500.0 {
            // sanity: ignore gaps > 500 ms (pause/idle)
            state.jank.prev_ts = ts;
            continue;
        }

        // Need two previous frames to compute the rolling average.
        if state.jank.prev_frame_time_ms > 0.0 && state.jank.prev2_frame_time_ms > 0.0 {
            let avg = (state.jank.prev_frame_time_ms + state.jank.prev2_frame_time_ms) / 2.0;
            if frame_time_ms > 3.0 * avg && frame_time_ms > 3.0 * JANK_BASELINE_MS {
                state.big_jank_count += 1;
            } else if frame_time_ms > 2.0 * avg && frame_time_ms > 2.0 * JANK_BASELINE_MS {
                state.jank_count += 1;
            }
        }

        state.jank.prev2_frame_time_ms = state.jank.prev_frame_time_ms;
        state.jank.prev_frame_time_ms = frame_time_ms;
        state.jank.prev_ts = ts;
    }

    let list = window_frame_times_x100(&timestamps, baseline);
    let (avg, max) = stats_x100(&list);
    (avg, max, list)
}

// ── Timestats parsing ──────────────────────────────────────────────

/// Parse `dumpsys SurfaceFlinger --timestats -dump` output, returning
/// `{ "layerName = ..." => totalFrames }` for layers whose name contains `pkg`.
fn parse_timestats(pkg: &str) -> Option<HashMap<String, i64>> {
    let out = sf_dump(&["--timestats", "-dump"]);
    if out.is_empty() {
        return None; // binder dump failed
    }
    parse_timestats_text(&String::from_utf8_lossy(&out), pkg)
}

/// Per-layer `totalFrames` for layers whose name contains `pkg`. `None` when
/// the dump lists no layers at all (timestats disabled or just cleared), as
/// opposed to `Some(empty)` = other layers exist but none match `pkg`.
fn parse_timestats_text(text: &str, pkg: &str) -> Option<HashMap<String, i64>> {
    let mut saw_any_layer = false;
    let mut result: HashMap<String, i64> = HashMap::new();
    let mut seen: HashMap<String, bool> = HashMap::new();
    let mut in_layer = false;
    let mut cur_layer = String::new();

    for line in text.lines() {
        let line = line.trim();

        if line.starts_with("layerName =") {
            saw_any_layer = true;
            if line.contains(pkg) {
                if !seen.contains_key(line) {
                    seen.insert(line.to_string(), true);
                    in_layer = true;
                    cur_layer = line.to_string();
                } else {
                    in_layer = false;
                }
            } else {
                in_layer = false;
            }
            continue;
        }

        if in_layer {
            if let Some(rest) = line.strip_prefix("totalFrames =") {
                let rest = rest.trim();
                if let Ok(count) = rest.parse::<i64>() {
                    result.insert(cur_layer.clone(), count);
                }
                in_layer = false;
            }
        }
    }
    saw_any_layer.then_some(result)
}

// ── Tests ───────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    // Foreground detection tests live in `crate::focus` — `fps.rs` now
    // delegates to that module, so there's nothing FPS-specific to cover here.

    #[test]
    fn test_parse_timestats_text() {
        // Timestats disabled / just cleared: no layers at all → None.
        assert_eq!(parse_timestats_text("", "com.x"), None);
        assert_eq!(parse_timestats_text("SurfaceFlinger TimeStats:\n", "com.x"), None);

        let dump = "layerName = com.other/A#1\n  totalFrames = 5\n\
                    layerName = com.x/Main#2\n  totalFrames = 42\n";
        // Other layers but none match → Some(empty) (idle).
        assert_eq!(parse_timestats_text(dump, "com.none").map(|m| m.len()), Some(0));
        let m = parse_timestats_text(dump, "com.x").unwrap();
        assert_eq!(m.get("layerName = com.x/Main#2"), Some(&42));
        assert_eq!(m.len(), 1);
    }

    #[test]
    fn test_is_blast_layer() {
        assert!(is_blast_layer(
            "SurfaceView[com.example/Activity]#14149(BLAST)"
        ));
        assert!(!is_blast_layer("com.example/Activity#0"));
        assert!(!is_blast_layer("SurfaceView[com.example]#0"));
    }

    #[test]
    fn test_select_layer_blast_priority() {
        let mut deltas = HashMap::new();
        deltas.insert("layerName = regular#1".to_string(), 10);
        deltas.insert(
            "layerName = SurfaceView[com.x/A](BLAST)#2".to_string(),
            10,
        );

        let (best, delta) = select_layer("", &deltas);
        assert_eq!(delta, 10);
        assert!(best.contains("BLAST"), "BLAST layer should win on tie");
    }

    #[test]
    fn test_select_layer_sticky() {
        let tracked = "layerName = A#1";
        let mut deltas = HashMap::new();
        deltas.insert("layerName = A#1".to_string(), 10);
        deltas.insert("layerName = B#2".to_string(), 15); // not 2x, should stick

        let (best, delta) = select_layer(tracked, &deltas);
        assert_eq!(best, "layerName = A#1");
        assert_eq!(delta, 10);
    }

    #[test]
    fn test_select_layer_switch_on_2x() {
        let tracked = "layerName = A#1";
        let mut deltas = HashMap::new();
        deltas.insert("layerName = A#1".to_string(), 5);
        deltas.insert("layerName = B#2".to_string(), 11); // > 2x

        let (best, delta) = select_layer(tracked, &deltas);
        assert_eq!(best, "layerName = B#2");
        assert_eq!(delta, 11);
    }

    #[test]
    fn test_select_layer_empty() {
        let (best, delta) = select_layer("tracked", &HashMap::new());
        assert_eq!(best, "tracked");
        assert_eq!(delta, 0);
    }

    #[test]
    fn test_jank_detection() {
        // Simulate a series of frame times where one frame is janky.
        let mut state = State::new();
        state.tracked_layer = "test_layer".to_string();

        // Manually set up jank state with two previous frame times at ~16.67 ms.
        state.jank.prev_frame_time_ms = 16.67;
        state.jank.prev2_frame_time_ms = 16.67;
        state.jank.prev_ts = 0;

        // Build timestamps: 0, 16.67ms, 33.33ms, 105ms (big gap = ~71.67ms frame time)
        // prev2 avg = 16.67, frame_time = 71.67
        // 71.67 > 2 * 16.67 (33.34) => yes
        // 71.67 > 2 * 16.67 baseline (33.34) => yes => jank
        // 71.67 > 3 * 16.67 (50.01) => yes => big_jank
        let base: i64 = 1_000_000_000; // 1 second in ns
        let timestamps = [
            base,
            base + 16_670_000,    // 16.67 ms
            base + 33_340_000,    // 16.67 ms
            base + 105_010_000,   // 71.67 ms gap
        ];

        // Pre-process: set prev_ts so we process all frames.
        state.jank.prev_ts = base - 1;
        state.jank_count = 0;
        state.big_jank_count = 0;

        // Simulate what detect_jank_perfdog does but with known timestamps.
        for i in 1..timestamps.len() {
            let ts = timestamps[i];
            if ts <= state.jank.prev_ts {
                continue;
            }

            let prev = timestamps[i - 1];
            let frame_time_ms = (ts - prev) as f64 / 1e6;
            if frame_time_ms <= 0.0 || frame_time_ms > 500.0 {
                state.jank.prev_ts = ts;
                continue;
            }

            if state.jank.prev_frame_time_ms > 0.0 && state.jank.prev2_frame_time_ms > 0.0 {
                let avg =
                    (state.jank.prev_frame_time_ms + state.jank.prev2_frame_time_ms) / 2.0;
                if frame_time_ms > 3.0 * avg && frame_time_ms > 3.0 * JANK_BASELINE_MS {
                    state.big_jank_count += 1;
                } else if frame_time_ms > 2.0 * avg && frame_time_ms > 2.0 * JANK_BASELINE_MS
                {
                    state.jank_count += 1;
                }
            }

            state.jank.prev2_frame_time_ms = state.jank.prev_frame_time_ms;
            state.jank.prev_frame_time_ms = frame_time_ms;
            state.jank.prev_ts = ts;
        }

        // The third frame (71.67 ms) should be detected as big_jank.
        assert_eq!(state.big_jank_count, 1, "expected 1 big_jank");
        assert_eq!(state.jank_count, 0, "big_jank should not also count as jank");
    }

    #[test]
    fn test_frame_time_stats_x100() {
        // 60 Hz cadence (16.67 ms) with one dropped frame at ~50 ms.
        let base: i64 = 1_000_000_000;
        let ts = [
            base,
            base + 16_670_000,  // 16.67 ms
            base + 33_340_000,  // 16.67 ms
            base + 83_340_000,  // 50.00 ms stall  ← worst frame
            base + 100_010_000, // 16.67 ms
        ];
        // No baseline: intervals 16.67, 16.67, 50.00, 16.67 → avg 25.00, max 50.00.
        let (avg, max) = frame_time_stats_x100(&ts, 0);
        assert_eq!(max, 5000);
        assert_eq!(avg, 2500);
    }

    #[test]
    fn test_frame_time_stats_x100_respects_baseline() {
        let base: i64 = 1_000_000_000;
        let ts = [
            base,
            base + 50_000_000, // 50 ms — but before the baseline
            base + 66_670_000, // 16.67 ms — the only frame after baseline
        ];
        // Baseline just after the 50 ms frame: only the 16.67 ms interval counts.
        assert_eq!(frame_time_stats_x100(&ts, base + 50_000_000), (1667, 1667));
    }

    #[test]
    fn test_frame_time_stats_x100_ignores_idle_gap() {
        let base: i64 = 1_000_000_000;
        // A > 500 ms gap is a pause/idle, not a frame — must be ignored.
        let ts = [base, base + 700_000_000, base + 716_670_000];
        assert_eq!(frame_time_stats_x100(&ts, 0), (1667, 1667));
    }

    #[test]
    fn test_frame_time_stats_x100_none() {
        assert_eq!(frame_time_stats_x100(&[], 0), (-1, -1));
        assert_eq!(frame_time_stats_x100(&[1_000_000_000], 0), (-1, -1));
    }

    #[test]
    fn test_parse_timestats_synthetic() {
        // We can't call parse_timestats directly without a subprocess, so test
        // the parsing logic with a synthetic string inline.
        let output = "\
layerName = SurfaceView[com.example.app/Main]#1234(BLAST)
totalFrames = 4200
presentToPresent =
    0ms to 1ms = 100
layerName = com.other.pkg/Activity#999
totalFrames = 50
layerName = SurfaceView[com.example.app/Main]#1234(BLAST)
totalFrames = 100
";
        let pkg = "com.example.app";
        let mut result: HashMap<String, i64> = HashMap::new();
        let mut seen: HashMap<String, bool> = HashMap::new();
        let mut in_layer = false;
        let mut cur_layer = String::new();

        for line in output.lines() {
            let line = line.trim();
            if line.starts_with("layerName =") {
                if line.contains(pkg) {
                    if !seen.contains_key(line) {
                        seen.insert(line.to_string(), true);
                        in_layer = true;
                        cur_layer = line.to_string();
                    } else {
                        in_layer = false;
                    }
                } else {
                    in_layer = false;
                }
                continue;
            }
            if in_layer {
                if let Some(rest) = line.strip_prefix("totalFrames =") {
                    let rest = rest.trim();
                    if let Ok(count) = rest.parse::<i64>() {
                        result.insert(cur_layer.clone(), count);
                    }
                    in_layer = false;
                }
            }
        }

        assert_eq!(result.len(), 1);
        assert_eq!(
            result["layerName = SurfaceView[com.example.app/Main]#1234(BLAST)"],
            4200
        );
    }

    #[test]
    fn test_extract_w_x_h_padded() {
        assert_eq!(extract_w_x_h("  1080x  2400 : 1088, 1]"), Some((1080, 2400)));
        assert_eq!(extract_w_x_h("1080x2400"), Some((1080, 2400)));
        assert_eq!(extract_w_x_h("0xb40000abc 2208x982"), Some((2208, 982)));
        assert_eq!(extract_w_x_h("garbage"), None);
        assert_eq!(extract_w_x_h(""), None);
    }

    #[test]
    fn test_parse_layer_buffer_active() {
        let dump = "\
+ BLAST BufferQueue Layer (SurfaceView[com.example/Main]#1234(BLAST)) uid=10123
    flags=0x0
    activeBuffer=[ 2208x  982:2208, 1]
    transform-hint=0
+ EffectLayer (other)
    activeBuffer=[ 100x 200:128, 1]
";
        let (w, h) = parse_layer_buffer(dump, "SurfaceView[com.example/Main]#1234(BLAST)");
        assert_eq!((w, h), (2208, 982));
    }

    #[test]
    fn test_parse_layer_buffer_buffer_state() {
        let dump = "\
+ BufferStateLayer (com.game.app/MainActivity#42)
    BufferState=[1440x3200 ...]
";
        let (w, h) = parse_layer_buffer(dump, "com.game.app/MainActivity#42");
        assert_eq!((w, h), (1440, 3200));
    }

    #[test]
    fn test_parse_layer_buffer_missing() {
        let dump = "+ Layer (other)\n    activeBuffer=[100x200:128, 1]\n";
        assert_eq!(parse_layer_buffer(dump, "not-here"), (-1, -1));
    }

    #[test]
    fn test_parse_active_refresh_modern() {
        let dump = "\
Display 4619827259835644672 (HWC display 0): port=0
   1080 x 2400 @ 120.000 Hz (active)
   1080 x 2400 @ 60.000 Hz
";
        assert_eq!(parse_active_refresh_x100(dump), 12000);
    }

    #[test]
    fn test_parse_active_refresh_legacy() {
        let dump = "currentRefreshRate=90.0\n";
        assert_eq!(parse_active_refresh_x100(dump), 9000);
    }

    #[test]
    fn test_parse_active_refresh_none() {
        assert_eq!(parse_active_refresh_x100("nothing here"), -1);
    }

    #[test]
    fn test_parse_latency_synthetic() {
        let output = "16666666\n\
1000000000\t1000016666\t1000033333\n\
1000033333\t1000050000\t1000066666\n\
0\t0\t0\n";

        let mut timestamps = Vec::new();
        for (i, line) in output.lines().enumerate() {
            if i == 0 {
                continue;
            }
            let fields: Vec<&str> = line.split_whitespace().collect();
            if fields.len() < 2 {
                continue;
            }
            if let Ok(ts) = fields[1].parse::<i64>() {
                if ts > 0 && (ts as f64) < 1e18 {
                    timestamps.push(ts);
                }
            }
        }

        assert_eq!(timestamps.len(), 2);
        assert_eq!(timestamps[0], 1000016666);
        assert_eq!(timestamps[1], 1000050000);
    }
}
