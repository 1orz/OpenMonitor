//! Append-only CSV writer with charge/discharge segmentation.
//!
//! File layout:
//!
//! ```text
//! <base>/battery/charge/<start_ts>.csv
//! <base>/battery/discharge/<start_ts>.csv
//! ```
//!
//! New segment on: first sample, status transition (charge ↔ discharge), or
//! current segment older than [`MAX_SEGMENT_MS`]. Idle samples are dropped
//! at the caller — we don't even see them here.
//!
//! CSV header:
//!
//! ```text
//! timestamp,power,packageName,userId,capacity,isDisplayOn,temp,voltage,current
//! ```
//!
//! `voltage` is µV (direction-unambiguous, magnitude normalised by the
//! reader). `current` is the **raw** `/sys/.../current_now` integer — unit
//! (µA vs mA) and sign vary per OEM. `power` is `voltage × current`,
//! preserving the same raw semantics. The app-side display layer multiplies
//! raw power by a user-configurable `calibrationValue` to reach real watts;
//! see BatteryRecorder's `StartupGuidePowerCalibrationDetector` for the
//! magnitude-bucket auto-detect heuristic we'll port in Phase 2.
//!
//! `userId` is the Android multi-user ID (`0` for owner, `999` for ColorOS
//! MultiApp / 分身, etc.) — needed to disambiguate same-package clones,
//! which is why we extend BatteryRecorder's original 8-column schema with
//! this field.

use std::fs::{self, File, OpenOptions};
use std::io::{self, BufWriter, Write};
use std::path::{Path, PathBuf};

use super::sample::Sample;
use super::status::Status;

/// Rotate segments after 24 hours so individual files stay tractable.
const MAX_SEGMENT_MS: u64 = 24 * 60 * 60 * 1000;

/// CSV header — BatteryRecorder-compatible; downstream tools rely on this
/// column order.
const CSV_HEADER: &str =
    "timestamp,power,packageName,userId,capacity,isDisplayOn,temp,voltage,current\n";

/// A single open segment file plus enough metadata to decide when to rotate.
struct OpenSegment {
    writer: BufWriter<File>,
    status: Status,
    started_ms: u64,
}

pub struct CsvWriter {
    /// Root under which `charge/` and `discharge/` live.
    root: PathBuf,
    current: Option<OpenSegment>,
}

impl CsvWriter {
    /// Create the `battery/{charge,discharge}/` skeleton under `root` and
    /// return a writer with no open segment yet. The first successful
    /// [`CsvWriter::write`] opens the initial file.
    pub fn new(root: PathBuf) -> io::Result<Self> {
        ensure_dir(&root)?;
        ensure_dir(&root.join("charge"))?;
        ensure_dir(&root.join("discharge"))?;
        Ok(Self {
            root,
            current: None,
        })
    }

    /// Append one sample. Rotates the underlying file when the battery
    /// status flips or the open segment has exceeded [`MAX_SEGMENT_MS`].
    ///
    /// Idle samples (full / not-charging / unknown) are expected to be
    /// filtered by the caller — they would produce a misleading `power=0`
    /// line in either bucket otherwise.
    pub fn write(&mut self, sample: &Sample) -> io::Result<()> {
        let Some(dir_name) = sample.status.dir_name() else {
            return Ok(());
        };

        if self.should_rotate(sample) {
            self.rotate(dir_name, sample)?;
        }

        let Some(segment) = self.current.as_mut() else {
            return Ok(());
        };

        writeln!(
            segment.writer,
            "{ts},{power},{pkg},{user},{cap},{disp},{temp},{volt},{curr}",
            ts = sample.ts_ms,
            power = sample.power_raw(),
            pkg = sanitize_pkg(&sample.pkg),
            user = sample.user_id,
            cap = sample.capacity,
            disp = u8::from(sample.screen_on),
            temp = sample.temp_x10,
            volt = sample.voltage_uv,
            curr = sample.current_raw,
        )?;
        // Flush each row: samples arrive every few seconds, so the cost of
        // a syscall per write is dwarfed by the battery-loss reduction when
        // the host reboots / the daemon is OOM-killed mid-run.
        segment.writer.flush()?;
        Ok(())
    }

    /// Close the active segment if any. Idempotent.
    pub fn close(&mut self) {
        if let Some(mut segment) = self.current.take() {
            let _ = segment.writer.flush();
        }
    }

    fn should_rotate(&self, sample: &Sample) -> bool {
        match &self.current {
            None => true,
            Some(segment) => {
                segment.status != sample.status
                    || sample.ts_ms.saturating_sub(segment.started_ms) > MAX_SEGMENT_MS
            }
        }
    }

