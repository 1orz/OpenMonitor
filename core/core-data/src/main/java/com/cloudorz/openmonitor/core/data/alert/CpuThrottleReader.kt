package com.cloudorz.openmonitor.core.data.alert

import android.os.SystemClock
import com.cloudorz.openmonitor.core.common.SysfsReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Detects CPU frequency capping: thermal-engine / perf HALs throttle by
 * lowering a policy's `scaling_max_freq` below its hardware
 * `cpuinfo_max_freq`. Both nodes are world-readable on stock kernels, so
 * this works in BASIC mode too. All reads go through [SysfsReader], which
 * reads directly in BASIC mode (caching denied paths) and via the shell /
 * daemon in privileged modes to avoid SELinux audit spam.
 */
@Singleton
class CpuThrottleReader @Inject constructor(
    private val sysfsReader: SysfsReader,
) {
    /** policy index → cpuinfo_max_freq (kHz); immutable, read once. */
    @Volatile private var hardwareMax: Map<Int, Long>? = null
    /**
     * [SystemClock.elapsedRealtime] of the last probe that found no policy;
     * re-probed at most every [PROBE_RETRY_MS] so a mode switch (e.g. the
     * daemon finishing startup, or BASIC → ROOT) is eventually picked up.
     */
    @Volatile private var lastFailedProbeAt = 0L

    /**
     * Lowest `scaling_max_freq / cpuinfo_max_freq` across all policies, in
     * percent (100 = no policy capped). `null` when nothing could be read.
     */
    suspend fun minCapPercent(): Double? = withContext(Dispatchers.IO) {
        val hw = hardwareMax ?: run {
            val now = SystemClock.elapsedRealtime()
            if (lastFailedProbeAt != 0L && now - lastFailedProbeAt < PROBE_RETRY_MS) {
                return@withContext null
            }
            loadHardwareMax().also {
                if (it.isNotEmpty()) hardwareMax = it else lastFailedProbeAt = now
            }
        }
        if (hw.isEmpty()) return@withContext null
        val caps = hw.mapNotNull { (policy, maxKhz) ->
            val scalingMax = sysfsReader.readLong("$CPUFREQ_BASE/policy$policy/scaling_max_freq") ?: return@mapNotNull null
            scalingMax to maxKhz
        }
        CpuThrottleMath.minCapPercent(caps)
    }

    private suspend fun loadHardwareMax(): Map<Int, Long> {
        val result = LinkedHashMap<Int, Long>()
        for (policy in 0 until MAX_POLICIES) {
            val max = sysfsReader.readLong("$CPUFREQ_BASE/policy$policy/cpuinfo_max_freq") ?: continue
            if (max > 0L) result[policy] = max
        }
        return result
    }

    private companion object {
        const val CPUFREQ_BASE = "/sys/devices/system/cpu/cpufreq"
        const val MAX_POLICIES = 10
        const val PROBE_RETRY_MS = 60_000L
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
