package com.cloudorz.openmonitor.core.data.battery

import android.content.Context
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.model.battery.BatteryChartPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Reader for the Rust daemon's battery archive.
 *
 * The daemon writes append-only CSV segments under `battery/{charge,discharge}/`
 * within its data dir (`/data/data/<pkg>/files/battery/` under root, or
 * `/data/local/tmp/openmonitor/battery/` under shell / Shizuku). Both paths
 * are world-readable by the app UID, so the datasource probes both and reads
 * whichever has data.
 *
 * Row format (produced by `daemon-rust/src/battery/writer.rs`):
 *
 * ```text
 * timestamp,power,packageName,userId,capacity,isDisplayOn,temp,voltage,current
 * ```
 *
 * `voltage` is µV, normalised by the daemon (magnitude unambiguous).
 * `current` and `power` are **raw** — unit / sign vary by OEM, and
 * [BatteryCalibration] supplies the multiplier that turns them into W / µA.
 */
@Singleton
class BatteryCsvDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val calibration: BatteryCalibration,
) {
    companion object {
        private const val TAG = "OM-BatteryCsvDataSource"

        /** Poll cadence for the Flow surface — matches the daemon's 5 s write cadence. */
        private const val POLL_INTERVAL_MS = 5_000L

        /**
         * Upper bound on the elapsed time a single inter-row gap may credit to
         * an app's usage duration. The daemon nominally writes every
         * [POLL_INTERVAL_MS]; a larger gap means rows went missing (doze
         * suspend, daemon restart, recording toggled off→on, 24 h segment
         * rotation, or an Idle/Full status stretch that writes nothing), so we
         * credit one capped tick rather than pretending the whole gap was
         * active foreground time. 3× the cadence tolerates a couple of dropped
         * samples without inflating across real gaps.
         */
        private const val GAP_DURATION_CAP_MS = POLL_INTERVAL_MS * 3

        /**
         * Heuristic bound on how long ago a clock-skewed "file start" can be
         * and still overlap the query window. CSV segments are at most 24 h
         * (daemon caps [writer::MAX_SEGMENT_MS] at 24 h), so a file whose
         * name says it opened more than 24 h before `startMs` cannot have
         * rows in the window.
         */
        private const val MAX_SEGMENT_MS = 24 * 60 * 60 * 1000L

        /**
         * Pure per-app "usage scenario" aggregation. Extracted from
         * [loadAppAggregates] so it's unit-testable without the filesystem or
         * [BatteryCalibration]. [rows] **must be ascending by timestamp**
         * ([collectRows] sorts before calling); [toWatts] maps raw power → W.
         *
         * "Usage time" means **active foreground time on battery** — a row only
         * counts when it is screen-on *and* discharging. This is deliberate:
         *
         *  * The daemon keeps a *sticky* foreground pkg when `dumpsys` can't see
         *    a resumed activity (screen off / pure-PiP — see
         *    `daemon-rust/src/fg.rs`), and still writes a discharge row every
         *    [POLL_INTERVAL_MS] while locked. Counting those rows used to credit
         *    the whole screen-off standby window to whatever app was foreground
         *    when the user locked the phone. Gating on `screenOn` drops it.
         *  * Charge rows carry positive "power" and unrelated on-charger time,
         *    so gating on `!isCharging` keeps duration *and* the AVG/MAX
         *    power/temperature consistent with the discharge drain shown beside
         *    them in the UI.
         *
         * Duration is attributed **forward along the whole row stream**: each
         * credited row owns the capped gap to the *next row of any app or
         * state* (the last row gets one nominal [POLL_INTERVAL_MS] tick), and
         * that time goes only to the row's own app. Measuring against the
         * same app's previous row instead would, on A -> B -> A, credit A with
         * the time B was in the foreground, so per-app times summed to more
         * than the real screen-on time. This replaces the old
         * `recordCount * 5000ms` quantum that both over-counted standby and
         * ignored the timestamps it already had.
         */
        internal fun aggregateAppUsage(
            rows: List<CsvRow>,
            toWatts: (Long) -> Double,
        ): List<AppUsageAggregate> {
            val groups = HashMap<AppKey, AggregateAccum>()
            for ((i, row) in rows.withIndex()) {
                if (row.packageName.isEmpty()) continue
                // Gate: only active (screen-on) discharge time counts as "usage".
                if (!row.screenOn || row.isCharging) continue
                // Capped gap to the next row of the full stream, so the interval
                // ends at an app switch / screen-off / charge transition.
                val next = rows.getOrNull(i + 1)
                val dtMs = if (next == null) {
                    POLL_INTERVAL_MS
                } else {
                    (next.timestampMs - row.timestampMs).coerceIn(0L, GAP_DURATION_CAP_MS)
                }
                val key = AppKey(row.packageName, row.userId)
                val accum = groups.getOrPut(key) { AggregateAccum() }
                accum.add(row, toWatts(row.rawPower), dtMs)
            }
            return groups.entries.map { (key, accum) ->
                AppUsageAggregate(
                    packageName = key.packageName,
                    userId = key.userId,
                    avgPowerW = accum.avgPower,
                    avgTemp = accum.avgTempC,
                    maxTemp = accum.maxTempC,
                    durationMs = accum.durationMs,
                    firstSeenMs = accum.firstSeenMs,
                    lastSeenMs = accum.lastSeenMs,
                )
            }.sortedByDescending { it.durationMs }
        }
    }

    /**
     * Reactive chart data for `[startMs, endMs]` — re-emits as daemon writes.
     *
     * The caller's [endMs] is treated as a floor; every poll re-reads up
     * to `max(endMs, System.currentTimeMillis())`. Without this, rows the
     * daemon appends after the caller last captured a window boundary
     * (ViewModel ticks the window at ~30 s) get silently filtered out by
     * [collectRows] until the next window tick — which made the chart look
     * like it was stuck until the user navigated away and back.
     */
    fun observeChartPoints(startMs: Long, endMs: Long): Flow<List<BatteryChartPoint>> =
        flow {
            while (coroutineContext.isActive) {
                val now = System.currentTimeMillis()
                val effectiveEnd = maxOf(endMs, now)
                emit(loadChartPoints(startMs, effectiveEnd))
                delay(POLL_INTERVAL_MS)
            }
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** Reactive per-app aggregate for `[startMs, endMs]`. Same rolling-end
     *  behaviour as [observeChartPoints] so newly-written rows show up
     *  without waiting on the ViewModel's 30 s window tick. */
    fun observeAppAggregates(startMs: Long, endMs: Long): Flow<List<AppUsageAggregate>> =
        flow {
            while (coroutineContext.isActive) {
                val now = System.currentTimeMillis()
                val effectiveEnd = maxOf(endMs, now)
                emit(loadAppAggregates(startMs, effectiveEnd))
                delay(POLL_INTERVAL_MS)
            }
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** One-shot variant used for CSV export and similar non-reactive paths. */
    suspend fun loadRowsOnce(startMs: Long, endMs: Long): List<CsvRow> =
        withContext(Dispatchers.IO) { collectRows(startMs, endMs) }

    suspend fun latestRow(): CsvRow? = withContext(Dispatchers.IO) {
        discoverRoots()
            .asSequence()
            .flatMap { sequenceOf(File(it, BatteryCalibration.CHARGE_DIR), File(it, BatteryCalibration.DISCHARGE_DIR)) }
            .flatMap { segmentFiles(it) }
            .mapNotNull { file ->
                // Only need the last line per file; still read them all — this
                // runs only when the UI asks for "most recent sample overall".
                val charge = calibration.isChargeSegment(file.parentFile?.name ?: "")
                parseAllRows(file, charge).lastOrNull()
            }
            .maxByOrNull { it.timestampMs }
    }

    suspend fun deleteOlderThan(cutoffMs: Long) = withContext(Dispatchers.IO) {
        for (root in discoverRoots()) {
            for (dirName in listOf(BatteryCalibration.CHARGE_DIR, BatteryCalibration.DISCHARGE_DIR)) {
                for (file in segmentFiles(File(root, dirName))) {
                    val start = fileStartMs(file) ?: continue
                    // Files whose *entire* span is before the cutoff can go.
                    if (start + MAX_SEGMENT_MS < cutoffMs) {
                        if (!file.delete()) {
                            Log.w(TAG, "deleteOlderThan: could not delete ${file.path}")
                        }
                    }
                }
            }
        }
    }

    // ── Core scanners ──────────────────────────────────────────────

    private fun loadChartPoints(startMs: Long, endMs: Long): List<BatteryChartPoint> {
        val rows = collectRows(startMs, endMs)
        return rows.map { row ->
            BatteryChartPoint(
                timestamp = row.timestampMs,
                capacity = row.capacity,
                currentMa = calibration.toMilliamps(row.currentRaw).toInt(),
                powerW = calibration.toWatts(row.rawPower),
                temperatureCelsius = row.tempTenthC / 10.0,
                isCharging = row.isCharging,
                packageName = row.packageName,
                isScreenOn = row.screenOn,
            )
        }
    }

    /**
     * Per-app "usage scenario" breakdown for the window. Pure aggregation is
     * delegated to [aggregateAppUsage]; this wrapper only does the file IO.
     */
    private fun loadAppAggregates(startMs: Long, endMs: Long): List<AppUsageAggregate> =
        aggregateAppUsage(collectRows(startMs, endMs)) { calibration.toWatts(it) }

    /**
     * Incremental parse cache keyed by segment file path. A segment's rows are
     * re-parsed only when the file's byte length changes since we last saw it.
     * The daemon only ever appends, and rotates to a new file on status flip /
     * 24 h — so at any moment exactly one segment per status is growing and all
     * older segments are immutable. Reusing cached rows for the unchanged
     * (closed) segments replaces the old "re-parse the entire 7-day window on
     * every 5 s poll, on two independent pollers" with "parse once per
     * file-change"; only the single open segment is re-parsed per tick.
     *
     * Shared by both the chart and per-app pollers, guarded by [cacheLock].
     * Entries for files the daemon deleted (clearHistory) or that aged out of
     * the window are dropped each [collectRows], so the map stays bounded by
     * live on-disk data (≤ the 7-day window; recording is opt-in).
     */
    private data class SegmentCache(val lengthBytes: Long, val rows: List<CsvRow>)
    private val cacheLock = Any()
    private val segmentCache = HashMap<String, SegmentCache>()

    private fun collectRows(startMs: Long, endMs: Long): List<CsvRow> {
        val rows = ArrayList<CsvRow>()
        synchronized(cacheLock) {
            val seen = HashSet<String>()
            for (root in discoverRoots()) {
                for (dirName in listOf(BatteryCalibration.CHARGE_DIR, BatteryCalibration.DISCHARGE_DIR)) {
                    val isCharging = calibration.isChargeSegment(dirName)
                    for (file in segmentFiles(File(root, dirName))) {
                        val fileStart = fileStartMs(file) ?: continue
                        // Skip files that closed before the window opens.
                        if (fileStart + MAX_SEGMENT_MS < startMs) continue
                        // Skip files that opened after the window closes.
                        if (fileStart > endMs) continue

                        val path = file.path
                        seen += path
                        // Reuse cached rows when the file hasn't grown/shrunk
                        // since last parse; otherwise (new, appended, or
                        // truncated) re-parse the whole segment and refresh the
                        // cache entry.
                        val len = file.length()
                        val cached = segmentCache[path]
                        val segRows = if (cached != null && cached.lengthBytes == len) {
                            cached.rows
                        } else {
                            parseAllRows(file, isCharging).also {
                                segmentCache[path] = SegmentCache(len, it)
                            }
                        }
                        for (r in segRows) {
                            if (r.timestampMs in startMs..endMs) rows += r
                        }
                    }
                }
            }
            // Evict cache entries for segments no longer on disk (clearHistory)
            // or aged out of the window.
            segmentCache.keys.retainAll(seen)
        }
        rows.sortBy { it.timestampMs }
        autoCalibrateIfNeeded(rows)
        return rows
    }

    /**
     * Fire-and-forget calibration on first observed discharge row. The
     * magnitude bucket is robust enough that one sample usually settles on
     * the correct multiplier; if a later sample disagrees we don't retry
     * (the [BatteryCalibration.isDetected] gate is one-way), but the user
     * can manually override. Runs inside the IO dispatcher already, so the
     * SharedPreferences write is cheap.
     */
    private fun autoCalibrateIfNeeded(rows: List<CsvRow>) {
        if (calibration.isDetected) return
        // Prefer the most recent discharge row — most representative of
        // current device behaviour, and rules out stale files from before
        // the user's last config change.
        // Screen-on rows first: a deep-idle sample's tiny |power| is more
        // likely to land in the wrong magnitude bucket.
        val source = rows.asReversed().firstOrNull { !it.isCharging && it.screenOn && it.rawPower != 0L }
            ?: rows.asReversed().firstOrNull { !it.isCharging && it.rawPower != 0L }
            ?: return
        val inferred = BatteryCalibration.infer(source.rawPower) ?: return
        calibration.set(inferred, detected = true)
        Log.i(TAG, 
            "autoCalibrate: value=$inferred rawPower=${source.rawPower} pkg=${source.packageName}"
        )
    }

    // ── Path discovery ─────────────────────────────────────────────

    /**
     * Probe both possible daemon data roots. Root-launched daemon writes
     * inside the app's private files dir; shell / Shizuku-launched daemon
     * writes under `/data/local/tmp/openmonitor`. Both are readable by the
     * app UID.
     */
    private fun discoverRoots(): List<File> {
        val result = mutableListOf<File>()
        val rootModeBattery = File(context.filesDir, "battery")
        if (rootModeBattery.isDirectory) result += rootModeBattery
        // BASIC-mode archive written by AppBatteryRecorder (app-owned).
        val appBattery = File(context.filesDir, AppBatteryRecorder.ROOT_DIR)
        if (appBattery.isDirectory) result += appBattery
        val shellModeBattery = File("/data/local/tmp/openmonitor/battery")
        if (shellModeBattery.isDirectory) result += shellModeBattery
        return result
    }

    private fun segmentFiles(dir: File): Sequence<File> {
        if (!dir.isDirectory) return emptySequence()
        val files = dir.listFiles() ?: return emptySequence()
        return files.asSequence().filter { it.isFile && it.name.endsWith(".csv") }
    }

    private fun fileStartMs(file: File): Long? =
        file.nameWithoutExtension.toLongOrNull()

    // ── Row parser ─────────────────────────────────────────────────

    /**
     * Parse every data row of a segment file — no window filter. Window
     * filtering happens in [collectRows]; keeping the cache window-independent
     * lets the same parsed segment serve any [startMs]/[endMs] as the
     * ViewModel's window slides.
     */
    private fun parseAllRows(file: File, isCharging: Boolean): List<CsvRow> {
        val out = ArrayList<CsvRow>()
        try {
            file.bufferedReader().use { reader ->
                var line = reader.readLine() ?: return out
                // Skip header if present (first real daemon row starts with a digit)
                if (line.startsWith("timestamp")) line = reader.readLine() ?: return out
                while (true) {
                    parseLine(line, isCharging)?.let { out += it }
                    line = reader.readLine() ?: break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "parseAllRows: ${file.path} failed: ${e.message}")
        }
        return out
    }

    private fun parseLine(line: String, isCharging: Boolean): CsvRow? {
        // 9 fields: ts,power,pkg,userId,capacity,isDisplayOn,temp,voltage,current
        val fields = line.split(',', limit = 9)
        if (fields.size != 9) return null
        return try {
            CsvRow(
                timestampMs = fields[0].toLong(),
                rawPower = fields[1].toLong(),
                packageName = fields[2],
                userId = fields[3].toInt(),
                capacity = fields[4].toInt(),
                screenOn = fields[5].toInt() != 0,
                tempTenthC = fields[6].toInt(),
                voltageUv = fields[7].toLong(),
                currentRaw = fields[8].toLong(),
                isCharging = isCharging,
            )
        } catch (_: NumberFormatException) {
            null
        }
    }

    // ── Inner types ────────────────────────────────────────────────

    /** One parsed CSV row. `raw*` fields are untouched sysfs data. */
    data class CsvRow(
        val timestampMs: Long,
        val rawPower: Long,
        val packageName: String,
        val userId: Int,
        val capacity: Int,
        val screenOn: Boolean,
        val tempTenthC: Int,
        val voltageUv: Long,
        val currentRaw: Long,
        val isCharging: Boolean,
    )

    private data class AppKey(val packageName: String, val userId: Int)

    /**
     * Accumulates one app's gated (screen-on + discharge) rows. Duration is the
     * capped sum of elapsed time between consecutive credited rows; power/temp
     * stats are averaged over the same gated rows so they stay consistent with
     * the duration window. Rows must be fed in ascending timestamp order
     * ([collectRows] sorts globally before aggregation).
     */
    private class AggregateAccum {
        var recordCount: Int = 0
            private set
        private var sumPowerW: Double = 0.0
        private var sumTempC: Double = 0.0
        var maxTempC: Double = Double.NEGATIVE_INFINITY
            private set
        var firstSeenMs: Long = Long.MAX_VALUE
            private set
        var lastSeenMs: Long = Long.MIN_VALUE
            private set
        /** Sum of capped inter-row elapsed time — the app's active usage time. */
        var durationMs: Long = 0L
            private set

        val avgPower: Double get() = if (recordCount == 0) 0.0 else sumPowerW / recordCount
        val avgTempC: Double get() = if (recordCount == 0) 0.0 else sumTempC / recordCount

        /** [dtMs] is the time this row is credited with (see [aggregateAppUsage]). */
        fun add(row: CsvRow, powerW: Double, dtMs: Long) {
            recordCount += 1
            sumPowerW += powerW
            val t = row.tempTenthC / 10.0
            sumTempC += t
            if (t > maxTempC) maxTempC = t
            if (row.timestampMs < firstSeenMs) firstSeenMs = row.timestampMs
            if (row.timestampMs > lastSeenMs) lastSeenMs = row.timestampMs
            durationMs += dtMs
        }
    }
}

/**
 * Per-app aggregate produced by [BatteryCsvDataSource]. Label and icon are
 * resolved later in the repository layer; this type is pure data.
 */
data class AppUsageAggregate(
    val packageName: String,
    val userId: Int,
    val avgPowerW: Double,
    val avgTemp: Double,
    val maxTemp: Double,
    val durationMs: Long,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
)
