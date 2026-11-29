package com.cloudorz.openmonitor.core.model.monitor

import com.cloudorz.openmonitor.core.model.fps.FpsData
import com.cloudorz.openmonitor.core.model.memory.MemoryInfo
import com.cloudorz.openmonitor.core.model.memory.ZramStats
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone

data class MonitorSnapshot(
    val cpuLoadPercent: Double? = null,
    val cpuCoreLoads: List<Double>? = null,
    val cpuCoreFreqs: List<Int>? = null,
    /** Per-core cycles/sec from the daemon (best available method). */
    val cpuCoreCyclesPerSec: List<Long>? = null,
    /** 0=estimate, 1=residency (time_in_state), 2=PMU. See daemon cpu.rs. */
    val cpuCycleSource: Int = 0,
    val gpuLoadPercent: Double? = null,
    val gpuFreqMhz: Int? = null,
    val cpuTempCelsius: Double? = null,
    val gpuTempCelsius: Double? = null,
    val batteryCurrentMa: Int? = null,
    val batteryCurrentUa: Int? = null,
    /**
     * Untouched `/sys/class/power_supply/battery/current_now` integer —
     * unit and sign exactly as the kernel reports. `null` when the daemon
     * couldn't read it. Display layers run [BatteryCalibration.toMilliamps]
     * on this to get real milliamps regardless of OEM (µA vs mA) quirks.
     */
    val batteryCurrentRaw: Long? = null,
    val batteryVoltageUv: Int? = null,
    val batteryPowerMw: Int? = null,
    /** 0-100 from `/sys/class/power_supply/battery/capacity`. */
    val batteryCapacity: Int? = null,
    /** Celsius × 10 from sysfs (-1 → null). */
    val batteryTempX10: Int? = null,
    /** BatteryManager.BATTERY_STATUS_* integer. `null` when daemon not available. */
    val batteryStatusCode: Int? = null,
    val batteryCycleCount: Int? = null,
    val batteryChargeFullUah: Int? = null,
    val batteryChargeFullDesignUah: Int? = null,
    val batteryChargeCounterUah: Int? = null,
    val batteryHealth: String? = null,
    val ddrFreqMbps: Int? = null,
    val memUsedMb: Int? = null,
    val memTotalMb: Int? = null,
    /**
     * Full `/proc/meminfo` breakdown reported by the daemon. `null` when the
     * daemon payload didn't include it (shouldn't happen in current builds —
     * all sampler ticks populate it).
     */
    val memoryDetail: MemoryInfo? = null,
    /**
     * `/sys/block/zram0/mm_stat` reported by the daemon. `null` when the
     * device has no zram or the file wasn't readable when the daemon opened
     * the sampler.
     */
    val zramStats: ZramStats? = null,
    val fpsData: FpsData? = null,
    /**
     * Full thermal-zone list. `null` when the `thermal_zones` topic is not
     * subscribed; an empty list means the device reported no zones.
     */
    val thermalZones: List<ThermalZone>? = null,
    /**
     * Top-N processes by CPU. `null` when the `proc_top` topic is off.
     */
    val processTop: List<ProcessInfo>? = null,
    /**
     * Threads of [threadsOfPid]. `null` when no thread topic is active.
     */
    val threads: List<ThreadInfo>? = null,
    /**
     * Echo of the `threads_pid` topic — the pid whose threads the daemon was
     * sampling on the tick that produced [threads]. Lets consumers drop
     * stale thread samples after a pid switch.
     */
    val threadsOfPid: Int? = null,
    // ---- BASIC-mode (framework API) fields -------------------------------
    // Filled by BasicModeSnapshotSource when no daemon is running. All are
    // nullable / defaulted so the daemon adapter path is unaffected.
    /**
     * `PowerManager.getCurrentThermalStatus()` (THERMAL_STATUS_* 0..6).
     * `null` when the platform didn't report one.
     */
    val thermalStatus: Int? = null,
    /**
     * `PowerManager.getThermalHeadroom(0)` — normalised, 1.0 == SEVERE
     * throttling. Not a temperature. `null` when unsupported / NaN.
     */
    val thermalHeadroom: Float? = null,
    /**
     * True when [cpuLoadPercent] / [cpuCoreLoads] are an estimate (cpuidle
     * residency or cur/max frequency ratio) rather than `/proc/stat` deltas.
     */
    val cpuLoadEstimated: Boolean = false,
    /** With [cpuLoadEstimated]: true when the estimate is the cur/max frequency ratio. */
    val cpuLoadFromFreqRatio: Boolean = false,
    /** True when [gpuLoadPercent] came from GPU headroom or a best-effort sysfs probe. */
    val gpuLoadEstimated: Boolean = false,
    /** Live panel refresh rate of the default display (Hz). */
    val displayRefreshHz: Float? = null,
    val daemonRunner: String = "",  // "root" | "shell" | "" (non-daemon path)
    val timestamp: Long = System.currentTimeMillis(),
) {
    val precisePowerW: Double?
        get() {
            if (batteryCurrentUa != null && batteryVoltageUv != null) {
                return kotlin.math.abs(batteryCurrentUa.toLong() * batteryVoltageUv.toLong()) / 1e12
            }
            if (batteryPowerMw != null) return batteryPowerMw / 1000.0
            if (batteryCurrentMa != null) return null
            return null
        }
}
