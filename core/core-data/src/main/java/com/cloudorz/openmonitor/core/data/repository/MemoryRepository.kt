package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.MemoryDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.memory.MemoryInfo
import com.cloudorz.openmonitor.core.model.memory.SwapInfo
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Memory + swap + zram all come from the daemon snapshot. The sampler reads
 * `/proc/meminfo` and `/sys/block/zram0/mm_stat` once per 500 ms tick and
 * publishes the full breakdown on the wire, so the app no longer opens either
 * file itself.
 *
 * [MemoryDataSource] is still injected as a cold-start fallback: if the
 * daemon hasn't produced a snapshot yet (first subscribe, or no root / shell
 * available), we seed the flow with a direct `/proc/meminfo` read so the UI
 * isn't stuck on a loading spinner.
 */
@Singleton
class MemoryRepository @Inject constructor(
    private val memoryDataSource: MemoryDataSource,
    private val monitorDataSource: MonitorDataSource,
) {
    fun observeMemoryInfo(): Flow<MemoryInfo> = flow {
        val seed = monitorDataSource.latestSnapshot()?.memoryDetail
            ?: memoryDataSource.getMemoryInfo()
        emit(seed)
        monitorDataSource.snapshots.collect { snap ->
            snap.memoryDetail?.let { emit(it) }
        }
    }.distinctUntilChanged()

    fun observeSwapInfo(): Flow<SwapInfo> = flow {
        val seed = monitorDataSource.latestSnapshot()?.let { buildSwapInfo(it) }
            ?: memoryDataSource.getSwapInfo()
        emit(seed)
        monitorDataSource.snapshots.collect { snap ->
            buildSwapInfo(snap)?.let { emit(it) }
        }
    }.distinctUntilChanged()

    suspend fun getMemoryInfo(): MemoryInfo =
        monitorDataSource.latestSnapshot()?.memoryDetail
            ?: memoryDataSource.getMemoryInfo()

    suspend fun getSwapInfo(): SwapInfo =
        monitorDataSource.latestSnapshot()?.let { buildSwapInfo(it) }
            ?: memoryDataSource.getSwapInfo()

    private fun buildSwapInfo(snap: MonitorSnapshot): SwapInfo? {
        val detail = snap.memoryDetail ?: return null
        return SwapInfo(
            totalKB = detail.swapTotalKB,
            freeKB = detail.swapFreeKB,
            cachedKB = detail.swapCachedKB,
            zram = snap.zramStats,
        )
    }
}
