//! One battery sample — the payload the CSV writer serializes.
//!
//! BatteryRecorder lineage: voltage / current are stored as **raw sysfs
//! values**, and `power_raw = voltage × current` is similarly raw (pW-scale
//! on Linux-spec kernels, something else on OEMs that return mA or flipped
//! signs). We don't interpret here — the app-side display layer multiplies
//! by a user-configurable `calibrationValue` to reach real watts. Trying to
//! re-sign / re-unit on the daemon is a losing game across the OEM fan-out.

use super::status::Status;

#[derive(Clone, Debug)]
pub struct Sample {
    /// Wall-clock timestamp in milliseconds since Unix epoch.
    pub ts_ms: u64,
    /// Raw `voltage_now` sysfs reading, normalised to µV by the reader
    /// (voltage direction is unambiguous; magnitude heuristic is robust).
    pub voltage_uv: i64,
    /// Raw `current_now` sysfs reading. Unit (µA vs mA) and sign vary by
    /// OEM — the CSV preserves the kernel original so the display layer
    /// can apply a calibration multiplier.
    pub current_raw: i64,
    /// Battery level, 0–100.
    pub capacity: i32,
    /// Charge/discharge status.
    pub status: Status,
    /// Battery temperature in 0.1 °C units (sysfs `temp` native value).
    pub temp_x10: i32,
    /// Screen-interactive state at the time of sampling.
    pub screen_on: bool,
    /// Main-foreground app package name; empty when unknown.
    pub pkg: String,
    /// Android multi-user ID of the foreground app; `0` for owner / unknown.
    pub user_id: u32,
}

impl Sample {
    /// `voltage_uV * current_raw` — "raw power", same convention as
    /// BatteryRecorder's CSV. Interpretation is the app's job via
    /// `calibrationValue`; here we just faithfully multiply. Saturating to
    /// keep pathological inputs from panicking.
    pub fn power_raw(&self) -> i64 {
        self.voltage_uv.saturating_mul(self.current_raw)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_with(voltage_uv: i64, current_raw: i64) -> Sample {
        Sample {
            ts_ms: 0,
            voltage_uv,
            current_raw,
            capacity: 0,
            status: Status::Discharging,
            temp_x10: 0,
            screen_on: true,
            pkg: String::new(),
            user_id: 0,
        }
    }

    #[test]
    fn power_raw_kernel_standard_microamp_negative_discharge() {
        // Linux-spec kernel: current_now reports µA, negative on discharge.
        // voltage × current in pW.
        let s = sample_with(4_172_000, -835_000);
        assert_eq!(s.power_raw(), -3_483_620_000_000);
    }

    #[test]
    fn power_raw_preserves_oem_ma_reading_as_is() {
        // OPPO-style kernel: current_now in mA, sign may be flipped.
        // We don't normalise — the app will with calibrationValue = -1000
        // or similar, and 4 172 000 × (-784) × -1000 / 1e12 = 3.27 W.
        let s = sample_with(4_172_000, -784);
        assert_eq!(s.power_raw(), -3_270_848_000);
    }

    #[test]
    fn power_raw_saturates_instead_of_overflowing() {
        let s = sample_with(i64::MAX, 2);
        assert_eq!(s.power_raw(), i64::MAX);
    }
}
