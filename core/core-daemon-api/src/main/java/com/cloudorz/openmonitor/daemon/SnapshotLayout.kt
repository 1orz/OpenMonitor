package com.cloudorz.openmonitor.daemon

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DaemonSnapshot(
    @SerialName("ts_ns") val tsNs: Long = 0L,
    val cpu: CpuBlock = CpuBlock(),
    val gpu: GpuBlock = GpuBlock(),
    val mem: MemBlock = MemBlock(),
    val zram: ZramBlock = ZramBlock(),
    val batt: BattBlock = BattBlock(),
    val fps: FpsBlock = FpsBlock(),
    val focus: FocusBlock = FocusBlock(),
    val thermal: ThermalBlock = ThermalBlock(),
    val procs: ProcBlock = ProcBlock(),
) {
    // Derived helpers used by the UI — keep these so call sites don't
    // all need to recompute them.
    val cpuTempC: Float get() = if (cpu.tempX10 < 0) Float.NaN else cpu.tempX10 / 10f
    val gpuTempC: Float get() = if (gpu.tempX10 < 0) Float.NaN else gpu.tempX10 / 10f
    val batteryTempC: Float get() = if (batt.tempX10 < 0) Float.NaN else batt.tempX10 / 10f
    val fpsValue: Float get() = if (fps.x100 < 0) Float.NaN else fps.x100 / 100f
}

@Serializable
data class CpuBlock(
    val load: IntArray = IntArray(16) { -1 },
    val freq: IntArray = IntArray(16) { -1 },
    @SerialName("temp_x10") val tempX10: Int = -1,
    /** Per-core cycles/sec (best available method). `-1` = unavailable. */
    @SerialName("core_cycles_per_sec") val coreCyclesPerSec: LongArray = LongArray(0),
    /** 0=estimate, 1=residency, 2=PMU. */
    @SerialName("cycle_source") val cycleSource: Int = 0,
) {
    override fun equals(other: Any?) = this === other
    override fun hashCode() = tempX10
}

@Serializable
data class GpuBlock(
    val load: Int = -1,
    val freq: Int = -1,
    @SerialName("temp_x10") val tempX10: Int = -1,
)

@Serializable
data class MemBlock(
    @SerialName("total_mb") val totalMb: Int = -1,
    @SerialName("avail_mb") val availMb: Int = -1,
    @SerialName("ddr_mbps") val ddrMbps: Int = -1,
    @SerialName("free_kb") val freeKb: Int = -1,
    @SerialName("buffers_kb") val buffersKb: Int = -1,
    @SerialName("cached_kb") val cachedKb: Int = -1,
    @SerialName("swap_total_kb") val swapTotalKb: Int = -1,
    @SerialName("swap_free_kb") val swapFreeKb: Int = -1,
    @SerialName("swap_cached_kb") val swapCachedKb: Int = -1,
)

@Serializable
data class ZramBlock(
    @SerialName("orig_kb") val origKb: Int = -1,
    @SerialName("compr_kb") val comprKb: Int = -1,
    @SerialName("used_kb") val usedKb: Int = -1,
    @SerialName("limit_kb") val limitKb: Int = -1,
    @SerialName("max_kb") val maxKb: Int = -1,
)

@Serializable
data class BattBlock(
    @SerialName("current_ma") val currentMa: Int = 0,
    @SerialName("voltage_mv") val voltageMv: Int = 0,
    @SerialName("temp_x10") val tempX10: Int = -1,
    val capacity: Int = -1,
    val status: Int = 1, // BATTERY_STATUS_UNKNOWN
    /** Untouched `current_now` from sysfs. `Long.MIN_VALUE` = no reading;
     *  otherwise preserves the OEM-dependent unit (µA or mA) and sign. */
    @SerialName("current_raw") val currentRaw: Long = Long.MIN_VALUE,
)

