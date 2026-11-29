//! Battery sampler thread — persistent CSV archive.
//!
//! Runs independently of any app-side service, so power data keeps being
//! collected whenever the daemon is alive (via libsu / Shizuku / ADB). This
//! is what lets the battery screen show history for periods when the
//! OpenMonitor app itself was not running.
//!
//! Two sources per sample:
//!
//! * `voltage_now` / `current_now` — read directly from sysfs through
//!   [`sysfs::RawReader`] so we keep the kernel's original sign / unit. The
//!   shared [`crate::collectors::power`] path down-scales to mV / mA for
//!   the UI and drops the OEM variance we need to persist.
//! * `capacity` / `status` / `temp` / foreground `pkg` — pulled from the
//!   latest [`SnapshotStore`] read. These are already interpreted in a way
//!   that works everywhere, and sharing the FDs with `om-sampler` saves
//!   redundant opens.
//!
//! Recording is user-gated: the [`BatteryController`] holds a persistent
//! enable flag. The sampler thread parks on a condvar when disabled and
//! closes the CSV writer so an idle install doesn't leak file handles or
//! battery-life snapshots. The flag is durable across daemon restarts —
//! persisted as a one-byte file at `<data_dir>/battery_record_enabled`.

mod sample;
mod status;
mod sysfs;
mod writer;

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::snapshot::SnapshotStore;

use self::sample::Sample;
use self::status::Status;
use self::sysfs::RawReader;
use self::writer::CsvWriter;

/// Battery CSV cadence. Keep in sync with the app's chart downsample budget —
/// 5 s gives ~17 280 rows/day/segment, well under BatteryRecorder's 200-row
/// flush batch pressure.
const INTERVAL_MS: u64 = 5_000;

/// Relative path under `data_dir` where the on/off flag is persisted. A
/// one-byte `0` / `1` file is enough — we don't need a database for a single
/// boolean and this makes manual inspection trivial.
const FLAG_FILE: &str = "battery_record_enabled";

/// Owned by `crate::core::run_daemon`; cloned into the sampler thread and
/// the IPC handler so both can read / mutate the same flag.
pub struct BatteryController {
    enabled: AtomicBool,
    /// Monotonic generation. Incremented every time `clear_history` runs so
    /// the sampler thread notices it needs to drop its open CSV writer on
    /// the next loop iteration.
    clear_gen: AtomicU64,
    data_dir: PathBuf,
    cond: Condvar,
    gate: Mutex<()>,
}

impl BatteryController {
    /// Loads the persisted flag (defaulting to `false` when the file is
    /// missing or unreadable). Does not start the sampler — `start` does.
    pub fn new(data_dir: PathBuf) -> Arc<Self> {
        let enabled = load_flag(&data_dir);
        Arc::new(Self {
            enabled: AtomicBool::new(enabled),
            clear_gen: AtomicU64::new(0),
            data_dir,
            cond: Condvar::new(),
            gate: Mutex::new(()),
        })
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }

    /// Flip the flag. Persists to disk on a real transition and wakes any
    /// parked sampler so the change takes effect within one tick.
    pub fn set_enabled(&self, value: bool) -> bool {
        let prev = self.enabled.swap(value, Ordering::Relaxed);
        if prev != value {
            if let Err(e) = persist_flag(&self.data_dir, value) {
                log::warn!("battery: persist flag failed: {e}");
            }
            log::info!("battery: recording {prev} → {value}");
            self.cond.notify_all();
        }
        prev
    }

    /// Wipes every persisted CSV segment. Returns the number of files
    /// removed on success. The currently open writer (if any) is dropped
    /// on the sampler's next loop iteration via the `clear_gen` bump —
    /// unlinking an open file on Linux is safe (kernel keeps the inode
    /// alive until the FD closes), so at most one in-flight row is lost
    /// and the next tick opens a fresh segment.
    pub fn clear_history(&self) -> std::io::Result<usize> {
        let mut removed = 0usize;
        let battery_dir = self.data_dir.join("battery");
        for sub in ["charge", "discharge"] {
            let dir = battery_dir.join(sub);
            if !dir.exists() {
                continue;
            }
            for entry in fs::read_dir(&dir)? {
                let entry = entry?;
                let path = entry.path();
                if path.is_file() {
                    if let Err(e) = fs::remove_file(&path) {
                        log::warn!("battery: clear: rm {path:?} failed: {e}");
                        continue;
                    }
                    removed += 1;
                }
            }
        }
        self.clear_gen.fetch_add(1, Ordering::Release);
        self.cond.notify_all();
        log::info!("battery: history cleared ({removed} files removed)");
        Ok(removed)
    }

