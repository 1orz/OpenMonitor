//! In-process snapshot store.
//!
//! Three producer threads (sysfs sampler / fg detector / FPS collector) each
//! call [`SnapshotStore::update_*`] on their own cadence. The IPC subscribe
//! loop calls [`SnapshotStore::read`] and serializes to JSON.
//!
//! No seqlock, no shared memory — every producer takes the same Mutex. We're
//! writing at most 2 Hz per field, so contention is non-existent. The lock is
//! held only long enough to memcpy into a `SnapshotData`.
//!
//! Wire format is the serde-JSON representation of [`SnapshotData`]. Field
//! names here MUST match the `DaemonClient.kt` deserializer on the App side
//! (see `core-data/src/main/java/.../ipc/DaemonClient.kt`).
//!
//! Missing / unavailable fields use sentinel values rather than `null` to
//! keep the wire format fixed-shape: integer fields default to `-1`, string
//! fields default to `""`. The App side treats sentinels as "no data".

use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};

use serde::Serialize;

pub const CPU_CORES_MAX: usize = 16;

/// Snapshot written to the wire on every subscribe tick.
#[derive(Clone, Debug, Default, Serialize)]
pub struct SnapshotData {
    /// Monotonic clock timestamp, nanoseconds since boot.
    pub ts_ns: u64,
    pub cpu: CpuBlock,
    pub gpu: GpuBlock,
    pub mem: MemBlock,
    pub zram: ZramBlock,
    pub batt: BattBlock,
    pub fps: FpsBlock,
    pub focus: FocusBlock,
    /// Full thermal-zone snapshot. Empty unless the `thermal_zones` topic is
    /// set by the client. CPU/GPU summary temperatures live in their own
    /// blocks and are always sampled.
    pub thermal: ThermalBlock,
    /// Process / thread on-demand samples. Empty unless `proc_top` or
    /// `threads_pid` topics are set. Renamed to avoid the `proc` keyword.
    pub procs: ProcBlock,
}

#[derive(Clone, Debug, Serialize)]
pub struct CpuBlock {
    /// Per-core load percentage (0-100). `-1` = core not present / not sampled yet.
    pub load: [i32; CPU_CORES_MAX],
    /// Per-core current frequency, MHz. `-1` = unavailable.
    pub freq: [i32; CPU_CORES_MAX],
    /// CPU thermal zone °C × 10. `-1` = unavailable.
    pub temp_x10: i32,
    /// Per-core cycles/sec (real effective clock work). `-1` = unavailable.
    /// The app sums these per cluster for the "CPU Cycles" chart.
    pub core_cycles_per_sec: [i64; CPU_CORES_MAX],
    /// How `core_cycles_per_sec` was measured: 0=estimate (busy×freq),
    /// 1=residency (time_in_state integral), 2=PMU (measured). Lets the UI
    /// label the metric honestly.
    pub cycle_source: i32,
}

