package com.cloudorz.openmonitor.core.data.datasource

import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.common.CpuNativeInfo
import com.cloudorz.openmonitor.core.common.SysfsReader
import com.cloudorz.openmonitor.core.data.util.MidrDecoder
import com.cloudorz.openmonitor.core.model.cpu.CpuCacheInfo
import com.cloudorz.openmonitor.core.model.cpu.CpuClusterStatus
import com.cloudorz.openmonitor.core.model.cpu.CpuCoreInfo
import com.cloudorz.openmonitor.core.model.cpu.CpuGlobalStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Static CPU topology + hardware-info helpers.
 *
 * CPU load / live per-core frequencies / temperature used to come from a
 * duplicate `/proc/stat` read here; that reader was fighting Android 13+
 * SELinux policy (app uid denied), falling back to shell, and logging
 * ~8×/sec. The daemon already samples `/proc/stat` at 500 ms and pushes
 * per-core loads + freqs + temp via `MonitorDataSource.snapshots`, so this
 * class now produces only the **static** half of [CpuGlobalStatus].
 * [com.cloudorz.openmonitor.core.data.repository.CpuRepository] merges the
 * two.
 */
@Singleton
class CpuDataSource @Inject constructor(
    private val sysfsReader: SysfsReader,
    private val cpuNativeInfo: CpuNativeInfo,
    private val socDatabase: SocDatabase,
) {
    private val cpuBasePath = "/sys/devices/system/cpu"

    suspend fun getCpuCoreCount(): Int = withContext(Dispatchers.IO) {
        sysfsReader.readString("$cpuBasePath/possible")
            ?.let { possible ->
                val parts = possible.trim().split("-")
                if (parts.size == 2) parts[1].toIntOrNull()?.plus(1) ?: Runtime.getRuntime().availableProcessors()
                else Runtime.getRuntime().availableProcessors()
            } ?: Runtime.getRuntime().availableProcessors()
    }

    suspend fun getCoreInfo(coreIndex: Int): CpuCoreInfo = withContext(Dispatchers.IO) {
        val basePath = "$cpuBasePath/cpu$coreIndex/cpufreq"
        val isOnline = sysfsReader.readInt("$cpuBasePath/cpu$coreIndex/online") != 0 || coreIndex == 0
        CpuCoreInfo(
            coreIndex = coreIndex,
            // Live frequency comes from the daemon snapshot (see
            // CpuRepository). This call still reads scaling_cur_freq so
            // one-shot uses (device info page, exports) that don't merge
            // the snapshot still see a reasonable current-freq.
            currentFreqKHz = if (isOnline) sysfsReader.readLong("$basePath/scaling_cur_freq") ?: 0L else 0L,
            minFreqKHz = sysfsReader.readLong("$basePath/cpuinfo_min_freq") ?: 0L,
            maxFreqKHz = sysfsReader.readLong("$basePath/cpuinfo_max_freq") ?: 0L,
            isOnline = isOnline
        )
    }

    suspend fun getClusterStatus(policyIndex: Int): CpuClusterStatus? = withContext(Dispatchers.IO) {
        val basePath = "$cpuBasePath/cpufreq/policy$policyIndex"
        val governor = sysfsReader.readString("$basePath/scaling_governor") ?: return@withContext null

        // Parse related_cpus or affected_cpus to get core indices for this cluster
        val coreIndices = parseCpuRange(
            sysfsReader.readString("$basePath/related_cpus")
                ?: sysfsReader.readString("$basePath/affected_cpus")
                ?: ""
        )

        // Use cpuinfo_{min,max}_freq (immutable hardware bounds) rather than
        // scaling_{min,max}_freq, which thermal-engine / perfmgr / vendor power
        // policies can clamp at runtime — the float window header was reading
        // a throttled cap and showing values lower than the SoC spec.
        CpuClusterStatus(
            clusterIndex = policyIndex,
            minFreqKHz = sysfsReader.readLong("$basePath/cpuinfo_min_freq") ?: 0L,
            maxFreqKHz = sysfsReader.readLong("$basePath/cpuinfo_max_freq") ?: 0L,
            governor = governor,
            availableGovernors = sysfsReader.readString("$basePath/scaling_available_governors")
                ?.split(" ")?.filter { it.isNotBlank() } ?: emptyList(),
            availableFrequenciesKHz = sysfsReader.readString("$basePath/scaling_available_frequencies")
                ?.split(" ")?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList(),
            coreIndices = coreIndices,
        )
    }

    /** Parse "0 1 2 3" or "0-5" style CPU list into int list. */
    private fun parseCpuRange(raw: String): List<Int> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        // Split only on whitespace; each token is either a single index ("3")
        // or a hyphenated range ("0-5"), so expand ranges in the same pass.
        for (token in trimmed.split("\\s+".toRegex())) {
            if (token.isBlank()) continue
            if (token.contains('-')) {
                val bounds = token.split("-")
                val start = bounds.getOrNull(0)?.trim()?.toIntOrNull()
                val end = bounds.getOrNull(1)?.trim()?.toIntOrNull()
                if (start != null && end != null) {
                    result.addAll(start..end)
                }
            } else {
                token.toIntOrNull()?.let { result.add(it) }
            }
        }
        return result.distinct().sorted()
    }

    suspend fun getCpuName(): String = withContext(Dispatchers.IO) {
        // Prefer native cpuinfo library for accurate SoC name
        cpuNativeInfo.getCpuName()?.let { return@withContext it }

        // Fallback to /proc/cpuinfo parsing
        val cpuInfo = sysfsReader.readLines("/proc/cpuinfo")
        if (cpuInfo.isEmpty()) return@withContext "Unknown"
        cpuInfo.firstOrNull { it.startsWith("Hardware") }
            ?.substringAfter(":")?.trim()
            ?: cpuInfo.firstOrNull { it.startsWith("model name") }
                ?.substringAfter(":")?.trim()
            ?: "Unknown"
    }

    fun getCacheInfo(): CpuCacheInfo {
        if (!cpuNativeInfo.isAvailable) return CpuCacheInfo()
        return CpuCacheInfo(
            l1dCacheSizes = cpuNativeInfo.getL1dCacheSizes()?.toList() ?: emptyList(),
            l1iCacheSizes = cpuNativeInfo.getL1iCacheSizes()?.toList() ?: emptyList(),
            l2CacheSizes = cpuNativeInfo.getL2CacheSizes()?.toList() ?: emptyList(),
            l3CacheSizes = cpuNativeInfo.getL3CacheSizes()?.toList() ?: emptyList(),
        )
    }

    fun getArmNeon(): Boolean? = cpuNativeInfo.hasArmNeon()

    private suspend fun readRawCpuInfo(): String = withContext(Dispatchers.IO) {
        try {
            File("/proc/cpuinfo").readText()
        } catch (_: Exception) {
            ""
        }
    }

    private fun getMidrFullMap(cpuInfoContent: String): Map<Int, MidrDecoder.CoreMidrInfo> {
        return try {
            MidrDecoder.parseProcCpuInfoFull(cpuInfoContent)
        } catch (e: Exception) {
            Log.d("OM-CpuDataSource", "MIDR parse failed", e)
            emptyMap()
        }
    }

    private fun parseCpuFeatures(cpuInfoContent: String): List<String> {
        val line = cpuInfoContent.lineSequence().firstOrNull { it.startsWith("Features") }
            ?: return emptyList()
        return line.substringAfter(":").trim().split("\\s+".toRegex())
    }

    suspend fun getCpuFeatures(): List<String> = withContext(Dispatchers.IO) {
        try {
            parseCpuFeatures(File("/proc/cpuinfo").readText())
        } catch (e: Exception) {
            Log.d("OM-CpuDataSource", "CPU features parse failed", e)
            emptyList()
        }
    }

    /**
     * Static half of [CpuGlobalStatus]: core topology, cluster governors,
     * SoC identity, cache layout, MIDR-derived microarch names — none of
     * which change at runtime. Live fields (`totalLoadPercent`,
     * `cores[].loadPercent`, `cores[].currentFreqKHz`,
     * `temperatureCelsius`) are left at their defaults; the repository
     * layer fills them in from the daemon snapshot.
     */
    suspend fun getStaticStatus(): CpuGlobalStatus {
        val coreCount = getCpuCoreCount()
        val rawCpuInfo = readRawCpuInfo()
        val midrFullMap = getMidrFullMap(rawCpuInfo)
        val cores = (0 until coreCount).map { i ->
            val midrInfo = midrFullMap[i]
            getCoreInfo(i).copy(
                microarchName = midrInfo?.microarchName,
                vendorName = midrInfo?.vendorName,
            )
        }

        val clusterIndices = mutableListOf<Int>()
        for (i in 0..7) {
            if (sysfsReader.readString("$cpuBasePath/cpufreq/policy$i/scaling_governor") != null) {
                clusterIndices.add(i)
            }
        }
        val clusters = clusterIndices.mapNotNull { getClusterStatus(it) }

        val socInfo = socDatabase.getSocInfo()

        return CpuGlobalStatus(
            cpuName = if (socInfo.hasData) socInfo.name else getCpuName(),
            uptimeSeconds = getUptime(),
            cores = cores,
            clusters = clusters,
            cacheInfo = getCacheInfo(),
            hasArmNeon = getArmNeon(),
            socInfo = socInfo,
            cpuFeatures = parseCpuFeatures(rawCpuInfo),
            rawCpuInfo = rawCpuInfo,
        )
    }

    private suspend fun getUptime(): Long = withContext(Dispatchers.IO) {
        sysfsReader.readString("/proc/uptime")
            ?.split(" ")?.firstOrNull()?.toDoubleOrNull()?.toLong() ?: 0L
    }
}