    fn clear_gen(&self) -> u64 {
        self.clear_gen.load(Ordering::Acquire)
    }
}

fn load_flag(data_dir: &Path) -> bool {
    fs::read_to_string(data_dir.join(FLAG_FILE))
        .ok()
        .map(|s| s.trim() == "1")
        .unwrap_or(false)
}

fn persist_flag(data_dir: &Path, enabled: bool) -> std::io::Result<()> {
    let _ = fs::create_dir_all(data_dir);
    fs::write(data_dir.join(FLAG_FILE), if enabled { "1" } else { "0" })
}

/// Spawn the battery archiver thread. Returns immediately; the thread owns
/// the CSV writer and closes it cleanly on [`exit`] or whenever the flag
/// flips to disabled.
pub fn start(ctrl: Arc<BatteryController>, store: SnapshotStore, exit: Arc<AtomicBool>) {
    thread::Builder::new()
        .name("om-batt".into())
        .spawn(move || run_loop(ctrl, store, exit))
        .expect("spawn battery thread");
}

fn run_loop(ctrl: Arc<BatteryController>, store: SnapshotStore, exit: Arc<AtomicBool>) {
    let battery_dir = ctrl.data_dir.join("battery");
    let mut reader = RawReader::open();
    let mut writer: Option<CsvWriter> = None;
    let mut last_clear_gen: u64 = ctrl.clear_gen();

    log::info!(
        "battery: archiver thread started, cadence={}ms, dir={:?}, enabled={}",
        INTERVAL_MS,
        battery_dir,
        ctrl.is_enabled(),
    );

    while !exit.load(Ordering::Acquire) {
        // Drop the current writer if a clear was requested — its underlying
        // file has been unlinked, so keeping it open would only waste an FD
        // until the next status rotation.
        let gen = ctrl.clear_gen();
        if gen != last_clear_gen {
            if let Some(mut w) = writer.take() {
                w.close();
                log::info!("battery: clear requested — dropped stale writer");
            }
            last_clear_gen = gen;
        }

        if !ctrl.is_enabled() {
            // Close any open segment so the file handles don't linger
            // during long disabled stretches.
            if let Some(mut w) = writer.take() {
                w.close();
                log::info!("battery: recording disabled — closed current segment");
            }
            // Park until the flag flips or a reasonable poll interval
            // elapses. Two seconds keeps us responsive to shutdown
            // without burning CPU on empty wait loops.
            let g = ctrl.gate.lock().unwrap_or_else(|p| p.into_inner());
            let _ = ctrl.cond.wait_timeout(g, Duration::from_secs(2));
            continue;
        }

        // Lazily create the writer on the first enabled tick. Re-created
        // whenever the user disabled recording and turned it back on so
        // the fresh segment doesn't span across an off interval.
        if writer.is_none() {
            writer = match CsvWriter::new(battery_dir.clone()) {
                Ok(w) => Some(w),
                Err(e) => {
                    log::error!("battery: cannot open CSV dir {battery_dir:?}: {e}");
                    thread::sleep(Duration::from_millis(INTERVAL_MS));
                    continue;
                }
            };
        }

        if let Some(sample) = collect(&mut reader, &store) {
            if let Some(w) = writer.as_mut() {
                if let Err(e) = w.write(&sample) {
                    log::warn!("battery: write failed: {e}");
                }
            }
        }

        // Sleep in short ticks so we react to the exit flag and to flag
        // transitions within 100 ms instead of lingering a full interval.
        let deadline = std::time::Instant::now() + Duration::from_millis(INTERVAL_MS);
        while std::time::Instant::now() < deadline {
            if exit.load(Ordering::Acquire) || !ctrl.is_enabled() {
                break;
            }
            thread::sleep(Duration::from_millis(100));
        }
    }

    if let Some(mut w) = writer.take() {
        w.close();
    }
    log::info!("battery: archiver stopped");
}

