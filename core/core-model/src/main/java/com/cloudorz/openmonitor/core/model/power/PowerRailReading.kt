package com.cloudorz.openmonitor.core.model.power

/**
 * Average power of one on-device power monitor (ODPM rail or subsystem
 * consumer) over [windowMs], from `SystemHealthManager.getPowerMonitorReadings`
 * (API 35+, no root). The platform refreshes the hardware at most every 30 s
 * and adds per-app noise, so this is a minutes-scale breakdown, not live watts.
 *
 * @property name monitor name as reported by the HAL (e.g. "GPU", "S2M_VDD_CPUCL2").
 * @property isSubsystem true for POWER_MONITOR_TYPE_CONSUMER (logical
 *   subsystem), false for POWER_MONITOR_TYPE_MEASUREMENT (physical rail).
 */
data class PowerRailReading(
    val name: String,
    val isSubsystem: Boolean,
    val avgMilliwatts: Double,
    val windowMs: Long,
)
