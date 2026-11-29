package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.view.Display
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
import com.cloudorz.openmonitor.core.data.ScreenStateTracker
import com.cloudorz.openmonitor.core.data.adaptivePollingFlow
import com.cloudorz.openmonitor.core.data.battery.BatteryFrameworkMath
import com.cloudorz.openmonitor.core.data.util.MonitorParser
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Synthesises a periodic [MonitorSnapshot] stream from world-readable Android
 * Framework APIs and sysfs paths so the Overview screen still shows live data
 * when the Rust daemon is not running (BASIC privilege mode).
 *
 * Coverage by source:
 *  - `BatteryManager` + `ACTION_BATTERY_CHANGED` Intent → capacity, voltage,
 *    current (mA + raw), temperature × 10, status code
 *  - `cpufreq/scaling_cur_freq` (world-readable on every Android we care about)
 *    → per-core current frequency in MHz
 *  - `/proc/meminfo` via [MemoryDataSource] → memory + swap totals
 *  - [BasicCpuLoadEstimator] → per-core load *estimate* (cpuidle residency,
 *    else cur/max frequency ratio); flagged via `cpuLoadEstimated`
 *  - [BasicGpuLoadEstimator] → GPU load estimate (API 36 GPU headroom, else
 *    any world-readable vendor sysfs node); flagged via `gpuLoadEstimated`
 *  - [ThermalStatusDataSource] → PowerManager throttling status + headroom
 *  - `DisplayManager` → live panel refresh rate
 *  - `EXTRA_CYCLE_COUNT` (API 34+) / `BATTERY_PROPERTY_CHARGE_COUNTER`
 *
 * Fields with no public replacement (exact `/proc/stat` load, thermal-zone
 * °C, top processes) stay null — the cards render "N/A" or the framework
 * substitute rather than fight SELinux.
 *
 * Only ticks while [PermissionManager.currentMode] is [PrivilegeMode.BASIC];
 * the flow returns `emptyFlow` in privileged modes so it never collides with
 * the daemon's 500 ms snapshot stream.
 */
