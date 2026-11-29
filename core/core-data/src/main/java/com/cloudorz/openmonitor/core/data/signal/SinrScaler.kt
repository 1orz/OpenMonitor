package com.cloudorz.openmonitor.core.data.signal

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import com.cloudorz.openmonitor.core.model.signal.Cell
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SINR unit normaliser with the Huawei/Honor compatibility branch from
 * CellularZ's `SlotInfo.A()`.
 *
 * Three-branch decision:
 *  - Huawei/Honor + SINR in [-20, 44]:  small-range path. Multiply by 10
 *    while [boostFlag] is on, otherwise keep raw. The flag latches off on
 *    first sighting of large-range data and persists across processes.
 *  - Huawei/Honor + SINR in [-200, 440]: large-range path. Drop boost.
 *  - Otherwise + API >= 30: multiply by 10. Older AOSP stack already
 *    reports dB×10 below API 30.
 *
 *  Sentinel filtering uses [SignalSentinel.SINR_SENTINELS]; if the result
 *  is null but the previous Cell.sinr was -10, restore -10 — historically
 *  -10 is treated as "no data displayed" rather than null.
 */
@Singleton
class SinrScaler @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var boostFlag: Boolean = prefs.getBoolean(boostKey, true)

    // Override hooks for unit tests — production reads `Build.MANUFACTURER`
    // and `Build.VERSION.SDK_INT` directly, but unit tests run on a desktop
    // JVM where Build's "not mocked" stub returns nulls. Tests poke these
    // setters to drive the OEM/SDK branches deterministically.
    internal var manufacturerOverride: String? = null
    internal var sdkIntOverride: Int? = null

    /**
     * Returns a copy of [cell] with `.sinr` updated according to the
     * three-branch decision tree. Pass null `rawSinr` to short-circuit and
     * return [cell] unchanged.
     */
    fun applySinr(rawSinr: Number?, cell: Cell): Cell {
        if (rawSinr == null) return cell
        val raw = rawSinr.toInt()
        val previous = cell.sinr
        val wasSentinel = previous != null && previous == -10

        val updatedSinr: Int? = when {
            isHuaweiBrand() -> when {
                raw in -20..44 -> {
                    val mul = if (boostFlag) 10 else 1
                    SignalSentinel.filter(raw * mul, SignalSentinel.SINR_SENTINELS)
                }
                raw in -200..440 -> {
                    val v = SignalSentinel.filter(raw, SignalSentinel.SINR_SENTINELS)
                    if (v != null && boostFlag) {
                        boostFlag = false
                        prefs.edit { putBoolean(boostKey, false) }
                    }
                    v
                }
                else -> previous
            }
            currentSdkInt() >= 30 ->
                SignalSentinel.filter(raw * 10, SignalSentinel.SINR_SENTINELS)
            else ->
                SignalSentinel.filter(raw, SignalSentinel.SINR_SENTINELS)
        }

        val finalSinr = if (updatedSinr == null && wasSentinel) -10 else updatedSinr
        return cell.copy(sinr = finalSinr)
    }

    /**
     * Public hook so the LTE collector can early-disable the boost when it
     * sees `level==4 && sinr<45`, etc. — replicates the OEM-specific
     * level-vs-sinr heuristic in `SlotInfo.f()`.
     */
    fun reArmBoost() {
        if (!boostFlag) {
            boostFlag = true
            prefs.edit { putBoolean(boostKey, true) }
        }
    }

    fun isBoostActive(): Boolean = boostFlag

    private fun isHuaweiBrand(): Boolean {
        val mfr = manufacturerOverride ?: Build.MANUFACTURER ?: return false
        return mfr.equals("HUAWEI", ignoreCase = true) ||
            mfr.equals("HONOR", ignoreCase = true)
    }

    private fun currentSdkInt(): Int = sdkIntOverride ?: Build.VERSION.SDK_INT

    companion object {
        private const val PREFS_NAME = "signal_sinr"
        private val boostKey = "KEY_PLUS_10__${Build.VERSION.SDK_INT}"
    }
}
