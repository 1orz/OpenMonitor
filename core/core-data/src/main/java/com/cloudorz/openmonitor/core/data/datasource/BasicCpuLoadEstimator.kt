package com.cloudorz.openmonitor.core.data.datasource

import android.os.SystemClock
import com.cloudorz.openmonitor.core.common.logging.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * CPU load estimate for BASIC mode, where `/proc/stat` is SELinux-denied to
 * untrusted_app (Android 8+).
 *
 * Preferred source: per-core cpuidle residency
 * (`/sys/devices/system/cpu/cpuN/cpuidle/stateK/time`, cumulative µs, world
 * readable on most kernels). Load ≈ 1 − Σ Δidle / Δwall between two ticks.
 * The probe runs once; if the nodes are unreadable or never advance, we fall
 * back to the cur/max DVFS frequency ratio — a noisy but honest "how hard is
 * this core being driven" proxy.
 *
 * Every result is an estimate and is labelled as such in the UI
 * ([com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot.cpuLoadEstimated]).
 */
@Singleton
class BasicCpuLoadEstimator @Inject constructor() {

    enum class Source { CPUIDLE, FREQ_RATIO, NONE }

    data class Estimate(
        val perCore: List<Double>,
        val total: Double,
        val source: Source,
    )

    private val mutex = Mutex()

    /** null = not probed yet. */
    private var cpuidleUsable: Boolean? = null
    /** Number of idle states per core (probed once). */
    private var idleStateCounts: IntArray = IntArray(0)
    private var prevIdleUs: LongArray? = null
    private var prevWallUs: Long = 0L
    /** Ticks where no core's idle counter moved — detects frozen nodes. */
    private var staticTicks = 0
    private val maxFreqKhz = HashMap<Int, Long>()

    /**
     * @param coreCount number of possible cores.
     * @param curFreqsMhz per-core current frequency (MHz); 0 = offline / unreadable.
     */
    suspend fun estimate(coreCount: Int, curFreqsMhz: List<Int>?): Estimate? =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                if (coreCount <= 0) return@withContext null
                if (cpuidleUsable == null) probe(coreCount)
                if (cpuidleUsable == true) {
                    estimateFromCpuidle(coreCount, curFreqsMhz)?.let { return@withContext it }
                }
                estimateFromFrequency(coreCount, curFreqsMhz)
            }
        }

    private fun probe(coreCount: Int) {
        val counts = IntArray(coreCount)
        var anyReadable = false
        for (cpu in 0 until coreCount) {
            var states = 0
            while (states < MAX_IDLE_STATES &&
                File("$CPU_BASE/cpu$cpu/cpuidle/state$states/time").canRead()
            ) {
                states++
            }
            counts[cpu] = states
            if (states > 0) anyReadable = true
        }
        idleStateCounts = counts
        cpuidleUsable = anyReadable
        Log.i(TAG, "cpuidle probe: usable=$anyReadable states=${counts.joinToString()}")
    }

    private fun estimateFromCpuidle(coreCount: Int, curFreqsMhz: List<Int>?): Estimate? {
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        val idle = LongArray(coreCount)
        for (cpu in 0 until coreCount) {
            var sum = 0L
            for (state in 0 until idleStateCounts.getOrElse(cpu) { 0 }) {
                sum += readLong("$CPU_BASE/cpu$cpu/cpuidle/state$state/time") ?: 0L
            }
            idle[cpu] = sum
        }
        val prev = prevIdleUs
        val wallUs = nowUs - prevWallUs
        prevIdleUs = idle
        prevWallUs = nowUs
        // First tick only primes the counters.
        if (prev == null || prev.size != coreCount) return null

        var moved = false
        val loads = ArrayList<Double>(coreCount)
        for (cpu in 0 until coreCount) {
            val online = curFreqsMhz?.getOrNull(cpu)?.let { it > 0 } ?: true
            val deltaIdle = idle[cpu] - prev[cpu]
            if (deltaIdle != 0L) moved = true
            val load = if (!online || idleStateCounts.getOrElse(cpu) { 0 } == 0) {
                0.0
            } else {
                CpuIdleLoadMath.loadPercent(deltaIdle, wallUs) ?: 0.0
            }
            loads.add(load)
        }
        if (!moved) {
            // Counters that never move are a kernel that stubs the nodes —
            // give it a few ticks (a fully loaded device legitimately reports
            // zero idle), then fall back for good.
            staticTicks++
            if (staticTicks >= STATIC_TICKS_BEFORE_FALLBACK) {
                Log.i(TAG, "cpuidle counters frozen; falling back to frequency ratio")
                cpuidleUsable = false
            }
        } else {
            staticTicks = 0
        }
        val total = CpuIdleLoadMath.averageOnline(loads, curFreqsMhz)
        return Estimate(perCore = loads, total = total, source = Source.CPUIDLE)
    }

    private fun estimateFromFrequency(coreCount: Int, curFreqsMhz: List<Int>?): Estimate? {
        if (curFreqsMhz.isNullOrEmpty()) return null
        val loads = ArrayList<Double>(coreCount)
        for (cpu in 0 until coreCount) {
            val curKhz = curFreqsMhz.getOrNull(cpu)?.toLong()?.times(1000L) ?: 0L
            val maxKhz = maxFreqKhz.getOrPut(cpu) {
                readLong("$CPU_BASE/cpu$cpu/cpufreq/cpuinfo_max_freq") ?: 0L
            }
            loads.add(CpuIdleLoadMath.frequencyRatioPercent(curKhz, maxKhz))
        }
        val total = CpuIdleLoadMath.averageOnline(loads, curFreqsMhz)
        return Estimate(perCore = loads, total = total, source = Source.FREQ_RATIO)
    }

    private fun readLong(path: String): Long? = try {
        File(path).readText().trim().toLongOrNull()
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "OM-BasicCpuLoad"
        private const val CPU_BASE = "/sys/devices/system/cpu"
        private const val MAX_IDLE_STATES = 10
        private const val STATIC_TICKS_BEFORE_FALLBACK = 5
    }
}

/** Pure arithmetic behind [BasicCpuLoadEstimator]; unit-tested on the JVM. */
object CpuIdleLoadMath {

    /**
     * Busy percentage of one core over a window: `100 × (1 − Δidle / Δwall)`,
     * clamped to 0..100. Returns null for an empty / negative window or a
     * counter that went backwards (wrap, hotplug reset).
     */
    fun loadPercent(deltaIdleUs: Long, deltaWallUs: Long): Double? {
        if (deltaWallUs <= 0L || deltaIdleUs < 0L) return null
        val idleFraction = deltaIdleUs.toDouble() / deltaWallUs.toDouble()
        return ((1.0 - idleFraction) * 100.0).coerceIn(0.0, 100.0)
    }

    /** cur/max frequency as a percentage, 0 when either side is unknown. */
    fun frequencyRatioPercent(curKhz: Long, maxKhz: Long): Double {
        if (curKhz <= 0L || maxKhz <= 0L) return 0.0
        return (curKhz.toDouble() / maxKhz.toDouble() * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * Mean load over online cores (freq > 0). When no frequency info is
     * available every core is treated as online.
     */
    fun averageOnline(loads: List<Double>, curFreqsMhz: List<Int>?): Double {
        val online = loads.filterIndexed { i, _ ->
            curFreqsMhz?.getOrNull(i)?.let { it > 0 } ?: true
        }
        return if (online.isEmpty()) 0.0 else online.average()
    }
}
