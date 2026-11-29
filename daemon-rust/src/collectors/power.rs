//! Battery / power sysfs. Ports the Go daemon's battery.go readers.
//!
//! Common paths on Android (all relative to `/sys/class/power_supply/<base>`):
//!   <base>/current_now   (int, µA — unit and sign vary by OEM)
//!   <base>/voltage_now   (int, µV — direction always positive)
//!   <base>/temp          (int, 0.1°C)
//!   <base>/capacity      (int, 0-100)
//!   <base>/status        (string: Charging / Discharging / Full / Not charging)
//!
//! `<base>` is `battery` on most kernels, but Huawei (HiSilicon Kirin) uses
//! `Battery` (capital B) and exposes a secondary `hisi_bk_battery`. We probe
//! all three at startup and use the first base whose `capacity` file opens.
//! On EMUI even the right base may be SELinux-blocked for shell uid; in that
//! case all readers return -1 and the app side falls back to BatteryManager.
//!
//! `current_now` is the main quirky field: unit (µA vs mA) and sign convention
//! (discharge negative per Linux vs positive on OPPO / some MTK) are both
//! OEM-specific and not heuristically inferrable in a robust way. We do NOT
//! touch its sign or magnitude here — the raw sysfs value is passed straight
//! into `snapshot.batt` (legacy divide-by-1000 kept for back-compat with the
//! Android-side UI that assumes mA), and the `battery` archiver reads its own
//! un-scaled copy for CSV. The app layer applies a user-configurable
//! `calibrationValue` (BatteryRecorder-style) to turn raw readings into real
//! watts at display time.
//!
//! Voltage is different — the sign is always positive and the magnitude
//! boundary between mV and µV is unambiguous (phone batteries live in
//! 3–5 V ↔ 3 000–5 000 mV ↔ 3 000 000–5 000 000 µV, no overlap), so
//! [`normalize_voltage_to_microvolt`] safely rescales mV-reporting OEMs.

use super::cached_file::CachedSysFile;

/// Below this µV value the reading is almost certainly mV (100 mV as µV is
/// 100 000). Matches BatteryRecorder's `normalizeVoltageToMicroVolt`.
const VOLTAGE_UV_MV_THRESHOLD: i64 = 100_000;

pub struct PowerSample {
    pub current_ma: i32,
    pub voltage_mv: i32,
    pub temp_c_x10: i32,
    pub capacity: i32,
    pub status: i32, // BatteryManager.BATTERY_STATUS_*
    /// Untouched `current_now` reading — preserves both unit (µA vs mA)
    /// and sign exactly as the kernel reports. `i64::MIN` is the "no
    /// data" sentinel, since negative values are legitimate (discharge
    /// on Linux-signed kernels). App side runs `BatteryCalibration`
    /// against this to recover real milliamps without the legacy
    /// divide-by-1000 that assumed µA.
    pub current_raw: i64,
}

impl Default for PowerSample {
    fn default() -> Self {
        Self {
            current_ma: 0,
            voltage_mv: 0,
            temp_c_x10: -1,
            capacity: -1,
            status: 0,
            current_raw: i64::MIN,
        }
    }
}

pub struct PowerReader {
    current: Option<CachedSysFile>,
    voltage: Option<CachedSysFile>,
    temp: Option<CachedSysFile>,
    capacity: Option<CachedSysFile>,
    status: Option<CachedSysFile>,
}

/// Base directories tried in order. Linux/AOSP convention is the lowercase
/// `battery`; HiSilicon uses `Battery` and `hisi_bk_battery`. The first base
/// whose `capacity` opens wins — we anchor on `capacity` because it's the
/// most consistently exposed field across vendors and SELinux policies.
const POWER_SUPPLY_BASES: &[&str] = &[
    "/sys/class/power_supply/battery",
    "/sys/class/power_supply/Battery",
    "/sys/class/power_supply/hisi_bk_battery",
];

impl PowerReader {
    pub fn open() -> Self {
        unlock_oplus_gauge_update(super::SAMPLE_INTERVAL_MS);
        let base = POWER_SUPPLY_BASES.iter().copied().find(|b| {
            std::fs::File::open(format!("{b}/capacity")).is_ok()
        });
        let Some(base) = base else {
            log::warn!("power: no readable battery base under /sys/class/power_supply");
            return Self {
                current: None,
                voltage: None,
                temp: None,
                capacity: None,
                status: None,
            };
        };
        log::info!("power: using base {base}");
        Self {
            current: CachedSysFile::try_open(&format!("{base}/current_now")),
            voltage: CachedSysFile::try_open(&format!("{base}/voltage_now")),
            temp: CachedSysFile::try_open(&format!("{base}/temp")),
            capacity: CachedSysFile::try_open(&format!("{base}/capacity")),
            status: CachedSysFile::try_open(&format!("{base}/status")),
        }
    }

