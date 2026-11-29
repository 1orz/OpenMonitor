package com.cloudorz.openmonitor.core.data.datasource

import android.app.ActivityManager
import android.content.Context
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.model.memory.MemoryInfo
import com.cloudorz.openmonitor.core.model.memory.SwapInfo
import com.cloudorz.openmonitor.core.model.memory.ZramStats
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MemoryDataSource @Inject constructor(
    private val sysfsReader: SysfsReader,
    @param:ApplicationContext private val context: Context,
) {
    suspend fun getMemoryInfo(): MemoryInfo = withContext(Dispatchers.IO) {
        val lines = sysfsReader.readLines("/proc/meminfo")
        // /proc/meminfo is world-readable on every Android we target, but
        // some hardened ROMs deny it to untrusted_app. Fall back to the
        // framework view (total + available only) so BASIC mode never shows
        // an all-zero memory card.
        if (lines.isEmpty()) return@withContext readFrameworkMemoryInfo()

        val map = mutableMapOf<String, Long>()
        for (line in lines) {
            val parts = line.split(":")
            if (parts.size == 2) {
                val key = parts[0].trim()
                val value = parts[1].trim().split("\\s+".toRegex())[0].toLongOrNull() ?: 0L
                map[key] = value
            }
        }

        MemoryInfo(
            totalKB = map["MemTotal"] ?: 0L,
            availableKB = map["MemAvailable"] ?: 0L,
            freeKB = map["MemFree"] ?: 0L,
            buffersKB = map["Buffers"] ?: 0L,
            cachedKB = map["Cached"] ?: 0L,
            swapTotalKB = map["SwapTotal"] ?: 0L,
            swapFreeKB = map["SwapFree"] ?: 0L,
            swapCachedKB = map["SwapCached"] ?: 0L
        )
    }

    private fun readFrameworkMemoryInfo(): MemoryInfo = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        MemoryInfo(
            totalKB = mi.totalMem / 1024L,
            availableKB = mi.availMem / 1024L,
        )
    } catch (_: Exception) {
        MemoryInfo()
    }

    suspend fun getZramStats(): ZramStats? = withContext(Dispatchers.IO) {
        val mmStat = sysfsReader.readString("/sys/block/zram0/mm_stat") ?: return@withContext null
        val parts = mmStat.trim().split("\\s+".toRegex())
        if (parts.size < 5) return@withContext null

        ZramStats(
            origDataSizeKB = (parts[0].toLongOrNull() ?: 0L) / 1024,
            comprDataSizeKB = (parts[1].toLongOrNull() ?: 0L) / 1024,
            memUsedKB = (parts[2].toLongOrNull() ?: 0L) / 1024,
            memLimitKB = (parts[3].toLongOrNull() ?: 0L) / 1024,
            memUsedMaxKB = (parts[4].toLongOrNull() ?: 0L) / 1024
        )
    }

    suspend fun getSwapInfo(): SwapInfo = withContext(Dispatchers.IO) {
        val memInfo = getMemoryInfo()
        val zram = getZramStats()
        SwapInfo(
            totalKB = memInfo.swapTotalKB,
            freeKB = memInfo.swapFreeKB,
            cachedKB = memInfo.swapCachedKB,
            zram = zram
        )
    }
}
