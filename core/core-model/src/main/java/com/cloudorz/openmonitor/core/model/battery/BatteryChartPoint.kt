package com.cloudorz.openmonitor.core.model.battery

data class BatteryChartPoint(
    val timestamp: Long,
    val capacity: Int,
    val currentMa: Int,
    val powerW: Double,
    val temperatureCelsius: Double,
    val isCharging: Boolean,
    val packageName: String,
    /**
     * Screen-interactive state at the moment the daemon captured this row
     * (from the `isDisplayOn` CSV column). Consumers use this for things
     * like per-range screen-on time in the remaining-life estimator.
     * Default `true` keeps older callers that ignore the field sensible.
     */
    val isScreenOn: Boolean = true,
) {
    val displayPowerW: Double
        get() = powerW * BatteryDisplayConfig.cellMultiplier
}