    pub fn sample(&mut self) -> PowerSample {
        let current_raw = self.current.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1);
        let voltage_raw = self.voltage.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1);
        let temp_dec = self.temp.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1);
        let cap = self.capacity.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1);
        let status_s = self
            .status
            .as_mut()
            .and_then(|f| f.read_str().ok().map(|s| s.trim().to_string()));
        let status = parse_status(status_s.as_deref());

        // Raw pass-through — see module docstring for why we don't touch
        // sign/unit here. Legacy divide-by-1000 preserved for back-compat
        // with UI paths that pre-date CSV archival. On devices whose kernel
        // reports mA this will truncate to 0, which is fine: the UI already
        // has a `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW` fallback for
        // that case, and the CSV archiver reads its own uncorrected copy.
        PowerSample {
            current_ma: if current_raw < 0 { 0 } else { (current_raw / 1000) as i32 },
            voltage_mv: if voltage_raw < 0 {
                0
            } else {
                (normalize_voltage_to_microvolt(voltage_raw) / 1000) as i32
            },
            temp_c_x10: if temp_dec < 0 { -1 } else { temp_dec as i32 },
            capacity: cap as i32,
            status,
            // Preserve the raw value verbatim. If the FD was missing we get
            // -1 from `read_i64_or_minus1`, which is indistinguishable from a
            // legitimate -1 mA reading, but rare enough for the app-side
            // fallback to tolerate. For a true "file not open" state we leave
            // the sentinel from `Default`.
            current_raw: if self.current.is_some() { current_raw } else { i64::MIN },
        }
    }
}

/// OPlus/OPPO kernels rate-limit fuel-gauge updates through
/// `/proc/oplus-votable/GAUGE_UPDATE/*`. Without lowering this, sysfs
/// `current_now` / `voltage_now` return cached values at sub-second polling,
/// producing stair-stepped curves. Writes the user-facing sample interval to
/// `force_val` and enables `force_active`. Silently no-op on non-OPlus
/// devices, and logs a warning if the write fails (not root, SELinux, etc.).
fn unlock_oplus_gauge_update(sample_interval_ms: u32) {
    const FORCE_ACTIVE: &str = "/proc/oplus-votable/GAUGE_UPDATE/force_active";
    const FORCE_VAL: &str = "/proc/oplus-votable/GAUGE_UPDATE/force_val";
    if !std::path::Path::new(FORCE_ACTIVE).exists() {
        return;
    }
    log::info!("power: OPlus GAUGE_UPDATE detected, unlocking to {sample_interval_ms}ms");
    if let Err(e) = std::fs::write(FORCE_VAL, format!("{sample_interval_ms}\n")) {
        log::warn!("power: failed to write GAUGE_UPDATE force_val: {e}");
        return;
    }
    if let Err(e) = std::fs::write(FORCE_ACTIVE, "1\n") {
        log::warn!("power: failed to write GAUGE_UPDATE force_active: {e}");
    }
}

/// Translate the sysfs string to android.os.BatteryManager.BATTERY_STATUS_*.
fn parse_status(s: Option<&str>) -> i32 {
    match s.unwrap_or("") {
        "Charging" => 2,       // BATTERY_STATUS_CHARGING
        "Discharging" => 3,    // BATTERY_STATUS_DISCHARGING
        "Not charging" => 4,   // BATTERY_STATUS_NOT_CHARGING
        "Full" => 5,           // BATTERY_STATUS_FULL
        _ => 1,                // BATTERY_STATUS_UNKNOWN
    }
}

/// Rescale to µV if the reading is in mV. OEM kernels occasionally report
/// `voltage_now` as mV; magnitude is unambiguous here because phone battery
/// voltage is 3–5 V and any mV reading fits comfortably under 100 000 while
/// real µV readings start at 3 000 000.
fn normalize_voltage_to_microvolt(raw: i64) -> i64 {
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
    fn normalize_voltage_rescales_millivolt_readings() {
        // 4172 mV → 4 172 000 µV.
        assert_eq!(normalize_voltage_to_microvolt(4_172), 4_172_000);
        // Real µV reading passes through.
        assert_eq!(normalize_voltage_to_microvolt(4_172_000), 4_172_000);
    }
}
