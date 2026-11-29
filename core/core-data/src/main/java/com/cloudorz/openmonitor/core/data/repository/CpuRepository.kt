package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.CpuDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.cpu.CpuGlobalStatus
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * CPU status = static topology ([CpuDataSource.getStaticStatus]) merged
 * with live per-core load / freq / temp from [MonitorDataSource.snapshots].
 *
 * Pre-refactor, this repository polled [CpuDataSource.getGlobalStatus] which
 * itself double-read `/proc/stat` (a separate copy of what the Rust daemon
 * was already doing). That duplicate read fought Android 13+ SELinux, fell
 * back to shell, and logged 8×/sec. This rewrite keeps a single live source
 * of truth — the daemon snapshot — and projects the static half in once per
 * subscription.
 */
@Singleton
class CpuRepository @Inject constructor(
    private val cpuDataSource: CpuDataSource,
    private val monitorDataSource: MonitorDataSource,
) {
    /**
     * Reactive CPU status. Emits an initial snapshot with static topology
     * only (zero loads) while waiting for the first daemon frame, then one
     * update per daemon snapshot (~500 ms cadence).
     */
    fun observeCpuStatus(): Flow<CpuGlobalStatus> = flow {
        val static = cpuDataSource.getStaticStatus()
        emit(static)
        monitorDataSource.snapshots.collect { snap ->
            emit(mergeLive(static, snap))
        }
    }.distinctUntilChanged()

    suspend fun getCpuStatus(): CpuGlobalStatus {
        val static = cpuDataSource.getStaticStatus()
        val snap = monitorDataSource.latestSnapshot() ?: return static
        return mergeLive(static, snap)
    }

    private fun mergeLive(static: CpuGlobalStatus, snap: MonitorSnapshot): CpuGlobalStatus {
        val loads = snap.cpuCoreLoads.orEmpty()
        val freqs = snap.cpuCoreFreqs.orEmpty()
        val cores = static.cores.mapIndexed { i, core ->
            core.copy(
                loadPercent = loads.getOrElse(i) { 0.0 },
                // Snapshot reports current freq in MHz; `CpuCoreInfo` stores kHz.
                currentFreqKHz = freqs.getOrNull(i)?.toLong()?.times(1000L) ?: core.currentFreqKHz,
            )
        }
        return static.copy(
            cores = cores,
            totalLoadPercent = snap.cpuLoadPercent ?: 0.0,
            temperatureCelsius = snap.cpuTempCelsius ?: static.temperatureCelsius,
            isLoadEstimated = snap.cpuLoadEstimated,
            isLoadFrequencyRatio = snap.cpuLoadFromFreqRatio,
            thermalStatus = snap.thermalStatus,
            thermalHeadroom = snap.thermalHeadroom,
        )
    }
}
