package com.cloudorz.openmonitor.core.data.battery

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Unit + sign multiplier applied to the daemon's raw CSV power / current
 * fields to get Linux-signed Watts / microamps.
 *
 * BatteryRecorder-style design (see [Itosang/BatteryRecorder] `calibrationValue`):
 * the daemon persists raw `/sys/class/power_supply/battery/{voltage_now,
 * current_now}` readings without OEM-specific interpretation, and the app
 * layer multiplies by this signed Long to normalise.
 *
 * Examples:
 *
 *  | Kernel semantics                          | Expected value |
 *  |-------------------------------------------|----------------|
 *  | Linux-standard µA, discharge negative     | `1`            |
 *  | OPPO / ColorOS mA, discharge positive     | `-1_000`       |
 *  | mV × mA fuel gauge, discharge positive    | `-1_000_000`   |
 *
 *  `powerW = rawPower * value / 1e12`
 *  `currentMicroamps = rawCurrent * value`
 */
@Singleton
class BatteryCalibration @Inject constructor(
    @ApplicationContext context: Context,
) {
    data class Snapshot(val value: Long, val isDetected: Boolean)

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state: MutableStateFlow<Snapshot> = MutableStateFlow(readSnapshot())

    /**
     * Reactive view of the current calibration. Emits whenever the value
     * changes via [set] or [resetForReDetection], so the settings dialog
     * reflects state updates immediately.
     */
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    /** Current calibration multiplier. `1` until auto-detected or manually set. */
    val value: Long
        get() = _state.value.value

    /** Whether a calibration has been successfully auto-detected. */
    val isDetected: Boolean
        get() = _state.value.isDetected

    fun set(value: Long, detected: Boolean) {
        prefs.edit {
            putLong(KEY_CALIBRATION, value)
            putBoolean(KEY_DETECTED, detected)
        }
        _state.value = Snapshot(value, detected)
    }

    /**
     * One-shot auto-detect driven by a single voltage × current raw
     * product. Identical to the CSV reader's [BatteryCsvDataSource
     * .autoCalibrateIfNeeded] but usable from the live snapshot path,
     * so users who never enable recording still get sane milliamp
     * readings on mA-reporting kernels. No-op once [isDetected].
     */
    fun autoDetectIfNeeded(rawPower: Long) {
        if (isDetected) return
        val inferred = infer(rawPower) ?: return
        set(inferred, detected = true)
    }

    /**
     * Reset the calibration back to the default and clear the detected
     * flag so [BatteryCsvDataSource] re-runs the magnitude-bucket
     * inference on the next discharge sample.
     */
    fun resetForReDetection() {
        set(DEFAULT_VALUE, detected = false)
    }

    private fun readSnapshot(): Snapshot = Snapshot(
        value = prefs.getLong(KEY_CALIBRATION, DEFAULT_VALUE),
        isDetected = prefs.getBoolean(KEY_DETECTED, false),
    )

    /**
     * Convert a raw `V_uV × I_raw` product to watts, applying calibration.
     * Negative result on discharge when calibration yields Linux-signed pW.
     */
    fun toWatts(rawPower: Long): Double =
        rawPower.toDouble() * value.toDouble() / PICO_WATTS_PER_WATT

    /**
     * Convert a raw `current_now` reading to milliamps, applying the unit +
     * sign fix. `abs` is *not* applied — callers that want "discharge
     * positive" display should do that at the view layer.
     */
    fun toMilliamps(rawCurrent: Long): Long =
        rawCurrent * value / MICROAMPS_PER_MILLIAMP

    /**
     * Convenience: derive isCharging from the segment directory name.
     * Exposed here so every call site doesn't re-implement the same compare.
     */
    fun isChargeSegment(dirName: String): Boolean = dirName == CHARGE_DIR

    companion object {
        const val CHARGE_DIR = "charge"
        const val DISCHARGE_DIR = "discharge"

        private const val PREFS_NAME = "battery_calibration"
        private const val KEY_CALIBRATION = "value"
        private const val KEY_DETECTED = "detected"

        /** Default multiplier — `1` maps Linux-standard µA×µV/1e12 straight to W. */
        const val DEFAULT_VALUE: Long = 1L

        private const val PICO_WATTS_PER_WATT: Double = 1_000_000_000_000.0
        private const val MICROAMPS_PER_MILLIAMP: Long = 1_000L

        /**
         * BatteryRecorder-style magnitude-bucket inference. Starting from
         * `-1` (if raw is positive ⇒ flip sign to put discharge negative) or
         * `+1` (already negative), multiply by 1000 until the absolute raw
         * power crosses [MIN_DISCHARGE_RAW_POWER]. That threshold is the
         * magnitude where `rawPower × calibration` lands in the
         * picowatt-per-watt regime we need to divide by `1e12` to reach
         * plausible watts (typically a few W during discharge).
         */
        private const val MIN_DISCHARGE_RAW_POWER: Long = 40_000_000_000L // 4e10
        private const val SCALE_STEP: Long = 1_000L
        private const val MAX_SCALE_ITERATIONS: Int = 6

        /**
         * Infer a calibration multiplier from a single discharge-state
         * `voltage_raw * current_raw` sample. Returns `null` if [rawPower]
         * is `0` (deep sleep, no information to infer from).
         */
        fun infer(rawPower: Long): Long? {
            if (rawPower == 0L) return null
            var candidate = if (rawPower > 0L) -1L else 1L
            var absPower = abs(rawPower)
            var iter = 0
            while (absPower < MIN_DISCHARGE_RAW_POWER && iter < MAX_SCALE_ITERATIONS) {
                absPower *= SCALE_STEP
                candidate *= SCALE_STEP
                iter++
            }
            return candidate
        }
    }
}
