package com.cloudorz.openmonitor.core.model.fps

import com.cloudorz.openmonitor.core.model.battery.BatteryDisplayConfig

data class FpsFrameRecord(
    val timestamp: Long,
    val fps: Double,
    val jankCount: Int,
    val bigJankCount: Int,
    val maxFrameTimeMs: Int,
    /** Mean present-to-present frame time in the window (ms). `0.0` for old
     *  recordings made before per-window avg was captured. */
    val avgFrameTimeMs: Double = 0.0,
    val frameTimesMs: List<Int>,
    val cpuLoad: Double,
    val cpuTemp: Double,
    val gpuLoad: Double,
    val gpuTemp: Double,
    val gpuFreqMhz: Int,
    val batteryCapacity: Int,
    val batteryCurrentMa: Int,
    val batteryTemp: Double,
    val powerW: Double,
    val cpuCoreLoads: List<Double>,
    val cpuCoreFreqsMhz: List<Long>,
    val packageName: String = "",
    val ddrFreqMbps: Int = 0,
    val memUsedMb: Int = 0,
    val memTotalMb: Int = 0,
    /** Per-cluster cycles/sec at sample time. Empty for old recordings. */
    val cpuClusterCyclesPerSec: List<Long> = emptyList(),
    /** How cycles were measured: 0=estimate, 1=residency (time_in_state),
     *  2=PMU (measured). Lets the chart label the metric honestly. `0` for
     *  recordings made before this was captured. */
    val cycleSource: Int = 0,
) {
    val displayPowerW: Double
        get() = powerW * BatteryDisplayConfig.cellMultiplier
}
