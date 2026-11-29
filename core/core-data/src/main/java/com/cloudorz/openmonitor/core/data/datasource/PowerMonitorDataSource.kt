package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.os.Build
import android.os.OutcomeReceiver
import android.os.PowerMonitor
import android.os.PowerMonitorReadings
import android.os.health.SystemHealthManager
import androidx.annotation.RequiresApi
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.model.power.PowerRailReading
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Root-free per-rail / per-subsystem power from the on-device power monitors
 * (ODPM) via `SystemHealthManager` (API 35+). Replaces the daemon's
 * `/sys/bus/iio/.../energy_value` reads for a minutes-scale breakdown.
 *
 * Platform constraints (AOSP PowerStatsService): the hardware is re-read at
 * most every 30 s and each caller UID gets deliberate noise, so we poll no
 * faster than [MIN_PERIOD_MS] and only report averages between two distinct
 * snapshots. Devices without ODPM report no monitors → the flow emits an
 * empty list once and the UI hides the card.
 */
@Singleton
class PowerMonitorDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    fun observeRails(periodMs: Long = MIN_PERIOD_MS): Flow<List<PowerRailReading>> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            observeRailsApi35(periodMs.coerceAtLeast(MIN_PERIOD_MS))
        } else {
            flowOf(emptyList())
        }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun observeRailsApi35(periodMs: Long): Flow<List<PowerRailReading>> = flow {
        val shm = context.getSystemService(SystemHealthManager::class.java)
        val monitors = shm?.let { supportedMonitors(it) }.orEmpty()
        if (shm == null || monitors.isEmpty()) {
            emit(emptyList())
            return@flow
        }
        Log.i(TAG, "power monitors: ${monitors.size}")
        var previous: Map<String, PowerRailMath.Sample> = emptyMap()
        val latest = LinkedHashMap<String, PowerRailReading>()
        while (currentCoroutineContext().isActive) {
            val readings = readings(shm, monitors)
            if (readings != null) {
                val current = HashMap<String, PowerRailMath.Sample>(monitors.size)
                for (m in monitors) {
                    val sample = PowerRailMath.Sample(
                        energyMicroJoules = readings.getConsumedEnergy(m),
                        timestampMs = readings.getTimestampMillis(m),
                    )
                    current[m.name] = sample
                    val prev = previous[m.name] ?: continue
                    // Same cached hardware snapshot → keep the last average.
                    val avg = PowerRailMath.averageMilliwatts(prev, sample) ?: continue
                    latest[m.name] = PowerRailReading(
                        name = m.name,
                        isSubsystem = m.type == PowerMonitor.POWER_MONITOR_TYPE_CONSUMER,
                        avgMilliwatts = avg,
                        windowMs = sample.timestampMs - prev.timestampMs,
                    )
                }
                // Only advance the baseline for monitors whose snapshot moved,
                // so a cache hit doesn't collapse the next window to zero.
                previous = current.mapValues { (name, sample) ->
                    val prev = previous[name]
                    if (prev != null && sample.timestampMs <= prev.timestampMs) prev else sample
                }
                if (latest.isNotEmpty()) {
                    emit(latest.values.sortedByDescending { it.avgMilliwatts })
                }
            }
            delay(periodMs)
        }
    }.flowOn(Dispatchers.IO)

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private suspend fun supportedMonitors(shm: SystemHealthManager): List<PowerMonitor> =
        withTimeoutOrNull(CALL_TIMEOUT_MS) {
            suspendCancellableCoroutine<List<PowerMonitor>> { cont ->
                try {
                    shm.getSupportedPowerMonitors(DIRECT_EXECUTOR) { list ->
                        if (cont.isActive) cont.resume(list?.toList().orEmpty())
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "getSupportedPowerMonitors failed", e)
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        }.orEmpty()

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private suspend fun readings(
        shm: SystemHealthManager,
        monitors: List<PowerMonitor>,
    ): PowerMonitorReadings? = withTimeoutOrNull(CALL_TIMEOUT_MS) {
        suspendCancellableCoroutine<PowerMonitorReadings?> { cont ->
            try {
                shm.getPowerMonitorReadings(
                    monitors,
                    DIRECT_EXECUTOR,
                    object : OutcomeReceiver<PowerMonitorReadings, RuntimeException> {
                        override fun onResult(result: PowerMonitorReadings) {
                            if (cont.isActive) cont.resume(result)
                        }

                        override fun onError(error: RuntimeException) {
                            Log.d(TAG, "getPowerMonitorReadings error", error)
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            } catch (e: Exception) {
                Log.d(TAG, "getPowerMonitorReadings failed", e)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    companion object {
        private const val TAG = "OM-PowerMonitor"

        /** PowerStatsService caches readings for 30 s; polling faster is pointless. */
        const val MIN_PERIOD_MS = 30_000L
        private const val CALL_TIMEOUT_MS = 5_000L
        private val DIRECT_EXECUTOR = Executor { it.run() }
    }
}

/** Pure arithmetic for [PowerMonitorDataSource]; unit-tested on the JVM. */
object PowerRailMath {
    /** `PowerMonitorReadings.ENERGY_UNAVAILABLE`. */
    const val ENERGY_UNAVAILABLE = -1L

    data class Sample(val energyMicroJoules: Long, val timestampMs: Long)

    /**
     * Average power between two cumulative readings, in mW:
     * ΔµJ / Δms = (1e-6 J) / (1e-3 s) = 1e-3 W. Null when either side is
     * unavailable, the snapshot didn't advance, or the counter went backwards
     * (monitor reset).
     */
    fun averageMilliwatts(prev: Sample, cur: Sample): Double? {
        if (prev.energyMicroJoules <= ENERGY_UNAVAILABLE || cur.energyMicroJoules <= ENERGY_UNAVAILABLE) return null
        val dtMs = cur.timestampMs - prev.timestampMs
        if (dtMs <= 0L) return null
        val dE = cur.energyMicroJoules - prev.energyMicroJoules
        if (dE < 0L) return null
        return dE.toDouble() / dtMs.toDouble()
    }
}
