package com.cloudorz.openmonitor.core.data.battery

/**
 * Pure helpers for the root-free battery figures derived from public
 * `BatteryManager` properties. Kept free of Android types so they run in JVM
 * unit tests.
 */
object BatteryFrameworkMath {

    /**
     * Below this level the 1 % quantisation of `EXTRA_LEVEL` makes the
     * CHARGE_COUNTER / level estimate swing by > 7 %, so we refuse to guess.
     */
    const val MIN_LEVEL_FOR_ESTIMATE = 15

    /**
     * Approximate the battery's current full-charge capacity (what sysfs
     * calls `charge_full`) from `BATTERY_PROPERTY_CHARGE_COUNTER` (µAh
     * remaining) and the level percentage: `counter × 100 / level`.
     * Returns null for missing / implausible inputs.
     */
    fun estimateFullChargeUah(chargeCounterUah: Long?, levelPercent: Int): Long? {
        if (chargeCounterUah == null || chargeCounterUah <= 0L) return null
        if (levelPercent !in MIN_LEVEL_FOR_ESTIMATE..100) return null
        val full = chargeCounterUah * 100L / levelPercent
        // Phones and tablets sit between ~1 Ah and ~20 Ah. Anything outside
        // means the counter isn't in µAh on this device (some report mAh).
        return full.takeIf { it in 500_000L..30_000_000L }
    }

    /**
     * Charger rating in watts from the framework's (unofficial)
     * `max_charging_current` (µA) × `max_charging_voltage` (µV) battery
     * intent extras. Null when either is missing / non-positive.
     */
    fun chargerWatts(maxCurrentUa: Int, maxVoltageUv: Int): Double? {
        if (maxCurrentUa <= 0 || maxVoltageUv <= 0) return null
        val watts = maxCurrentUa.toDouble() * maxVoltageUv.toDouble() / 1e12
        return watts.takeIf { it in 0.1..300.0 }
    }

    /**
     * `BATTERY_PROPERTY_*` integer properties report `Int.MIN_VALUE` (and
     * often a literal 0) when the HAL doesn't support them.
     */
    fun supportedOrNull(value: Int): Int? =
        value.takeIf { it != Int.MIN_VALUE && it != 0 }

    /** Same as [supportedOrNull] for the Long-valued properties. */
    fun supportedOrNull(value: Long): Long? =
        value.takeIf { it != Long.MIN_VALUE && it != 0L }
}
