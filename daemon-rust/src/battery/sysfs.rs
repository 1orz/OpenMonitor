//! Raw sysfs reader dedicated to the CSV archiver.
//!
//! Kept separate from the shared [`crate::collectors::power`] reader on
//! purpose: that one down-scales to mA/mV for the realtime snapshot (and
//! truncates to 0 on OEM kernels that report in mA), which loses the
//! information we need to persist honest samples.
//!
//! Phase 1 strategy, copied from BatteryRecorder's `SysfsSampler` /
//! `power_reader.cpp`: don't touch sign, don't touch unit — just report the
//! raw integer the kernel hands us. The app-side display layer later
//! multiplies by a user-configurable `calibrationValue` to land on real
//! watts. That's the only robust approach across the OEM fan-out we see
//! on ColorOS / MTK / stock Android.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

/// Same fallback list as [`crate::collectors::power::POWER_SUPPLY_BASES`] —
/// kept duplicated locally so this module stays self-contained. Order:
/// AOSP convention → HiSilicon `Battery` → HiSilicon `hisi_bk_battery`.
const BASES: &[&str] = &[
    "/sys/class/power_supply/battery",
    "/sys/class/power_supply/Battery",
    "/sys/class/power_supply/hisi_bk_battery",
];

/// Longest sysfs integer we'll ever see in these files is ~10 digits; 32 is
/// a comfortable upper bound that keeps the reads allocation-free.
const READ_BUF: usize = 32;

pub struct RawReader {
    voltage: Option<File>,
    current: Option<File>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RawBatterySample {
    /// `voltage_now` raw integer. Unit is always µV (or mV on a few OEM
    /// kernels — upstream `power.rs` has the magnitude heuristic).
    pub voltage_raw: i64,
    /// `current_now` raw integer. Unit and sign are OEM-specific; the
    /// display layer applies the calibration multiplier to interpret.
    pub current_raw: i64,
}

impl RawReader {
    pub fn open() -> Self {
        // Pick the first base whose voltage_now opens. We anchor on
        // voltage_now (rather than capacity, like the snapshot reader) because
        // the archiver only cares about voltage + current — capacity is the
        // app's BatteryManager job. If every base fails (Huawei SELinux),
        // both fields stay `None` and `sample()` returns `None`.
        let base = BASES.iter().copied().find_map(|b| {
            let p = format!("{b}/voltage_now");
            File::open(Path::new(&p)).ok().map(|f| (b, f))
        });
        let Some((base, voltage)) = base else {
            log::warn!("battery: no readable voltage_now under /sys/class/power_supply");
            return Self { voltage: None, current: None };
        };
        log::info!("battery: archiver using base {base}");
        Self {
            voltage: Some(voltage),
            current: open_readable(&format!("{base}/current_now")),
        }
    }

    /// Read one sample. `None` when neither FD is available (daemon running
    /// without root/shell access to `/sys/class/power_supply/battery`).
    pub fn sample(&mut self) -> Option<RawBatterySample> {
        let voltage_raw = self.voltage.as_mut().map(read_i64_rewind)?.ok()?;
        let current_raw = self.current.as_mut().map(read_i64_rewind)?.ok()?;
        Some(RawBatterySample {
            voltage_raw,
            current_raw,
        })
    }
}

fn open_readable(path: &str) -> Option<File> {
    match File::open(Path::new(path)) {
        Ok(f) => Some(f),
        Err(e) => {
            log::warn!("battery: cannot open {path}: {e}");
            None
        }
    }
}

/// `rewind + read + parse`. Each sysfs read returns a short decimal string
/// followed by `\n`; rewinding and re-reading on the same FD is how
/// `power_reader.cpp` and BatteryRecorder's JNI do it to avoid re-opening
/// 17 280 times a day.
fn read_i64_rewind(f: &mut File) -> io::Result<i64> {
    f.seek(SeekFrom::Start(0))?;
    let mut buf = [0u8; READ_BUF];
    let n = f.read(&mut buf)?;
    let s = std::str::from_utf8(&buf[..n])
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?
        .trim();
    s.parse::<i64>()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))
}
