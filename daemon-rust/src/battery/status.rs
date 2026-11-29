//! Battery charge/discharge status enum — the dimension we split CSV files
//! on.
//!
//! We intentionally keep this narrower than the full Android
//! `BatteryManager.BATTERY_STATUS_*` space: the sampler only records when the
//! battery is actively charging or discharging. `Full`, `NotCharging`, and
//! `Unknown` are dropped at the writer layer because their power readings
//! (≈0 W or noise) would pollute the per-app averages.

/// Battery status — narrowed to the dimensions that matter for per-app
/// power attribution.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Status {
    Charging,
    Discharging,
    /// Battery is full / not charging / unknown. Samples are discarded.
    Idle,
}

impl Status {
    /// Map the `BatteryManager.BATTERY_STATUS_*` integer (what the sampler
    /// snapshot stores) to this narrower enum.
    ///
    /// `2` = CHARGING, `3` = DISCHARGING; everything else collapses to `Idle`.
    pub fn from_android_status(code: i32) -> Self {
        match code {
            2 => Status::Charging,
            3 => Status::Discharging,
            _ => Status::Idle,
        }
    }

    /// Subdirectory name under `battery/`. Only meaningful for non-Idle.
    pub fn dir_name(self) -> Option<&'static str> {
        match self {
            Status::Charging => Some("charge"),
            Status::Discharging => Some("discharge"),
            Status::Idle => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn from_android_status_maps_charging_discharging() {
        assert_eq!(Status::from_android_status(2), Status::Charging);
        assert_eq!(Status::from_android_status(3), Status::Discharging);
    }

    #[test]
    fn from_android_status_collapses_other_to_idle() {
        assert_eq!(Status::from_android_status(1), Status::Idle); // Unknown
        assert_eq!(Status::from_android_status(4), Status::Idle); // NotCharging
        assert_eq!(Status::from_android_status(5), Status::Idle); // Full
        assert_eq!(Status::from_android_status(0), Status::Idle);
    }

    #[test]
    fn dir_name_drops_idle() {
        assert_eq!(Status::Charging.dir_name(), Some("charge"));
        assert_eq!(Status::Discharging.dir_name(), Some("discharge"));
        assert_eq!(Status::Idle.dir_name(), None);
    }
}