@Serializable
data class FpsBlock(
    val x100: Int = -1,
    val jank: Int = 0,
    @SerialName("big_jank") val bigJank: Int = 0,
    val layer: String = "",
    /** Foreground tracked layer's active buffer width (px) — the actual render
     *  target, often lower than the device screen for games. `-1` = unavailable. */
    @SerialName("render_w") val renderW: Int = -1,
    /** Foreground tracked layer's active buffer height (px). `-1` = unavailable. */
    @SerialName("render_h") val renderH: Int = -1,
    /** Display refresh rate × 100 (e.g. `12000` = 120 Hz): the live panel
     *  rate (LTPO-aware) where the device exposes one, else the active
     *  mode's nominal rate. `-1` = unavailable. */
    @SerialName("refresh_hz_x100") val refreshHzX100: Int = -1,
    /** Mean present-to-present frame time over the last sample window,
     *  ms × 100. Baseline pacing, shown alongside the max. `-1` = unavailable. */
    @SerialName("frame_time_avg_x100") val frameTimeAvgX100: Int = -1,
    /** Worst present-to-present frame time over the last sample window,
     *  ms × 100 (e.g. `3333` = 33.33 ms). The real per-frame interval from
     *  SurfaceFlinger `--latency` — not `1000/fps` — so single dropped frames
     *  are visible. `-1` = unavailable. */
    @SerialName("frame_time_max_x100") val frameTimeMaxX100: Int = -1,
    /** Chronological per-frame present-to-present times for the window
     *  (ms × 100), for a per-frame bar chart. Empty when unavailable. */
    @SerialName("frame_times_x100") val frameTimesX100: List<Int> = emptyList(),
)

/**
 * Full thermal-zone list. Empty unless the client subscribed via
 * `set_topics { thermal_zones: true }`. CPU/GPU summary temps live in
 * [CpuBlock.tempX10] / [GpuBlock.tempX10] and are always sampled.
 */
@Serializable
data class ThermalBlock(
    val zones: List<ThermalZoneEntry> = emptyList(),
)

@Serializable
data class ThermalZoneEntry(
    val name: String = "",
    /** 0=unknown, 1=cpu, 2=gpu, 3=npu, 4=modem, 5=battery, 6=skin, 7=soc, 8=ddr. */
    val kind: Int = 0,
    @SerialName("temp_x10") val tempX10: Int = -1,
)

/**
 * On-demand process / thread block. Populated only when the related topics
 * are subscribed; the daemon's proc sampler parks on a condvar when both
 * topics are off.
 */
@Serializable
data class ProcBlock(
    val top: List<ProcEntry> = emptyList(),
    /** Echo of the `threads_pid` topic value when the last tick ran. */
    @SerialName("threads_of") val threadsOf: Int = 0,
    val threads: List<ThreadEntry> = emptyList(),
)

@Serializable
data class ProcEntry(
    val pid: Int = 0,
    val ppid: Int = 0,
    val uid: Int = -1,
    val name: String = "",
    /** `/proc/[pid]/cmdline` with null-byte separators replaced by spaces.
     *  Empty when the process has no cmdline (kernel threads). */
    val cmdline: String = "",
    /** Single-core-normalised CPU percentage × 10 (0 – 1000). */
    @SerialName("cpu_pct_x10") val cpuPctX10: Int = 0,
    @SerialName("rss_kb") val rssKb: Int = 0,
    /** `R`/`S`/`D`/`Z`/`T` straight from `/proc/[pid]/stat`. */
    val state: String = "",
)

@Serializable
data class ThreadEntry(
    val tid: Int = 0,
    val name: String = "",
    @SerialName("cpu_pct_x10") val cpuPctX10: Int = 0,
    @SerialName("last_cpu") val lastCpu: Int = -1,
    val affinity: String = "",
)

@Serializable
data class FocusBlock(
    val pkg: String = "",
    /**
     * Android multi-user ID. `0` is the owner; non-zero identifies a clone
     * (ColorOS 分身 → 999, Work Profile → typically 10). Consumers disambiguate
     * same-package clones by pairing this with the process UID — the `u<N>_aXXX`
     * segment in `ps -o USER`, or `/proc/PID/status` Uid / 100000.
     */
    @SerialName("user_id") val userId: Int = 0,
    @SerialName("screen_on") val screenOn: Boolean = true,
)
