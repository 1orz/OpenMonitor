package com.cloudorz.openmonitor.core.model.battery

enum class BatteryChargingStatus(val displayName: String) {
    CHARGING("Charging"),
    DISCHARGING("Discharging"),
    FULL("Full"),
    NOT_CHARGING("Not Charging"),
    UNKNOWN("Unknown"),
}

data class BatteryStatus(
    val capacity: Int = 0,
    val temperatureCelsius: Double = 0.0,
    val status: BatteryChargingStatus = BatteryChargingStatus.UNKNOWN,
    val currentMa: Int = 0,
    val voltageV: Double = 0.0,
    val healthPercent: Int = 100,
    val technology: String = "",
    val chargerType: String = "",
    val packageName: String = "",
    val screenOn: Boolean = false,
    val mode: String = "",
    val statusText: String = "",
    val chargerPower: Double = 0.0,
    val timestamp: Long = 0,
    val capacityMah: Double = 0.0,
    val health: String = "",
    // Extended sysfs info (null when unavailable, e.g. BASIC mode)
    val cycleCount: Int? = null,
    val chargeFullMah: Double? = null,       // actual full capacity (degrades over time)
    val chargeFullDesignMah: Double? = null,  // design full capacity
    val chargeCounterMah: Double? = null,     // current remaining charge in mAh
    // Framework-API extras (work without root; null when the platform
    // doesn't report them).
    /** `BatteryManager.EXTRA_CHARGING_STATUS` (API 34+): CHARGING_POLICY_* code. */
    val chargingPolicy: Int? = null,
    /** `BatteryManager.computeChargeTimeRemaining()` while charging, ms. */
    val chargeTimeRemainingMs: Long? = null,
    /** `PowerManager.getBatteryDischargePrediction()` (API 31+), ms. */
    val dischargePredictionMs: Long? = null,
    /**
     * True when [chargeFullMah] is estimated from CHARGE_COUNTER / level
     * instead of being read from sysfs `charge_full`.
     */
    val isEstimatedCapacity: Boolean = false,
    /** `BATTERY_PROPERTY_CURRENT_AVERAGE` in mA, null when unsupported. */
    val currentAverageMa: Int? = null,
    /**
     * Charger rating from the framework's `max_charging_current` ×
     * `max_charging_voltage` battery-intent extras, in W. Rough (adapter
     * advertisement, not live draw) and null when not plugged / not reported.
     */
    val maxChargerPowerW: Double? = null,
) {
    /** Real battery health % based on charge_full / charge_full_design. */
    val realHealthPercent: Int?
        get() {
            if (chargeFullMah != null && chargeFullDesignMah != null && chargeFullDesignMah > 0) {
                return (chargeFullMah / chargeFullDesignMah * 100).toInt().coerceIn(0, 100)
            }
            return null
        }

    val powerW: Double
        get() = (currentMa / 1000.0) * voltageV

    val displayPowerW: Double
        get() = powerW * BatteryDisplayConfig.cellMultiplier

    val isCharging: Boolean
        get() = status == BatteryChargingStatus.CHARGING

    val isFull: Boolean
        get() = status == BatteryChargingStatus.FULL
}