    fn rotate(&mut self, dir_name: &str, sample: &Sample) -> io::Result<()> {
        if let Some(mut segment) = self.current.take() {
            let _ = segment.writer.flush();
        }

        let dir = self.root.join(dir_name);
        ensure_dir(&dir)?;
        let path = dir.join(format!("{}.csv", sample.ts_ms));

        let file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)?;
        let is_new = fs::metadata(&path).map(|m| m.len() == 0).unwrap_or(false);

        let mut writer = BufWriter::new(file);
        if is_new {
            writer.write_all(CSV_HEADER.as_bytes())?;
        }

        self.current = Some(OpenSegment {
            writer,
            status: sample.status,
            started_ms: sample.ts_ms,
        });
        log::info!(
            "battery: opened segment {} (status={:?})",
            path.display(),
            sample.status,
        );
        Ok(())
    }
}

impl Drop for CsvWriter {
    fn drop(&mut self) {
        self.close();
    }
}

fn ensure_dir(path: &Path) -> io::Result<()> {
    if path.exists() {
        return Ok(());
    }
    fs::create_dir_all(path)
}

/// Guard the pkg field against embedded commas / newlines that would break
/// the schema. In practice Android package names can't contain either, but
/// being explicit here future-proofs against someone poking bogus values
/// into the snapshot.
fn sanitize_pkg(pkg: &str) -> String {
    pkg.chars()
        .filter(|c| *c != ',' && *c != '\n' && *c != '\r')
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::read_to_string;
    use tempfile::TempDir;

    fn sample(ts_ms: u64, status: Status, pkg: &str) -> Sample {
        Sample {
            ts_ms,
            voltage_uv: 4_172_000,
            current_raw: match status {
                Status::Charging => 1_000_000,
                Status::Discharging => -800_000,
                Status::Idle => 0,
            },
            capacity: 87,
            status,
            temp_x10: 298,
            screen_on: true,
            pkg: pkg.to_string(),
            user_id: 0,
        }
    }

    #[test]
    fn writes_first_sample_with_header() {
        let tmp = TempDir::new().unwrap();
        let mut w = CsvWriter::new(tmp.path().to_path_buf()).unwrap();
        w.write(&sample(1_000, Status::Discharging, "com.foo")).unwrap();
        drop(w);

        let files: Vec<_> = fs::read_dir(tmp.path().join("discharge"))
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        assert_eq!(files, vec!["1000.csv".to_string()]);
        let body = read_to_string(tmp.path().join("discharge/1000.csv")).unwrap();
        assert!(body.starts_with(CSV_HEADER), "header missing: {body}");
        assert!(body.contains(",com.foo,"));
        assert!(body.contains(",-3337600000000,"), "power computed: {body}");
    }

    #[test]
    fn rotates_on_status_flip() {
        let tmp = TempDir::new().unwrap();
        let mut w = CsvWriter::new(tmp.path().to_path_buf()).unwrap();
        w.write(&sample(1_000, Status::Discharging, "com.a")).unwrap();
        w.write(&sample(2_000, Status::Discharging, "com.a")).unwrap();
        w.write(&sample(3_000, Status::Charging, "com.a")).unwrap();
        drop(w);

        assert!(tmp.path().join("discharge/1000.csv").exists());
        assert!(tmp.path().join("charge/3000.csv").exists());
        let discharge = read_to_string(tmp.path().join("discharge/1000.csv")).unwrap();
        // Two data rows + header
        assert_eq!(discharge.lines().count(), 3);
    }

    #[test]
    fn idle_samples_are_dropped() {
        let tmp = TempDir::new().unwrap();
        let mut w = CsvWriter::new(tmp.path().to_path_buf()).unwrap();
        w.write(&sample(1_000, Status::Idle, "com.foo")).unwrap();
        drop(w);

        // Directories exist but remain empty.
        let discharge: Vec<_> = fs::read_dir(tmp.path().join("discharge")).unwrap().collect();
        let charge: Vec<_> = fs::read_dir(tmp.path().join("charge")).unwrap().collect();
        assert!(discharge.is_empty());
        assert!(charge.is_empty());
    }

    #[test]
    fn rotates_after_max_segment_duration() {
        let tmp = TempDir::new().unwrap();
        let mut w = CsvWriter::new(tmp.path().to_path_buf()).unwrap();
        w.write(&sample(1_000, Status::Discharging, "com.a")).unwrap();
        // One ms past 24h → rotate.
        w.write(&sample(
            1_000 + MAX_SEGMENT_MS + 1,
            Status::Discharging,
            "com.a",
        ))
        .unwrap();
        drop(w);

        let files: Vec<_> = fs::read_dir(tmp.path().join("discharge"))
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        assert_eq!(files.len(), 2, "expected two segments, got {files:?}");
    }

    #[test]
    fn sanitize_pkg_strips_delimiters() {
        assert_eq!(sanitize_pkg("com.foo"), "com.foo");
        assert_eq!(sanitize_pkg("weird,pkg\nname"), "weirdpkgname");
    }
}