impl Default for CpuBlock {
    fn default() -> Self {
        Self {
            load: [-1; CPU_CORES_MAX],
            freq: [-1; CPU_CORES_MAX],
            temp_x10: -1,
            core_cycles_per_sec: [-1; CPU_CORES_MAX],
            cycle_source: 0,
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct GpuBlock {
    pub load: i32,
    pub freq: i32,
    /// GPU thermal zone °C × 10. `-1` = unavailable.
    pub temp_x10: i32,
}

impl Default for GpuBlock {
    fn default() -> Self {
        Self { load: -1, freq: -1, temp_x10: -1 }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct MemBlock {
    pub total_mb: i32,
    pub avail_mb: i32,
    pub ddr_mbps: i32,
    /// /proc/meminfo `MemFree` in kB. `-1` when unavailable.
    pub free_kb: i32,
    /// /proc/meminfo `Buffers` in kB. `-1` when unavailable.
    pub buffers_kb: i32,
    /// /proc/meminfo `Cached` in kB (page cache, excluding SwapCached). `-1` when unavailable.
    pub cached_kb: i32,
    /// /proc/meminfo `SwapTotal` in kB.
    pub swap_total_kb: i32,
    /// /proc/meminfo `SwapFree` in kB.
    pub swap_free_kb: i32,
    /// /proc/meminfo `SwapCached` in kB.
    pub swap_cached_kb: i32,
}

impl Default for MemBlock {
    fn default() -> Self {
        Self {
            total_mb: -1,
            avail_mb: -1,
            ddr_mbps: -1,
            free_kb: -1,
            buffers_kb: -1,
            cached_kb: -1,
            swap_total_kb: -1,
            swap_free_kb: -1,
            swap_cached_kb: -1,
        }
    }
}

/// `/sys/block/zram0/mm_stat` in kB. All fields `-1` when the device has no
/// zram or the file is unreadable.
#[derive(Clone, Debug, Serialize)]
pub struct ZramBlock {
    pub orig_kb: i32,
    pub compr_kb: i32,
    pub used_kb: i32,
    pub limit_kb: i32,
    pub max_kb: i32,
}

impl Default for ZramBlock {
    fn default() -> Self {
        Self { orig_kb: -1, compr_kb: -1, used_kb: -1, limit_kb: -1, max_kb: -1 }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct BattBlock {
    pub current_ma: i32,
    pub voltage_mv: i32,
    pub temp_x10: i32,
    pub capacity: i32,
    /// BatteryManager.BATTERY_STATUS_* constants.
    pub status: i32,
    /// Untouched `current_now` sysfs integer — preserves the original unit
    /// (µA or mA, OEM-dependent) and sign. `i64::MIN` means "no reading".
    /// App side feeds this into `BatteryCalibration` for accurate live
    /// milliamp/watt display without assuming µA like `current_ma` does.
    pub current_raw: i64,
}

impl Default for BattBlock {
    fn default() -> Self {
        Self {
            current_ma: 0,
            voltage_mv: 0,
            temp_x10: -1,
            capacity: -1,
            status: 0,
            current_raw: i64::MIN,
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct FpsBlock {
    /// FPS × 100 (fixed point). `-1` = unavailable.
    pub x100: i32,
    pub jank: i32,
    pub big_jank: i32,
    pub layer: String,
    /// Foreground tracked layer's active buffer width (px). The buffer the
    /// app is actually rendering into — for games this is the real render
    /// target, often lower than the device screen. `-1` = unavailable.
    pub render_w: i32,
    /// Foreground tracked layer's active buffer height (px). `-1` = unavailable.
    pub render_h: i32,
    /// Display refresh rate × 100 (e.g. `12000` = 120 Hz). The live panel
    /// rate (`measured_fps` / vendor service, LTPO-aware) where the device
    /// exposes one, otherwise the active mode's nominal rate. `-1` =
    /// unavailable.
    pub refresh_hz_x100: i32,
    /// Mean present-to-present frame time over the last sample window, in
    /// ms × 100. The baseline pacing — shown alongside the max so a lone spike
    /// doesn't hide the typical frame time. `-1` = unavailable.
    pub frame_time_avg_x100: i32,
    /// Worst present-to-present frame time over the last sample window, in
    /// ms × 100 (e.g. `3333` = 33.33 ms). This is the real per-frame interval
    /// between consecutive `actualPresentTime`s from `--latency` — the same
    /// data the PerfDog jank detector consumes — not `1000/fps`. The MAX is
    /// exposed because a single dropped frame is exactly what a frame-time /
    /// jank chart must surface; the windowed-average FPS hides it.
    /// `-1` = unavailable (no per-frame timestamps this window / idle).
    pub frame_time_max_x100: i32,
    /// Chronological per-frame present-to-present times for the window
    /// (ms × 100), for a PerfDog-style per-frame bar chart. Bounded (~128).
    /// Omitted from the wire frame when empty.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub frame_times_x100: Vec<i32>,
}

impl Default for FpsBlock {
    fn default() -> Self {
        Self {
            x100: 0,
            jank: 0,
            big_jank: 0,
            layer: String::new(),
            render_w: -1,
            render_h: -1,
            refresh_hz_x100: -1,
            frame_time_avg_x100: -1,
            frame_time_max_x100: -1,
            frame_times_x100: Vec::new(),
        }
    }
}

/// Full per-zone `/sys/class/thermal/thermal_zone*` temperatures. Populated
/// only when the client subscribes via `set_topics { thermal_zones: true }`;
/// otherwise `zones` is empty and the CPU/GPU summary fields in [`CpuBlock`]
/// and [`GpuBlock`] carry everything the daemon needs.
#[derive(Clone, Debug, Default, Serialize)]
pub struct ThermalBlock {
    pub zones: Vec<ThermalZoneEntry>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct ThermalZoneEntry {
    /// Zone `type` attribute (e.g. `"cpu-0-0-usr"`, `"gpu"`, `"soc_max"`).
    pub name: String,
    /// Classification bucket the daemon inferred using the vendor priority
    /// table. `0=unknown, 1=cpu, 2=gpu, 3=npu, 4=modem, 5=battery, 6=skin,
    /// 7=soc, 8=ddr`. App-side display layers can group by this without
    /// re-running OEM-specific pattern matching.
    pub kind: u8,
    /// Celsius × 10. `-1` when the zone's `temp` file was unreadable on the
    /// last tick.
    pub temp_x10: i32,
}

/// On-demand process / thread samples. Empty blocks reach the wire when no
/// client has enabled the related topics, so the cost of this field on every
/// snapshot is a fixed-length tag + two empty arrays.
#[derive(Clone, Debug, Default, Serialize)]
pub struct ProcBlock {
    pub top: Vec<ProcEntry>,
    /// Echo of the `threads_pid` topic value — lets the client drop stale
    /// thread samples when it switches the active pid mid-stream.
    pub threads_of: i32,
    pub threads: Vec<ThreadEntry>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct ProcEntry {
    pub pid: i32,
    pub ppid: i32,
    pub uid: i32,
    /// `/proc/[pid]/stat` `comm` field. Truncated to 15 chars by the
    /// kernel; for Android apps this is usually the last 15 characters of
    /// the package name as set by `pthread_setname_np`.
    pub name: String,
    /// `/proc/[pid]/cmdline` first argument (null-byte separator becomes
    /// space when present). For Android apps this is the full package
    /// name, optionally followed by `:subprocess`; for native daemons
    /// it is the full executable path. Empty when unreadable.
    pub cmdline: String,
    /// Single-core normalised CPU percentage × 10 (0 – 1000).
    pub cpu_pct_x10: i32,
    pub rss_kb: i32,
    /// `R`/`S`/`D`/`Z`/`T`/`t`/`X` straight from `/proc/[pid]/stat`.
    pub state: String,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct ThreadEntry {
    pub tid: i32,
    pub name: String,
    pub cpu_pct_x10: i32,
    /// `last_cpu` field from `/proc/[pid]/task/[tid]/stat` (column 39 on
    /// 32-bit-aware kernels).
    pub last_cpu: i32,
    /// `Cpus_allowed_list` from `/proc/[pid]/task/[tid]/status` — a short
    /// string like `"0-7"` suitable for direct display.
    pub affinity: String,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct FocusBlock {
    pub pkg: String,
    /// Android multi-user ID encoded in the `uN` token of `dumpsys activity`.
    /// `0` is the owner; non-zero values identify a clone (ColorOS 分身 → 999,
    /// Work Profile → typically 10). Clients disambiguate same-package clones
    /// by pairing this with the process UID (`/proc/PID/status` Uid / 100000).
    pub user_id: u32,
    pub screen_on: bool,
}

/// Thread-safe handle to a single shared `SnapshotData`.
#[derive(Clone)]
pub struct SnapshotStore {
    inner: Arc<Mutex<SnapshotData>>,
}

impl SnapshotStore {
    pub fn new() -> Self {
        Self { inner: Arc::new(Mutex::new(SnapshotData::default())) }
    }

    /// Run `f` with mutable access to the shared snapshot. The lock is held
    /// only for the closure's duration.
    pub fn update<F: FnOnce(&mut SnapshotData)>(&self, f: F) {
        if let Ok(mut g) = self.inner.lock() {
            f(&mut g);
        }
    }

    /// Deep clone of the current snapshot. Used by the IPC subscribe loop.
    pub fn read(&self) -> SnapshotData {
        self.inner.lock().map(|g| g.clone()).unwrap_or_default()
    }
}

impl Default for SnapshotStore {
    fn default() -> Self { Self::new() }
}

// ---- Topic subscription state --------------------------------------------
//
// The app toggles per-topic flags at runtime via the `set_topics` IPC frame
// (see `crate::ipc`). Sampler threads read these flags each tick and skip
// expensive work when nothing is subscribed. A `Condvar` lets a sampler
// thread park indefinitely while every flag is off — `set_topics` notifies
// it to wake immediately instead of waiting out a polling interval.

struct TopicInner {
    thermal_zones: AtomicBool,
    proc_top: AtomicBool,
    /// `> 0` means "sample threads of this pid". `0` disables thread
    /// sampling entirely.
    threads_pid: AtomicI32,
    /// Paired with `cond` for condvar waits. The mutex guards nothing —
    /// samplers still read the atomics directly — it only exists so
    /// `Condvar::wait_timeout` has something to unlock.
    gate: Mutex<()>,
    cond: Condvar,
}

/// Thread-safe handle to per-topic subscription flags. Cheap to clone
/// (single `Arc`).
#[derive(Clone)]
pub struct TopicStore {
    inner: Arc<TopicInner>,
}

impl TopicStore {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(TopicInner {
                thermal_zones: AtomicBool::new(false),
                proc_top: AtomicBool::new(false),
                threads_pid: AtomicI32::new(0),
                gate: Mutex::new(()),
                cond: Condvar::new(),
            }),
        }
    }

    pub fn thermal_zones(&self) -> bool { self.inner.thermal_zones.load(Ordering::Relaxed) }
    pub fn proc_top(&self) -> bool { self.inner.proc_top.load(Ordering::Relaxed) }
    pub fn threads_pid(&self) -> i32 { self.inner.threads_pid.load(Ordering::Relaxed) }

    /// Returns the previous value so callers can log only real transitions.
    pub fn set_thermal_zones(&self, v: bool) -> bool {
        let prev = self.inner.thermal_zones.swap(v, Ordering::Relaxed);
        self.notify();
        prev
    }
    pub fn set_proc_top(&self, v: bool) -> bool {
        let prev = self.inner.proc_top.swap(v, Ordering::Relaxed);
        self.notify();
        prev
    }
    pub fn set_threads_pid(&self, v: i32) -> i32 {
        let prev = self.inner.threads_pid.swap(v, Ordering::Relaxed);
        self.notify();
        prev
    }

    /// Park until any flag changes or the timeout elapses. Returns `true`
    /// if woken by a notify (a `set_*` call), `false` on timeout.
    pub fn wait_for_change(&self, timeout: std::time::Duration) -> bool {
        let g = match self.inner.gate.lock() { Ok(g) => g, Err(p) => p.into_inner() };
        match self.inner.cond.wait_timeout(g, timeout) {
            Ok((_g, r)) => !r.timed_out(),
            Err(_) => false,
        }
    }

    pub fn any_active(&self) -> bool {
        self.thermal_zones() || self.proc_top() || self.threads_pid() > 0
    }

    fn notify(&self) {
        self.inner.cond.notify_all();
    }
}

impl Default for TopicStore {
    fn default() -> Self { Self::new() }
}