/// Assemble one sample. Returns `None` when sysfs voltage/current can't be
/// read or the snapshot side hasn't populated status/capacity yet.
fn collect(reader: &mut RawReader, store: &SnapshotStore) -> Option<Sample> {
    let raw = reader.sample()?;
    if raw.voltage_raw <= 0 {
        return None;
    }

    let snap = store.read();
    if snap.batt.capacity < 0 {
        return None;
    }

    let status = Status::from_android_status(snap.batt.status);
    let ts_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);

    Some(Sample {
        ts_ms,
        voltage_uv: normalize_voltage_to_microvolt(raw.voltage_raw),
        current_raw: raw.current_raw,
        capacity: snap.batt.capacity,
        status,
        temp_x10: snap.batt.temp_x10,
        screen_on: snap.focus.screen_on,
        pkg: snap.focus.pkg,
        user_id: snap.focus.user_id,
    })
}

/// Same magnitude rule as [`crate::collectors::power`] — phone batteries
/// live in 3–5 V, which makes mV vs µV unambiguous by threshold. Keep this
/// normalisation: voltage direction is not OEM-variable the way current
/// is, so doing it in the daemon is safe and simplifies downstream math.
fn normalize_voltage_to_microvolt(raw: i64) -> i64 {
    const VOLTAGE_UV_MV_THRESHOLD: i64 = 100_000;
    if raw > 0 && raw < VOLTAGE_UV_MV_THRESHOLD {
        raw.saturating_mul(1_000)
    } else {
        raw
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn voltage_normalization_rescales_mv_but_leaves_uv() {
        assert_eq!(normalize_voltage_to_microvolt(4_172), 4_172_000);
        assert_eq!(normalize_voltage_to_microvolt(4_172_000), 4_172_000);
        // Non-positive readings pass through (0 / -1 sentinels).
        assert_eq!(normalize_voltage_to_microvolt(0), 0);
        assert_eq!(normalize_voltage_to_microvolt(-1), -1);
    }

    #[test]
    fn controller_persists_and_notifies_on_change() {
        let tmp = tempfile::TempDir::new().unwrap();
        let ctrl = BatteryController::new(tmp.path().to_path_buf());
        assert!(!ctrl.is_enabled(), "default disabled on fresh dir");

        ctrl.set_enabled(true);
        assert!(ctrl.is_enabled());
        // Persisted to disk so the next daemon start picks it up.
        let persisted = fs::read_to_string(tmp.path().join(FLAG_FILE)).unwrap();
        assert_eq!(persisted.trim(), "1");

        // Second call with same value is a no-op — no error, state stable.
        ctrl.set_enabled(true);
        assert!(ctrl.is_enabled());

        ctrl.set_enabled(false);
        let persisted = fs::read_to_string(tmp.path().join(FLAG_FILE)).unwrap();
        assert_eq!(persisted.trim(), "0");
    }

    #[test]
    fn load_flag_defaults_false_when_missing() {
        let tmp = tempfile::TempDir::new().unwrap();
        assert!(!load_flag(tmp.path()));
    }

    #[test]
    fn clear_history_removes_csv_files_and_bumps_generation() {
        let tmp = tempfile::TempDir::new().unwrap();
        let battery = tmp.path().join("battery");
        fs::create_dir_all(battery.join("charge")).unwrap();
        fs::create_dir_all(battery.join("discharge")).unwrap();
        fs::write(battery.join("charge/100.csv"), "ts\n").unwrap();
        fs::write(battery.join("discharge/200.csv"), "ts\n").unwrap();
        fs::write(battery.join("discharge/300.csv"), "ts\n").unwrap();

        let ctrl = BatteryController::new(tmp.path().to_path_buf());
        let gen_before = ctrl.clear_gen();
        let removed = ctrl.clear_history().unwrap();
        assert_eq!(removed, 3);
        assert_eq!(
            fs::read_dir(battery.join("charge")).unwrap().count(),
            0,
        );
        assert_eq!(
            fs::read_dir(battery.join("discharge")).unwrap().count(),
            0,
        );
        assert_eq!(ctrl.clear_gen(), gen_before + 1);
    }

    #[test]
    fn clear_history_tolerates_missing_directories() {
        let tmp = tempfile::TempDir::new().unwrap();
        let ctrl = BatteryController::new(tmp.path().to_path_buf());
        // Neither charge/ nor discharge/ exist yet.
        let removed = ctrl.clear_history().unwrap();
        assert_eq!(removed, 0);
    }
}
