package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.health.SystemHealthManager
import androidx.annotation.RequiresApi
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * GPU load for BASIC mode (no daemon).
 *
 *  1. Android 16+ (API 36): `SystemHealthManager.getGpuHeadroom()` — device
 *     GPU capacity headroom 0..100, so load ≈ 100 − headroom. Polled no
 *     faster than `getGpuHeadroomMinIntervalMillis()`; an
 *     `UnsupportedOperationException` disables it for the process lifetime.
 *  2. Otherwise: vendor sysfs nodes that some kernels leave world-readable
 *     (kgsl `gpu_busy_percentage`, Mali `utilization`, MTK GED, Samsung
 *     `/sys/kernel/gpu/gpu_busy`). Probed once; the first readable path wins.
 *
 * Both are best-effort — consumers must mark the value as an estimate.
 */
@Singleton
class BasicGpuLoadEstimator @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    data class Estimate(val loadPercent: Double, val freqMhz: Int?)

    private val mutex = Mutex()

    @Volatile private var headroomDisabled = false
    private var lastHeadroomAtMs = 0L
    private var lastHeadroomLoad: Double? = null

    /** null = not probed, "" = nothing readable. */
    private var busyPath: String? = null
    private var freqPath: String? = null

    suspend fun estimate(): Estimate? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val freq = readFreqMhz()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && !headroomDisabled) {
                val load = readHeadroomLoadApi36()
                if (load != null) return@withContext Estimate(load, freq)
            }
            readSysfsLoad()?.let { Estimate(it, freq) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun readHeadroomLoadApi36(): Double? {
        val shm = context.getSystemService(SystemHealthManager::class.java) ?: run {
            headroomDisabled = true
            return null
        }
        return try {
            val minInterval = shm.gpuHeadroomMinIntervalMillis
            val now = SystemClock.elapsedRealtime()
            if (now - lastHeadroomAtMs < minInterval) return lastHeadroomLoad
            lastHeadroomAtMs = now
            val headroom = shm.getGpuHeadroom(null)
            // NaN = temporarily unavailable; keep the previous value.
            if (!headroom.isNaN()) {
                lastHeadroomLoad = (100.0 - headroom.toDouble()).coerceIn(0.0, 100.0)
            }
            lastHeadroomLoad
        } catch (_: UnsupportedOperationException) {
            Log.i(TAG, "GPU headroom unsupported on this device")
            headroomDisabled = true
            null
        } catch (e: Exception) {
            Log.d(TAG, "getGpuHeadroom failed", e)
            null
        }
    }

    private fun readSysfsLoad(): Double? {
        val path = busyPath ?: probe(BUSY_PATHS).also { busyPath = it }
        if (path.isEmpty()) return null
        val raw = readText(path) ?: return null
        return parseBusy(path, raw)
    }

    private fun readFreqMhz(): Int? {
        val path = freqPath ?: probe(FREQ_PATHS).also { freqPath = it }
        if (path.isEmpty()) return null
        val value = readText(path)?.trim()?.toLongOrNull() ?: return null
        // kgsl gpuclk is Hz; Samsung/Tensor gpu_clock is already MHz.
        return if (value > 100_000L) (value / 1_000_000L).toInt() else value.toInt()
    }

    private fun probe(candidates: List<String>): String {
        val hit = candidates.firstOrNull { readText(it) != null } ?: ""
        Log.i(TAG, "probe -> ${hit.ifEmpty { "none" }}")
        return hit
    }

    private fun readText(path: String): String? = try {
        val f = File(path)
        if (f.canRead()) f.readText().takeIf { it.isNotBlank() } else null
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "OM-BasicGpuLoad"

        private val BUSY_PATHS = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/kernel/gpu/gpu_busy",
            "/sys/class/misc/mali0/device/utilization",
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading",
        )

        private val FREQ_PATHS = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpuclk",
            "/sys/kernel/gpu/gpu_clock",
        )

        /**
         * Normalises the per-vendor busy formats to 0..100:
         * "42 %" / "42" (kgsl, Samsung), "busy block idle" (MTK GED hal).
         */
        fun parseBusy(path: String, raw: String): Double? {
            val first = raw.trim().replace("%", " ").split(Regex("\\s+")).firstOrNull()
            val v = first?.toDoubleOrNull() ?: return null
            if (path.endsWith("gpu_utilization") && v > 100.0) return null
            return v.coerceIn(0.0, 100.0)
        }
    }
}
