package com.cloudorz.openmonitor.feature.battery

import com.cloudorz.openmonitor.core.common.logging.Log
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.CsvExporter
import com.cloudorz.openmonitor.core.data.battery.BatteryCalibration
import com.cloudorz.openmonitor.core.data.datasource.PowerMonitorDataSource
import com.cloudorz.openmonitor.core.data.repository.BatteryRecordRepository
import com.cloudorz.openmonitor.core.data.repository.BatteryRepository
import com.cloudorz.openmonitor.core.model.battery.AppUsageEntry
import com.cloudorz.openmonitor.core.model.battery.BatteryChartPoint
import com.cloudorz.openmonitor.core.model.battery.BatteryEstimation
import com.cloudorz.openmonitor.core.model.battery.BatteryStatus
import com.cloudorz.openmonitor.core.model.power.PowerRailReading
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.math.abs

/**
 * Battery history visible range. Used to still have 1h/6h/24h zoom buckets
 * but none of them earned their space — daemon CSV segments cover the full
 * window at chart-ready density anyway, so the short ranges were just
 * filtering out data the user could still read at a glance. Keep a single
 * 7-day range so the reader continues to accept a range argument without
 * needing a larger refactor.
 */
enum class TimeRange(val label: String, val durationMs: Long) {
    LAST_7D("7d", 604_800_000L),
}

/**
 * Wall-clock tick for [BatteryViewModel.timeWindow]. 30 s is short enough
 * that "last 1 h" never feels visibly frozen, and long enough that we don't
 * re-query the CSV datasource more often than it re-emits on its own poll.
 */
private const val TIME_WINDOW_TICK_MS = 30_000L

/**
 * Matches `daemon-rust/src/battery/mod.rs#INTERVAL_MS`. When that constant
 * becomes configurable (Phase 4) this will need to flow through the IPC
 * layer rather than being hard-coded here.
 */
private const val DAEMON_SAMPLE_INTERVAL_MS = 5_000L

/**
 * Longest step between consecutive full-resolution rows that still counts
 * as continuous sampling. Anything longer is a recording-off / reboot /
 * daemon-down / suspend gap and must not be integrated as if the next
 * sample's state held throughout.
 */
private const val MAX_SAMPLE_GAP_MS = DAEMON_SAMPLE_INTERVAL_MS * 6

/**
 * Rolling live-current buffer depth. 60 × 500 ms daemon snapshot cadence
 * ≈ 30 s of sparkline history — long enough to read trends, short enough
 * to feel instantaneous when plug/unplug transitions happen.
 */
