package com.cloudorz.openmonitor.core.data

import com.cloudorz.openmonitor.core.data.battery.BatteryCalibration
import com.cloudorz.openmonitor.core.data.battery.BatteryCsvDataSource
import com.cloudorz.openmonitor.core.data.timeline.SessionTimelineCsv
import com.cloudorz.openmonitor.core.database.dao.ChargeStatDao
import com.cloudorz.openmonitor.core.database.dao.FpsSessionDao
import com.cloudorz.openmonitor.core.database.dao.PowerStatDao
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

            // Build header
            val header = buildString {
                append("timestamp,FPS,JANK,BigJANK,Avg FrameTime(ms),Max FrameTime(ms)")
                append(",CPU(%),CPU(℃)")
                for (i in 0 until maxCores) append(",CPU${i}(%)")
                for (i in 0 until maxCores) append(",CPU${i}(MHz)")
                append(",GPU(%),GPU(℃),GPU(MHz)")
                append(",Battery(%),Battery(℃),Current(mA),Power(mW),DDR(Mbps),Mem Used(MB),Mem Total(MB)")
                for (i in 0 until maxClusters) append(",Cluster${i}(cycles/s)")
            }
            writer.appendLine(header)

            for (r in records) {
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
                }
                writer.appendLine(row)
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
}