@Singleton
class BasicModeSnapshotSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val memoryDataSource: MemoryDataSource,
    private val sysfsReader: SysfsReader,
    private val permissionManager: PermissionManager,
    private val refreshIntervalProvider: RefreshIntervalProvider,
    private val cpuLoadEstimator: BasicCpuLoadEstimator,
    private val gpuLoadEstimator: BasicGpuLoadEstimator,
    private val thermalStatusDataSource: ThermalStatusDataSource,
    private val screenStateTracker: ScreenStateTracker,
) {
    companion object {
        private const val CPU_BASE_PATH = "/sys/devices/system/cpu"
    }

    private val batteryManager: BatteryManager by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }

    private val displayManager: DisplayManager? by lazy {
        context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    }

    /**
     * Most recent synthetic snapshot. Lets one-shot readers
     * ([com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource.latestSnapshot])
     * see BASIC data instead of null when there is no daemon.
     */
    @Volatile var latest: MonitorSnapshot? = null
        private set

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val snapshots: Flow<MonitorSnapshot> = permissionManager.currentMode
        .flatMapLatest { mode ->
            if (mode == PrivilegeMode.BASIC) tickerFlow() else flow { /* idle */ }
        }

    /**
     * Ticks at the user's refresh interval (fixed: min = max = default, a
     * settings change restarts the ticker) and drops to
     * [com.cloudorz.openmonitor.core.data.SCREEN_OFF_POLL_INTERVAL_MS] while
     * the screen is off, resuming at once on screen-on. Widget / notification
     * reads in between go through [latestOrBuild].
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun tickerFlow(): Flow<MonitorSnapshot> = refreshIntervalProvider.intervalMs
        .flatMapLatest { intervalMs ->
            adaptivePollingFlow(
                minIntervalMs = intervalMs,
                maxIntervalMs = intervalMs,
                defaultIntervalMs = intervalMs,
                screenOn = screenStateTracker.interactive,
                emitter = { buildSnapshot().also { latest = it } },
            )
        }

    /**
     * [latest] if it is younger than [maxAgeMs], otherwise a snapshot built
     * on demand (widget / notification refresh while no UI is collecting
     * [snapshots]). Also refreshes [latest].
     */
    suspend fun latestOrBuild(maxAgeMs: Long = 5_000L): MonitorSnapshot {
        latest?.takeIf { System.currentTimeMillis() - it.timestamp < maxAgeMs }?.let { return it }
        return buildSnapshot().also { latest = it }
    }

    private suspend fun buildSnapshot(): MonitorSnapshot {
        val battery = readBattery()
        val memInfo = runCatching { memoryDataSource.getMemoryInfo() }.getOrNull()
        val coreFreqs = readCoreFreqsMhz()
        val totalMb = memInfo?.totalKB?.let { (it / 1024L).toInt() }
        val usedMb = memInfo?.let { ((it.totalKB - it.availableKB) / 1024L).toInt() }
        val coreCount = coreFreqs?.size ?: readCoreCount()
        val cpuLoad = runCatching { cpuLoadEstimator.estimate(coreCount, coreFreqs) }.getOrNull()
        val gpu = runCatching { gpuLoadEstimator.estimate() }.getOrNull()
        return MonitorSnapshot(
            cpuLoadPercent = cpuLoad?.total,
            cpuCoreLoads = cpuLoad?.perCore,
            cpuLoadEstimated = cpuLoad != null,
            cpuLoadFromFreqRatio = cpuLoad?.source == BasicCpuLoadEstimator.Source.FREQ_RATIO,
            cpuCoreFreqs = coreFreqs,
            gpuLoadPercent = gpu?.loadPercent,
            gpuFreqMhz = gpu?.freqMhz,
            gpuLoadEstimated = gpu != null,
            thermalStatus = thermalStatusDataSource.currentStatus(),
            thermalHeadroom = runCatching { thermalStatusDataSource.headroom() }.getOrNull(),
            displayRefreshHz = readRefreshRate(),
            batteryCycleCount = battery.cycleCount,
            batteryChargeCounterUah = battery.chargeCounterUah,
            batteryCurrentMa = battery.currentMa,
            batteryCurrentRaw = battery.currentRaw,
            batteryVoltageUv = battery.voltageUv,
            batteryCapacity = battery.capacity,
            batteryTempX10 = battery.tempX10,
            batteryStatusCode = battery.statusCode,
            memUsedMb = usedMb,
            memTotalMb = totalMb,
            memoryDetail = memInfo,
        )
    }

    /**
     * Per-core current frequency in MHz from `scaling_cur_freq` (kHz on disk).
     * Returns null when no core could be read — daemon-merged paths treat
     * null as "no live data, keep last static freq".
     */
    private suspend fun readCoreFreqsMhz(): List<Int>? {
        val coreCount = readCoreCount()
        if (coreCount <= 0) return null
        val freqs = ArrayList<Int>(coreCount)
        var anyRead = false
        for (i in 0 until coreCount) {
            val khz = sysfsReader.readLong("$CPU_BASE_PATH/cpu$i/cpufreq/scaling_cur_freq")
            if (khz != null) {
                freqs.add((khz / 1000L).toInt())
                anyRead = true
            } else {
                freqs.add(0)
            }
        }
        return if (anyRead) freqs else null
    }

    private suspend fun readCoreCount(): Int {
        val possible = sysfsReader.readString("$CPU_BASE_PATH/possible") ?: return Runtime.getRuntime().availableProcessors()
        val parts = possible.trim().split("-")
        return if (parts.size == 2) (parts[1].toIntOrNull()?.plus(1) ?: Runtime.getRuntime().availableProcessors())
        else Runtime.getRuntime().availableProcessors()
    }

    private fun readRefreshRate(): Float? = try {
        displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate?.takeIf { it > 0f }
    } catch (_: Exception) {
        null
    }

    private data class BatteryReading(
        val currentMa: Int?,
        val currentRaw: Long?,
        val voltageUv: Int?,
        val capacity: Int?,
        val tempX10: Int?,
        val statusCode: Int?,
        val cycleCount: Int?,
        val chargeCounterUah: Int?,
    )

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun readBattery(): BatteryReading {
        val intent: Intent? = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val statusCode = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.takeIf { it >= 0 }
        val isCharging = statusCode == BatteryManager.BATTERY_STATUS_CHARGING ||
            statusCode == BatteryManager.BATTERY_STATUS_FULL

        val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val capacity = if (rawLevel >= 0 && scale > 0) (rawLevel * 100) / scale else null

        val tempRaw = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempX10 = if (tempRaw != 0) tempRaw else null

        // Voltage extra is mV; snapshot field is µV.
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val voltageUv = if (voltageMv > 0) voltageMv * 1000 else null

        // Current — try BatteryManager first (µA on most kernels), then the
        // intent's `current_now` extra. Normalise to mA via the same parser
        // the daemon uses so OEM µA-vs-mA quirks behave identically.
        val apiUa = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val rawCurrent: Long? = when {
            apiUa != Int.MIN_VALUE && apiUa != 0 -> apiUa.toLong()
            else -> {
                val intentRaw = intent?.getIntExtra("current_now", 0) ?: 0
                if (intentRaw != 0) intentRaw.toLong() else null
            }
        }
        val currentMa: Int? = rawCurrent?.let {
            val ma = MonitorParser.normalizeCurrentToMa(it)
            MonitorParser.ensureCurrentSign(ma, isCharging)
        }

        // EXTRA_CYCLE_COUNT is public from API 34; older releases only
        // expose it through root-only sysfs.
        val cycleCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            intent?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)?.takeIf { it >= 0 }
        } else {
            null
        }
        val chargeCounterUah = BatteryFrameworkMath.supportedOrNull(
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
        )

        return BatteryReading(
            currentMa = currentMa,
            currentRaw = rawCurrent,
            voltageUv = voltageUv,
            capacity = capacity,
            tempX10 = tempX10,
            statusCode = statusCode,
            cycleCount = cycleCount,
            chargeCounterUah = chargeCounterUah,
        )
    }
}
