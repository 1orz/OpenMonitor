package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.GpuDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.gpu.GpuInfo
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Live GPU load / freq / temp come from the daemon snapshot. Static info
 * (vendor / model / GL-ES / Vulkan / hardware spec) is read once per
 * subscription via [GpuDataSource.getGpuInfo]; subsequent ticks reuse it
 * and only update the live fields.
 */
@Singleton
class GpuRepository @Inject constructor(
    private val gpuDataSource: GpuDataSource,
    private val monitorDataSource: MonitorDataSource,
) {
    fun observeGpuInfo(): Flow<GpuInfo> = flow {
        val static = gpuDataSource.getGpuInfo()
        emit(static)
        monitorDataSource.snapshots.collect { snap ->
            emit(mergeLive(static, snap))
        }
    }.distinctUntilChanged()

    suspend fun getGpuInfo(): GpuInfo {
        val static = gpuDataSource.getGpuInfo()
        val snap = monitorDataSource.latestSnapshot() ?: return static
        return mergeLive(static, snap)
    }

    private fun mergeLive(static: GpuInfo, snap: MonitorSnapshot): GpuInfo = static.copy(
        currentFreqMHz = snap.gpuFreqMhz?.toLong() ?: static.currentFreqMHz,
        loadPercent = snap.gpuLoadPercent ?: static.loadPercent,
        isLoadEstimated = snap.gpuLoadEstimated,
    )
}
