package com.cloudorz.openmonitor.core.data

import com.cloudorz.openmonitor.core.data.battery.BatteryCalibration
import com.cloudorz.openmonitor.core.data.battery.BatteryCsvDataSource
import com.cloudorz.openmonitor.core.data.timeline.SessionTimelineCsv
import com.cloudorz.openmonitor.core.database.dao.ChargeStatDao
import com.cloudorz.openmonitor.core.database.dao.FpsSessionDao
import com.cloudorz.openmonitor.core.database.dao.PowerStatDao
import com.cloudorz.openmonitor.core.data.fps.FpsMetricsSample
import com.cloudorz.openmonitor.core.data.fps.FpsSessionMetrics
import com.cloudorz.openmonitor.core.data.fps.FpsSessionMetricsResult
import com.cloudorz.openmonitor.core.model.battery.BatteryDisplayConfig
import com.cloudorz.openmonitor.core.model.fps.SessionEventCategory
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import java.io.OutputStream
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CsvExporter @Inject constructor(
    private val powerStatDao: PowerStatDao,
    private val chargeStatDao: ChargeStatDao,
    private val fpsSessionDao: FpsSessionDao,
    private val batteryCsvDataSource: BatteryCsvDataSource,
    private val batteryCalibration: BatteryCalibration,
) {
    suspend fun exportPowerSession(sessionId: Long, outputStream: OutputStream) {
        outputStream.bufferedWriter().use { writer ->
            writer.appendLine("timestamp,capacity,powerW,temperature,isCharging,isScreenOn")
            val records = powerStatDao.getRecordsBySessionOnce(sessionId)
            for (r in records) {
                writer.appendLine(
                    "${r.startTime},${r.capacity},${r.powerW},${r.temperature},${r.isCharging},${r.isScreenOn}"
                )
            }
        }
    }

    suspend fun exportChargeSession(sessionId: Long, outputStream: OutputStream) {
        outputStream.bufferedWriter().use { writer ->
            writer.appendLine("timestamp,capacity,currentMa,temperature,powerW")
            val records = chargeStatDao.getRecordsBySessionOnce(sessionId)
            for (r in records) {
                writer.appendLine(
                    "${r.timestamp},${r.capacity},${r.currentMa},${r.temperature},${r.powerW}"
                )
            }
        }
    }

    suspend fun exportBatteryRecords(startMs: Long, endMs: Long, outputStream: OutputStream) {
        outputStream.bufferedWriter().use { writer ->
            writer.appendLine(
                "timestamp,capacity,currentMa,voltageV,powerW,temperatureCelsius,isCharging,isScreenOn,packageName,userId"
            )
            val rows = batteryCsvDataSource.loadRowsOnce(startMs, endMs)
            for (r in rows) {
                val currentMa = batteryCalibration.toMilliamps(r.currentRaw)
                val powerW = batteryCalibration.toWatts(r.rawPower)
                val voltageV = r.voltageUv / 1_000_000.0
                val tempC = r.tempTenthC / 10.0
                writer.appendLine(
                    "${r.timestampMs},${r.capacity},$currentMa,$voltageV,$powerW,$tempC,${r.isCharging},${r.screenOn},${r.packageName},${r.userId}"
                )
            }
        }
    }

    suspend fun exportFpsThreadSamples(sessionId: Long, outputStream: OutputStream) {
        outputStream.bufferedWriter().use { writer ->
            writer.appendLine("timestamp,tid,name,cpuPct")
            val rows = fpsSessionDao.getThreadSamplesBySession(sessionId)
            for (r in rows) {
                val cpuPct = r.cpuPctX10 / 10.0
                val name = r.name.replace(',', ' ')
                writer.appendLine("${r.timestamp},${r.tid},$name,$cpuPct")
            }
        }
    }

    suspend fun exportFpsSession(sessionId: Long, outputStream: OutputStream) {
        outputStream.bufferedWriter().use { writer ->
            val records = fpsSessionDao.getFrameDataBySessionOnce(sessionId)
            // Determine max CPU core count for dynamic columns
            val maxCores = records.maxOfOrNull { r ->
                maxOf(
                    if (r.cpuCoreLoadsJson.isNotEmpty()) r.cpuCoreLoadsJson.split(",").size else 0,
                    if (r.cpuCoreFreqsJson.isNotEmpty()) r.cpuCoreFreqsJson.split(",").size else 0,
                )
            } ?: 0
            val maxClusters = records.maxOfOrNull { r ->
                if (r.cpuClusterCyclesJson.isNotEmpty()) r.cpuClusterCyclesJson.split(",").size else 0
            } ?: 0
            // Session metrics (PerfDog jank re-detected from the stored frames),
            // the same computation the session detail screen shows.
            val metrics = FpsSessionMetrics.compute(
                records.map { r ->
                    FpsMetricsSample(
                        timestampMs = r.timestamp,
                        fps = r.fps,
                        jankCount = r.jankCount,
                        bigJankCount = r.bigJankCount,
                        frameTimesMs = if (r.frameTimesJson.isNotEmpty()) {
                            r.frameTimesJson.split(",").mapNotNull { it.trim().toIntOrNull() }
                        } else emptyList(),
                        powerW = r.powerW * BatteryDisplayConfig.cellMultiplier,
                        packageName = r.packageName,
                    )
                },
            )

            // Build header
            val header = buildString {
                append("timestamp,FPS,JANK,BigJANK,Avg FrameTime(ms),Max FrameTime(ms)")
                append(",CPU(%),CPU(℃)")
                for (i in 0 until maxCores) append(",CPU${i}(%)")
                for (i in 0 until maxCores) append(",CPU${i}(MHz)")
                append(",GPU(%),GPU(℃),GPU(MHz)")
                append(",Battery(%),Battery(℃),Current(mA),Power(mW),DDR(Mbps),Mem Used(MB),Mem Total(MB)")
                for (i in 0 until maxClusters) append(",Cluster${i}(cycles/s)")
                // Appended last so existing column positions stay stable.
                append(",PerfDog JANK,PerfDog BigJANK")
            }
            writer.appendLine(header)

            for ((index, r) in records.withIndex()) {
                val coreLoads = if (r.cpuCoreLoadsJson.isNotEmpty()) {
                    r.cpuCoreLoadsJson.split(",").map { it.trim() }
                } else emptyList()
                val coreFreqs = if (r.cpuCoreFreqsJson.isNotEmpty()) {
                    r.cpuCoreFreqsJson.split(",").map { it.trim() }
                } else emptyList()
                val clusterCycles = if (r.cpuClusterCyclesJson.isNotEmpty()) {
                    r.cpuClusterCyclesJson.split(",").map { it.trim() }
                } else emptyList()

                val row = buildString {
                    append("${r.timestamp},${r.fps},${r.jankCount},${r.bigJankCount},${String.format(Locale.ROOT, "%.1f", r.avgFrameTimeMs)},${r.maxFrameTimeMs}")
                    append(",${r.cpuLoad},${r.cpuTemp}")
                    for (i in 0 until maxCores) append(",${coreLoads.getOrElse(i) { "0" }}")
                    for (i in 0 until maxCores) append(",${coreFreqs.getOrElse(i) { "0" }}")
                    append(",${r.gpuLoad},${r.gpuTemp},${r.gpuFreqMhz}")
                    append(",${r.batteryCapacity},${r.batteryTemp},${r.batteryCurrentMa},${(r.powerW * 1000).toInt()},${r.ddrFreqMbps},${r.memUsedMb},${r.memTotalMb}")
                    for (i in 0 until maxClusters) append(",${clusterCycles.getOrElse(i) { "0" }}")
                    append(",${metrics.windowJank.getOrElse(index) { 0 }},${metrics.windowBigJank.getOrElse(index) { 0 }}")
                }
                writer.appendLine(row)
            }

            if (records.isNotEmpty()) {
                // Session summary after one blank line, as "metric,value" pairs.
                writer.appendLine()
                for ((key, value) in fpsSummaryRows(metrics)) writer.appendLine("$key,$value")
            }
            // Session timeline (cellular / thermal / charger / refresh-rate
            // events) as a separate section below the frame rows.
            val events = fpsSessionDao.getSessionEventsOnce(sessionId).map {
                SessionTimelineEvent(
                    timestamp = it.timestamp,
                    category = SessionEventCategory.fromStorage(it.category),
                    kind = it.kind,
                    label = it.label,
                    detail = it.detail,
                )
            }
            val sessionStart = records.firstOrNull()?.timestamp ?: events.firstOrNull()?.timestamp ?: 0L
            SessionTimelineCsv.appendSection(writer, events, sessionStart)
        }
    }

    private fun fpsSummaryRows(m: FpsSessionMetricsResult): List<Pair<String, String>> {
        fun f(v: Double, digits: Int = 2) = String.format(Locale.ROOT, "%.${digits}f", v)
        return listOf(
            "Summary" to "Value",
            "Avg FPS" to f(m.avgFps),
            "Min FPS" to f(m.minFps),
            "Max FPS" to f(m.maxFps),
            "1% Low FPS" to f(m.onePercentLowFps),
            "5% Low FPS" to f(m.fivePercentLowFps),
            "Low FPS basis" to if (m.lowFromFrames) "frame time" else "window",
            "FPS StdDev" to f(m.stdDev),
            "Target FPS" to m.targetFps.toString(),
            "Smooth threshold (FPS)" to f(m.smoothThresholdFps, 1),
            "Smoothness(%)" to f(m.smoothness),
            "Frames analysed" to m.frameCount.toString(),
            "Jank source" to m.jankSource.name,
            "Jank (incl. BigJank)" to m.jankCount.toString(),
            "BigJank" to m.bigJankCount.toString(),
            "Jank/10min" to f(m.jankPer10Min),
            "BigJank/10min" to f(m.bigJankPer10Min),
            "Jank/h" to f(m.jankPerHour),
            "BigJank/h" to f(m.bigJankPerHour),
            "Stutter(%)" to (m.stutterPct?.let { f(it, 3) } ?: ""),
            "Avg Power(W)" to f(m.avgPowerW, 3),
            "FPS/W" to (m.fpsPerWatt?.let { f(it) } ?: ""),
        )
    }
}
