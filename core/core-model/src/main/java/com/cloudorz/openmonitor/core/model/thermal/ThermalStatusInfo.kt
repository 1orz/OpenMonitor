package com.cloudorz.openmonitor.core.model.thermal

/**
 * Framework thermal state, readable without root on every supported device
 * (`PowerManager` thermal APIs). Complements — never replaces — per-zone
 * °C readings: the platform only exposes a throttling *level* plus a
 * normalised headroom, not sensor temperatures.
 *
 * @property level throttling severity reported by `getCurrentThermalStatus()`.
 * @property headroom `getThermalHeadroom(0)`; 1.0 == SEVERE throttling.
 *   `null` below API 30, when the HAL doesn't support it, or when the
 *   platform returned NaN (polled too fast / warming up).
 * @property thresholds `getThermalHeadroomThresholds()` (API 35+): headroom
 *   value at which each [ThermalThrottleLevel] kicks in. Empty when absent.
 */
data class ThermalStatusInfo(
    val level: ThermalThrottleLevel = ThermalThrottleLevel.UNKNOWN,
    val headroom: Float? = null,
    val thresholds: Map<ThermalThrottleLevel, Float> = emptyMap(),
) {
    /** Headroom as a 0..100+ percentage of the SEVERE threshold, or null. */
    val headroomPercent: Int?
        get() = headroom?.let { (it * 100f).toInt() }
}

/**
 * Mirrors `android.os.PowerManager.THERMAL_STATUS_*` (0..6). Kept in the
 * model module so UI code can switch on it without importing framework
 * constants.
 */
enum class ThermalThrottleLevel(val code: Int) {
    NONE(0),
    LIGHT(1),
    MODERATE(2),
    SEVERE(3),
    CRITICAL(4),
    EMERGENCY(5),
    SHUTDOWN(6),
    UNKNOWN(-1);

    companion object {
        fun fromCode(code: Int?): ThermalThrottleLevel =
            entries.firstOrNull { it.code == code && it != UNKNOWN } ?: UNKNOWN
    }
}
