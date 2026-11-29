package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.FpsDataSource
import com.cloudorz.openmonitor.core.data.pollingFlow
import com.cloudorz.openmonitor.core.database.dao.FpsSessionDao
import com.cloudorz.openmonitor.core.database.entity.FpsFrameDataEntity
import com.cloudorz.openmonitor.core.database.entity.FpsSessionEntity
import com.cloudorz.openmonitor.core.database.entity.FpsSessionEventEntity
import com.cloudorz.openmonitor.core.database.entity.FpsThreadSampleEntity
import com.cloudorz.openmonitor.core.model.fps.FpsData
import com.cloudorz.openmonitor.core.model.fps.FpsFrameRecord
import com.cloudorz.openmonitor.core.model.fps.FpsThreadSample
import com.cloudorz.openmonitor.core.model.fps.FpsWatchSession
import com.cloudorz.openmonitor.core.model.fps.SessionEventCategory
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FpsRepository @Inject constructor(
    private val fpsDataSource: FpsDataSource,
    private val fpsSessionDao: FpsSessionDao
) {
    fun observeFps(
        intervalMs: Long = 1000L,
    ): Flow<FpsData?> = pollingFlow(intervalMs) {
        fpsDataSource.getDaemonFps()
    }

    suspend fun startSession(packageName: String, appName: String, mode: String = "", viewSize: String = ""): Long {
        return fpsSessionDao.insertSession(
            FpsSessionEntity(
                packageName = packageName,
                appName = appName,
                avgFps = 0.0,
                avgPowerW = 0.0,
                beginTime = System.currentTimeMillis(),
                durationSeconds = 0,
                mode = mode,
                packageVersion = "",
                sessionDesc = "",
                viewSize = viewSize
            )
        )
    }

    suspend fun recordFrame(sessionId: Long, fpsData: FpsData) {
        fpsSessionDao.insertFrameData(
            FpsFrameDataEntity(
                sessionId = sessionId,
                timestamp = System.currentTimeMillis(),
                fps = fpsData.fps,
                jankCount = fpsData.jankCount,
                bigJankCount = fpsData.bigJankCount,
                maxFrameTimeMs = fpsData.maxFrameTimeMs,
                avgFrameTimeMs = fpsData.avgFrameTimeMs,
                frameTimesJson = fpsData.frameTimesMs.joinToString(",")
            )
        )
    }

    suspend fun recordFrameRich(
        sessionId: Long,
        fpsData: FpsData,
        cpuLoad: Double,
        cpuTemp: Double,
        gpuLoad: Double,
        gpuTemp: Double,
        gpuFreqMhz: Int,
        batteryCapacity: Int,
        batteryCurrentMa: Int,
        batteryTemp: Double,
        powerW: Double,
        cpuCoreLoads: List<Double>,
        cpuCoreFreqs: List<Long>,
        packageName: String = "",
        ddrFreqMbps: Int = 0,
        memUsedMb: Int = 0,
        memTotalMb: Int = 0,
        cpuClusterCyclesPerSec: List<Long> = emptyList(),
        cycleSource: Int = 0,
    ) {
        fpsSessionDao.insertFrameData(
            FpsFrameDataEntity(
                sessionId = sessionId,
                timestamp = System.currentTimeMillis(),
                fps = fpsData.fps,
                jankCount = fpsData.jankCount,
                bigJankCount = fpsData.bigJankCount,
                maxFrameTimeMs = fpsData.maxFrameTimeMs,
                avgFrameTimeMs = fpsData.avgFrameTimeMs,
                frameTimesJson = fpsData.frameTimesMs.joinToString(","),
                cpuLoad = cpuLoad,
                cpuTemp = cpuTemp,
                gpuLoad = gpuLoad,
                gpuTemp = gpuTemp,
                gpuFreqMhz = gpuFreqMhz,
                batteryCapacity = batteryCapacity,
                batteryCurrentMa = batteryCurrentMa,
                batteryTemp = batteryTemp,
                powerW = powerW,
                // Locale.ROOT: a decimal comma would collide with the "," separator.
                cpuCoreLoadsJson = cpuCoreLoads.joinToString(",") { String.format(Locale.ROOT, "%.1f", it) },
                cpuCoreFreqsJson = cpuCoreFreqs.joinToString(","),
                packageName = packageName,
                ddrFreqMbps = ddrFreqMbps,
                memUsedMb = memUsedMb,
                memTotalMb = memTotalMb,
                cpuClusterCyclesJson = cpuClusterCyclesPerSec.joinToString(","),
                cycleSource = cycleSource,
            )
        )
    }

    suspend fun endSession(sessionId: Long, avgFps: Double, avgPowerW: Double, durationSeconds: Int) {
        fpsSessionDao.updateSession(sessionId, avgFps, avgPowerW, durationSeconds)
    }

    fun getAllSessions(): Flow<List<FpsWatchSession>> =
        fpsSessionDao.getAllSessions().map { entities ->
            entities.map { it.toModel() }
        }

    fun getSessionById(sessionId: Long): Flow<FpsWatchSession?> =
        fpsSessionDao.getSessionById(sessionId).map { it?.toModel() }

    fun getSessionFrames(sessionId: Long): Flow<List<FpsFrameRecord>> =
        fpsSessionDao.getFrameDataBySession(sessionId).map { entities ->
            entities.map { it.toRecord() }
        }

    suspend fun getSessionFramesOnce(sessionId: Long): List<FpsFrameRecord> =
        fpsSessionDao.getFrameDataBySessionOnce(sessionId).map { it.toRecord() }

    suspend fun updateSessionAppInfo(sessionId: Long, packageName: String, appName: String, packageVersion: String = "") =
        fpsSessionDao.updateSessionAppInfo(sessionId, packageName, appName, packageVersion)

    suspend fun deleteSession(sessionId: Long) = fpsSessionDao.deleteSession(sessionId)

    suspend fun renameSession(sessionId: Long, desc: String) =
        fpsSessionDao.updateSessionDesc(sessionId, desc)

    suspend fun deleteSessionsByIds(ids: List<Long>) =
        fpsSessionDao.deleteSessionsByIds(ids)

    suspend fun appendThreadSamples(sessionId: Long, samples: List<FpsThreadSample>) {
        if (samples.isEmpty()) return
        fpsSessionDao.insertThreadSamplesBatch(
            samples.map {
                FpsThreadSampleEntity(
                    sessionId = sessionId,
                    timestamp = it.timestamp,
                    tid = it.tid,
                    name = it.name,
                    cpuPctX10 = (it.cpuPct * 10.0).toInt(),
                )
            }
        )
    }

    suspend fun getThreadSamples(sessionId: Long): List<FpsThreadSample> =
        fpsSessionDao.getThreadSamplesBySession(sessionId).map {
            FpsThreadSample(
                timestamp = it.timestamp,
                tid = it.tid,
                name = it.name,
                cpuPct = it.cpuPctX10 / 10.0,
            )
        }

    suspend fun appendTimelineEvent(sessionId: Long, event: SessionTimelineEvent) {
        fpsSessionDao.insertSessionEvent(
            FpsSessionEventEntity(
                sessionId = sessionId,
                timestamp = event.timestamp,
                category = event.category.storageName,
                kind = event.kind,
                label = event.label,
                detail = event.detail,
            )
        )
    }

    fun getTimelineEvents(sessionId: Long): Flow<List<SessionTimelineEvent>> =
        fpsSessionDao.getSessionEvents(sessionId).map { entities ->
            entities.map { it.toTimelineEvent() }
        }

    private fun FpsSessionEventEntity.toTimelineEvent() = SessionTimelineEvent(
        timestamp = timestamp,
        category = SessionEventCategory.fromStorage(category),
        kind = kind,
        label = label,
        detail = detail,
    )

    private fun FpsSessionEntity.toModel() = FpsWatchSession(
        sessionId = sessionId.toString(),
        packageName = packageName,
        appName = appName,
        avgFps = avgFps,
        avgPowerW = avgPowerW,
        beginTime = beginTime,
        durationSeconds = durationSeconds.toLong(),
        mode = mode,
        packageVersion = packageVersion,
        sessionDesc = sessionDesc,
        viewSize = viewSize
    )

    private fun FpsFrameDataEntity.toRecord() = FpsFrameRecord(
        timestamp = timestamp,
        fps = fps,
        jankCount = jankCount,
        bigJankCount = bigJankCount,
        maxFrameTimeMs = maxFrameTimeMs,
        avgFrameTimeMs = avgFrameTimeMs,
        frameTimesMs = if (frameTimesJson.isNotEmpty()) {
            frameTimesJson.split(",").mapNotNull { it.trim().toIntOrNull() }
        } else emptyList(),
        cpuLoad = cpuLoad,
        cpuTemp = cpuTemp,
        gpuLoad = gpuLoad,
        gpuTemp = gpuTemp,
        gpuFreqMhz = gpuFreqMhz,
        batteryCapacity = batteryCapacity,
        batteryCurrentMa = batteryCurrentMa,
        batteryTemp = batteryTemp,
        powerW = powerW,
        cpuCoreLoads = if (cpuCoreLoadsJson.isNotEmpty()) {
            cpuCoreLoadsJson.split(",").mapNotNull { it.trim().toDoubleOrNull() }
        } else emptyList(),
        cpuCoreFreqsMhz = if (cpuCoreFreqsJson.isNotEmpty()) {
            cpuCoreFreqsJson.split(",").mapNotNull { it.trim().toLongOrNull() }
        } else emptyList(),
        packageName = packageName,
        ddrFreqMbps = ddrFreqMbps,
        memUsedMb = memUsedMb,
        memTotalMb = memTotalMb,
        cpuClusterCyclesPerSec = if (cpuClusterCyclesJson.isNotEmpty()) {
            cpuClusterCyclesJson.split(",").mapNotNull { it.trim().toLongOrNull() }
        } else emptyList(),
        cycleSource = cycleSource,
    )
}