private const val SPARKLINE_CAPACITY = 60

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BatteryViewModel @Inject constructor(
    private val batteryRepository: BatteryRepository,
    private val batteryRecordRepository: BatteryRecordRepository,
    private val csvExporter: CsvExporter,
    private val batteryCalibration: BatteryCalibration,
    @param:ApplicationContext private val appContext: Context,
    permissionManager: PermissionManager,
    powerMonitorDataSource: PowerMonitorDataSource,
) : ViewModel() {

    /** True without a daemon: the screen shows framework-API substitutes. */
    val isBasicMode: StateFlow<Boolean> = permissionManager.currentMode
        .map { it == PrivilegeMode.BASIC }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), permissionManager.currentMode.value == PrivilegeMode.BASIC)

    /**
     * ODPM rail / subsystem averages (API 35+, any mode). Empty on devices
     * without power monitors — the card hides itself then.
     */
    val powerRails: StateFlow<List<PowerRailReading>> = powerMonitorDataSource.observeRails()
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Reactive view of the calibration multiplier + detection flag. */
    val calibrationState: StateFlow<BatteryCalibration.Snapshot> = batteryCalibration.state

    /** Apply a manual calibration override. `detected = true` suppresses auto-detect. */
    fun applyCalibration(value: Long) {
        batteryCalibration.set(value, detected = true)
    }

    /** Clear detection flag so the next discharge sample re-infers the multiplier. */
    fun resetCalibration() {
        batteryCalibration.resetForReDetection()
    }

    /** Whether the daemon is archiving battery samples to disk. */
    val recordingEnabled: StateFlow<Boolean> = batteryRepository.recordingEnabled

    /** User-driven flip of the "record battery history" preference. */
    fun setRecordingEnabled(enabled: Boolean) {
        viewModelScope.launch { batteryRepository.setRecordingEnabled(enabled) }
    }

    /**
     * Wipes every persisted battery CSV segment. Emits no state of its own;
     * the [chartData] / [appUsageList] Flows re-poll within 5 s via
     * [BatteryCsvDataSource]'s existing observer and simply return empty
     * results once the files are gone, so the UI updates itself.
     */
    fun clearHistory() {
        viewModelScope.launch { batteryRecordRepository.clearHistory() }
    }

    val batteryStatus: StateFlow<BatteryStatus> = batteryRepository
        .observeBatteryStatus()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BatteryStatus())

    val timeRange = MutableStateFlow(TimeRange.LAST_7D)

    /**
     * `(startMs, endMs)` for the active range. Re-computed every
     * [TIME_WINDOW_TICK_MS] so a "last 24 h" view keeps sliding against wall
     * clock instead of freezing at the moment the screen first opened.
     */
    private val timeWindow: StateFlow<Pair<Long, Long>> = timeRange
        .flatMapLatest { range ->
            flow {
                while (true) {
                    val now = System.currentTimeMillis()
                    emit((now - range.durationMs) to now)
                    delay(TIME_WINDOW_TICK_MS)
                }
            }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            run {
                val now = System.currentTimeMillis()
                (now - TimeRange.LAST_7D.durationMs) to now
            },
        )

    /**
     * Full-resolution records for the active window. [chartData] downsamples
     * this for rendering; [estimation] consumes it raw — feeding the
     * decimated [chartData] into the estimator under-counted screen-on time
     * (count × sample-interval) and skewed avg-power by ~10×.
     */
    private val chartRecords: StateFlow<List<BatteryChartPoint>> = timeWindow
        .flatMapLatest { (start, end) ->
            batteryRecordRepository.getRecordsForChart(start, end)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chartData: StateFlow<List<BatteryChartPoint>> = chartRecords
        .map { points -> downsample(points, timeRange.value) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Energy discharged over the window, integrated on full-resolution
     * [chartRecords] (the decimated [chartData] stretches each step ~10×).
     */
    val dischargedEnergyWh: StateFlow<Double> = chartRecords
        .map { computeDischargedWh(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    /**
     * Per-app aggregate. Previously a one-shot snapshot — repository now
     * returns a Flow driven by the CSV reader's poll loop, so new daemon
     * writes surface without the user having to navigate away and back.
     */
    val appUsageList: StateFlow<List<AppUsageEntry>> = timeWindow
        .flatMapLatest { (start, end) ->
            batteryRecordRepository.getAppUsageBreakdown(start, end)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val estimation: StateFlow<BatteryEstimation> = combine(
        chartRecords,
        batteryStatus,
    ) { points, battery ->
        computeEstimation(points, battery)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        BatteryEstimation(0, 0.0, 0.0, 0),
    )

    /**
     * Rolling live-current sparkline independent of the CSV archive.
     *
     * Previously this projected the tail of [chartData], which ultimately
     * comes from the 5 s CSV poll + the 30 s window tick — so the "real
     * time" strip at the top of the battery card inherited both of those
     * delays. Borrowing BatteryRecorder's `LiveRecordSessionStateHolder`
     * pattern, we instead fold the daemon's 500 ms snapshot stream
     * (`batteryStatus.currentMa`) into a fixed-size ring buffer. 60
     * samples × 500 ms ≈ 30 s of history, updated in place as each
     * snapshot lands; no dependency on whether recording is enabled.
     */
    val currentSparkline: StateFlow<List<Int>> = batteryStatus
        .map { it.currentMa }
        .runningFold(emptyList<Int>()) { acc, value ->
            (acc + value).takeLast(SPARKLINE_CAPACITY)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setTimeRange(range: TimeRange) {
        timeRange.value = range
    }

    fun prepareExportUri(onReady: (Uri) -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            val (start, end) = timeWindow.value
            val uri = withContext(Dispatchers.IO) {
                try {
                    val resolver = appContext.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "battery_${start}_${end}.csv")
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor",
                        )
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val u = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return@withContext null
                    try {
                        resolver.openOutputStream(u)?.use {
                            csvExporter.exportBatteryRecords(start, end, it)
                        } ?: run {
                            resolver.delete(u, null, null)
                            return@withContext null
                        }
                    } catch (e: Exception) {
                        resolver.delete(u, null, null)
                        throw e
                    }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(u, done, null, null)
                    u
                } catch (e: Exception) {
                    Log.w("OM-BatteryVM", "Export CSV prep failed", e)
                    null
                }
            }
            if (uri != null) onReady(uri) else onError("Export failed")
        }
    }

    private fun downsample(
        points: List<BatteryChartPoint>,
        range: TimeRange,
    ): List<BatteryChartPoint> {
        if (points.size <= 500) return points
        // Single range now: roughly one point every ~5 min at daemon's 5 s
        // sampling cadence, which keeps 7 days visibly smooth without
        // shipping 120k points to the chart.
        val step = when (range) {
            TimeRange.LAST_7D -> 10
        }
        return points.filterIndexed { index, _ -> index % step == 0 }
    }

    private fun computeEstimation(
        points: List<BatteryChartPoint>,
        battery: BatteryStatus,
    ): BatteryEstimation {
        // Screen-on time covers the whole window (it sits next to the
        // window-wide stats in the chart footer), so compute it before the
        // 30-minute slice and its early returns.
        val screenOnMs = computeScreenOnMs(points)

        // Use last 30 minutes of data for estimation
        val now = System.currentTimeMillis()
        val recent = points.filter { it.timestamp > now - 30 * 60 * 1000L }
        // Without enough recorded history (e.g. BASIC mode right after
        // enabling recording) fall back to the platform's own estimate:
        // PowerManager discharge prediction / BatteryManager charge time.
        val platformRemaining = platformRemainingMinutes(battery)
        if (recent.size < 2) {
            return BatteryEstimation(platformRemaining, 0.0, 0.0, screenOnMs)
        }

        val first = recent.first()
        val last = recent.last()
        val elapsedMinutes = (last.timestamp - first.timestamp) / 60_000.0
        if (elapsedMinutes < 1) {
            return BatteryEstimation(platformRemaining, 0.0, 0.0, screenOnMs)
        }

        val drainRate = (first.capacity - last.capacity) / elapsedMinutes
        val avgPower = recent.map { abs(it.displayPowerW) }.average()

        val remaining = if (battery.isCharging) {
            if (drainRate >= 0) 0 else ((100 - battery.capacity) / abs(drainRate)).toInt()
        } else {
            if (drainRate <= 0) 0 else (battery.capacity / drainRate).toInt()
        }

        return BatteryEstimation(
            remainingMinutes = remaining.takeIf { it > 0 } ?: platformRemaining,
            drainRatePercentPerMinute = drainRate,
            avgPowerW = avgPower,
            screenOnTimeMs = screenOnMs,
        )
    }
}

/**
 * Remaining minutes from the framework estimators, 0 when there is none:
 * charge time remaining while charging, discharge prediction otherwise.
 */
internal fun platformRemainingMinutes(battery: BatteryStatus): Int {
    val ms = if (battery.isCharging) battery.chargeTimeRemainingMs else battery.dischargePredictionMs
    return ms?.takeIf { it > 0L }?.let { (it / 60_000L).toInt() } ?: 0
}

/**
 * Screen-on time summed from the real gaps between consecutive rows (the
 * left row's `isScreenOn` holds for the step), so it doesn't depend on the
 * sample cadence. `isScreenOn` comes straight from the daemon's CSV column.
 * Steps longer than [MAX_SAMPLE_GAP_MS] are sampling gaps and are skipped.
 */
internal fun computeScreenOnMs(points: List<BatteryChartPoint>): Long {
    var total = 0L
    for (i in 1 until points.size) {
        val dt = points[i].timestamp - points[i - 1].timestamp
        if (dt <= 0 || dt > MAX_SAMPLE_GAP_MS) continue
        if (points[i - 1].isScreenOn) total += dt
    }
    return total
}

/**
 * Energy drawn from the battery while not charging. Power is Linux-signed
 * (discharge negative) so we take the magnitude and skip charging steps
 * rather than letting charge and discharge cancel. Steps longer than
 * [MAX_SAMPLE_GAP_MS] are sampling gaps and are skipped.
 */
internal fun computeDischargedWh(points: List<BatteryChartPoint>): Double {
    var totalWs = 0.0
    for (i in 1 until points.size) {
        val dtMs = points[i].timestamp - points[i - 1].timestamp
        if (dtMs <= 0 || dtMs > MAX_SAMPLE_GAP_MS) continue
        val p = points[i - 1]
        if (!p.isCharging) totalWs += abs(p.displayPowerW) * dtMs / 1000.0
    }
    return totalWs / 3600.0
}
