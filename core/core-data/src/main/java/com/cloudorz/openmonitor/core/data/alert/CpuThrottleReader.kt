package com.cloudorz.openmonitor.core.data.alert

import com.cloudorz.openmonitor.core.common.SysfsReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Detects CPU frequency capping: thermal-engine / perf HALs throttle by
 * lowering a policy's `scaling_max_freq` below its hardware
 * `cpuinfo_max_freq`. Both nodes are world-readable on stock kernels, so
 * this works in BASIC mode too; a direct read is tried first and
 * [SysfsReader] (shell / daemon) is the fallback.
 */
@Singleton
class CpuThrottleReader @Inject constructor(
    private val sysfsReader: SysfsReader,
) {
    /** policy index → cpuinfo_max_freq (kHz); immutable, read once. */
    @Volatile private var hardwareMax: Map<Int, Long>? = null
    /** Probe attempts that found no policy; stop retrying after a few. */
    @Volatile private var failedProbes = 0

    /**
     * Lowest `scaling_max_freq / cpuinfo_max_freq` across all policies, in
     * percent (100 = no policy capped). `null` when nothing could be read.
     */
    suspend fun minCapPercent(): Double? = withContext(Dispatchers.IO) {
        val hw = hardwareMax ?: run {
            if (failedProbes >= MAX_FAILED_PROBES) return@withContext null
            loadHardwareMax().also { if (it.isNotEmpty()) hardwareMax = it else failedProbes++ }
        }
        if (hw.isEmpty()) return@withContext null
        val caps = hw.mapNotNull { (policy, maxKhz) ->
            val scalingMax = readLong("$CPUFREQ_BASE/policy$policy/scaling_max_freq") ?: return@mapNotNull null
            scalingMax to maxKhz
        }
        CpuThrottleMath.minCapPercent(caps)
    }

    private suspend fun loadHardwareMax(): Map<Int, Long> {
        val result = LinkedHashMap<Int, Long>()
        for (policy in 0 until MAX_POLICIES) {
            val max = readLong("$CPUFREQ_BASE/policy$policy/cpuinfo_max_freq") ?: continue
            if (max > 0L) result[policy] = max
        }
        return result
    }

    private suspend fun readLong(path: String): Long? {
        val direct = try {
            File(path).takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()
        } catch (_: Exception) {
            null
        }
        return direct ?: sysfsReader.readLong(path)
    }

    private companion object {
        const val CPUFREQ_BASE = "/sys/devices/system/cpu/cpufreq"
        const val MAX_POLICIES = 10
        const val MAX_FAILED_PROBES = 3
    }
}

/** Pure arithmetic behind [CpuThrottleReader]; unit-tested on the JVM. */
object CpuThrottleMath {

    /**
     * Given `(scaling_max_freq, cpuinfo_max_freq)` pairs in kHz, returns the
     * lowest cap ratio in percent, clamped to 0..100. Pairs with a
     * non-positive value are skipped; `null` when none remain.
     */
    fun minCapPercent(caps: List<Pair<Long, Long>>): Double? = caps
        .filter { (scaling, hw) -> scaling > 0L && hw > 0L }
        .minOfOrNull { (scaling, hw) -> (scaling.toDouble() / hw.toDouble() * 100.0).coerceIn(0.0, 100.0) }
}
