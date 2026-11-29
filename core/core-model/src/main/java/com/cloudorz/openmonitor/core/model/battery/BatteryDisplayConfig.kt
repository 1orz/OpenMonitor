package com.cloudorz.openmonitor.core.model.battery

object BatteryDisplayConfig {
    @Volatile
    var dualCellEnabled: Boolean = false

    val cellMultiplier: Double
        get() = if (dualCellEnabled) 2.0 else 1.0
}
