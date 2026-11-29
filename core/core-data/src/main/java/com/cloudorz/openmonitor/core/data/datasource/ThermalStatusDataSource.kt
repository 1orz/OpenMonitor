package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.model.thermal.ThermalStatusInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalThrottleLevel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Root-free thermal state from `PowerManager`:
 *
 *  - [thermalStatus]: event-driven `addThermalStatusListener` (API 29 = minSdk),
 *    exposed as a hot [StateFlow] of THERMAL_STATUS_* codes.
 *  - [headroom]: `getThermalHeadroom(0)` (API 30+), rate-limited to one
 *    binder call per [HEADROOM_MIN_INTERVAL_MS] — the platform returns NaN
 *    when polled faster — with the last value cached.
 *  - [thresholds]: `getThermalHeadroomThresholds()` (API 35+).
 *
 * Works in every privilege mode; BASIC uses it in place of the thermal-zone
 * scan that SELinux blocks for untrusted_app on Android 10+.
 */
@Singleton
class ThermalStatusDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val powerManager: PowerManager? by lazy {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var lastHeadroom: Float? = null
    @Volatile private var lastHeadroomAtMs: Long = 0L
    @Volatile private var headroomUnsupported = false
    @Volatile private var cachedThresholds: Map<ThermalThrottleLevel, Float>? = null

    /**
     * Current THERMAL_STATUS_* code, or `null` when the listener couldn't be
     * registered. Hot while anyone collects (plus a 5 s grace).
     */
    val thermalStatus: StateFlow<Int?> = callbackFlow<Int?> {
        val pm = powerManager
        if (pm == null) {
            trySend(null)
            awaitClose { }
            return@callbackFlow
        }
        trySend(runCatching { pm.currentThermalStatus }.getOrNull())
        val listener = PowerManager.OnThermalStatusChangedListener { status -> trySend(status) }
        val registered = runCatching {
            pm.addThermalStatusListener(ContextCompat.getMainExecutor(context), listener)
        }.onFailure { Log.w(TAG, "addThermalStatusListener failed", it) }.isSuccess
        awaitClose {
            if (registered) runCatching { pm.removeThermalStatusListener(listener) }
        }
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /** One-shot `getCurrentThermalStatus()`; null when PowerManager is unavailable. */
    fun currentStatus(): Int? = try {
        powerManager?.currentThermalStatus
    } catch (_: Exception) {
        null
    }

    /**
     * Normalised thermal headroom (1.0 == SEVERE). `null` below API 30, when
     * unsupported, or when the platform returned NaN. Safe to call at any
     * cadence — real binder calls are throttled to ~1 Hz.
     */
    suspend fun headroom(): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (headroomUnsupported) return null
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeadroomAtMs < HEADROOM_MIN_INTERVAL_MS) return lastHeadroom
        lastHeadroomAtMs = now
        val raw = withContext(Dispatchers.IO) { readHeadroomApi30() }
        val mapped = sanitizeHeadroom(raw)
        // NaN = temporarily unavailable (first calls / too-fast polling):
        // keep showing the last good value rather than flicker to blank.
        if (mapped != null) lastHeadroom = mapped
        return lastHeadroom
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readHeadroomApi30(): Float? = try {
        powerManager?.getThermalHeadroom(0)
    } catch (e: Exception) {
        Log.d(TAG, "getThermalHeadroom failed; disabling", e)
        headroomUnsupported = true
        null
    }

    /**
     * Headroom at which each throttling level starts (API 35+). Cached after
     * the first successful read below API 36; from API 36 the platform may
     * change the map at runtime, so it is re-read each call there.
     */
    fun thresholds(): Map<ThermalThrottleLevel, Float> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return emptyMap()
        val cached = cachedThresholds
        if (cached != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return cached
        val read = readThresholdsApi35()
        cachedThresholds = read
        return read
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun readThresholdsApi35(): Map<ThermalThrottleLevel, Float> = try {
        val raw = powerManager?.thermalHeadroomThresholds ?: emptyMap()
        buildMap {
            for ((code, value) in raw) {
                val level = ThermalThrottleLevel.fromCode(code)
                val v = sanitizeHeadroom(value) ?: continue
                if (level != ThermalThrottleLevel.UNKNOWN) put(level, v)
            }
        }
    } catch (e: Exception) {
        Log.d(TAG, "getThermalHeadroomThresholds failed", e)
        emptyMap()
    }

    /**
     * Combined status + headroom stream, ticking headroom at [periodMs]
     * (clamped to the 1 Hz platform limit) and re-emitting immediately on a
     * status change.
     */
    fun observeInfo(periodMs: Long = 2_000L): Flow<ThermalStatusInfo> {
        val headroomTicker: Flow<Float?> =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                flowOf(null)
            } else {
                flow {
                    while (currentCoroutineContext().isActive) {
                        emit(headroom())
                        delay(periodMs.coerceAtLeast(HEADROOM_MIN_INTERVAL_MS))
                    }
                }
            }
        return combine(thermalStatus, headroomTicker) { status, headroom ->
            ThermalStatusInfo(
                level = ThermalThrottleLevel.fromCode(status),
                headroom = headroom,
                thresholds = thresholds(),
            )
        }.distinctUntilChanged()
    }

    companion object {
        private const val TAG = "OM-ThermalStatus"

        /** Platform guidance: no more than one getThermalHeadroom call per second. */
        const val HEADROOM_MIN_INTERVAL_MS = 1_000L

        /**
         * Maps the raw platform value to something displayable: NaN /
         * infinite / negative → null. Values above 1.0 are kept (the device is
         * already past SEVERE) but capped so a bogus HAL can't blow up charts.
         */
        fun sanitizeHeadroom(raw: Float?): Float? {
            if (raw == null || raw.isNaN() || raw.isInfinite() || raw < 0f) return null
            return raw.coerceAtMost(MAX_HEADROOM)
        }

        private const val MAX_HEADROOM = 2f
    }
}
