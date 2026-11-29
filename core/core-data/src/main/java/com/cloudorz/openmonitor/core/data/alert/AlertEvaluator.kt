package com.cloudorz.openmonitor.core.data.alert

/**
 * Pure, stateful rule engine behind the thermal / battery alerts.
 *
 * Per rule it keeps a small latch so notifications don't spam:
 *
 *  - **debounce**: a rule must breach on [sustainSamples] consecutive
 *    samples before it fires (one-tick sensor spikes are ignored);
 *  - **hysteresis**: once fired, the rule stays disarmed until the reading
 *    has moved back past `threshold ∓ hysteresis` (see [AlertRuleType]);
 *  - **cooldown**: even when re-armed, a rule never fires twice within
 *    [AlertConfig.cooldownMs].
 *
 * Missing data (null reading) neither fires nor re-arms. A gated-off rule
 * (battery-low while charging / not gaming) counts as cleared.
 *
 * Not thread-safe; call from one coroutine.
 */
class AlertEvaluator(
    private val sustainSamples: Int = DEFAULT_SUSTAIN_SAMPLES,
) {
    private class RuleState {
        var armed = true
        var breachCount = 0
        var lastFiredMs: Long? = null
    }

    private val states = HashMap<AlertRuleType, RuleState>()

    /** Forget every latch (master switch turned off, service restarted, …). */
    fun reset() {
        states.clear()
    }

    /**
     * Feeds one [sample] through every active rule of [config]. [nowMs] must
     * be monotonic (e.g. `SystemClock.elapsedRealtime()`). Returns the rules
     * that fired on this sample, in [AlertRuleType] order.
     */
    fun evaluate(config: AlertConfig, sample: AlertSample, nowMs: Long): List<AlertEvent> {
        if (!config.enabled) {
            reset()
            return emptyList()
        }
        val fired = ArrayList<AlertEvent>(0)
        for (type in AlertRuleType.entries) {
            val rule = config.rule(type)
            if (!rule.enabled) {
                states.remove(type)
                continue
            }
            val state = states.getOrPut(type) { RuleState() }
            val threshold = type.clampThreshold(rule.threshold).toDouble()
            when (val r = reading(type, config, sample)) {
                Reading.Missing -> state.breachCount = 0
                Reading.Gated -> {
                    state.breachCount = 0
                    state.armed = true
                }
                is Reading.Value -> {
                    if (isBreached(type, r.value, threshold)) {
                        state.breachCount++
                        val cooledDown = state.lastFiredMs?.let { nowMs - it >= config.cooldownMs } ?: true
                        if (state.armed && state.breachCount >= sustainSamples && cooledDown) {
                            state.armed = false
                            state.lastFiredMs = nowMs
                            fired.add(AlertEvent(type, r.value, threshold))
                        }
                    } else {
                        state.breachCount = 0
                        if (isCleared(type, r.value, threshold)) state.armed = true
                    }
                }
            }
        }
        return fired
    }

    private sealed interface Reading {
        data object Missing : Reading
        /** Rule doesn't apply right now; treated as cleared. */
        data object Gated : Reading
        data class Value(val value: Double) : Reading
    }

    private fun reading(type: AlertRuleType, config: AlertConfig, s: AlertSample): Reading {
        val v: Double? = when (type) {
            AlertRuleType.BATTERY_TEMP -> s.batteryTempC?.takeIf { it in PLAUSIBLE_TEMP_RANGE }
            AlertRuleType.CPU_TEMP -> s.cpuTempC?.takeIf { it in PLAUSIBLE_TEMP_RANGE }
            AlertRuleType.CPU_THROTTLED -> s.cpuCapPercent?.takeIf { it > 0.0 }
            AlertRuleType.BATTERY_LOW -> {
                if (s.charging == true) return Reading.Gated
                if (config.batteryLowOnlyWhileGaming && !s.gaming) return Reading.Gated
                s.batteryLevel?.takeIf { it in 0..100 }?.toDouble()
            }
            AlertRuleType.THERMAL_STATUS -> s.thermalStatus?.takeIf { it >= 0 }?.toDouble()
            AlertRuleType.THERMAL_HEADROOM -> s.thermalHeadroom
                ?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0f }
                ?.let { it * 100.0 }
        }
        return if (v == null) Reading.Missing else Reading.Value(v)
    }

    companion object {
        const val DEFAULT_SUSTAIN_SAMPLES = 2

        /** Rejects sentinel / garbage sensor values (0 from a missing intent extra is still let through). */
        private val PLAUSIBLE_TEMP_RANGE = -40.0..200.0

        /**
         * True when [value] is past [threshold]. ABOVE rules fire at-or-above,
         * BELOW rules fire at-or-below — except the CPU cap rule, which fires
         * strictly below (a 100 % threshold means "any cap", and an uncapped
         * policy sits at exactly 100 %).
         */
        fun isBreached(type: AlertRuleType, value: Double, threshold: Double): Boolean = when {
            type == AlertRuleType.CPU_THROTTLED -> value < threshold - CAP_EPSILON
            type.direction == AlertDirection.ABOVE -> value >= threshold
            else -> value <= threshold
        }

        /** True when [value] has moved far enough back to re-arm a fired rule. */
        fun isCleared(type: AlertRuleType, value: Double, threshold: Double): Boolean = when {
            type == AlertRuleType.CPU_THROTTLED -> value >= threshold - CAP_EPSILON
            type.direction == AlertDirection.ABOVE -> value <= threshold - type.hysteresis
            else -> value >= threshold + type.hysteresis
        }

        /** Rounding slack for the kHz ratio (some kernels report max a few kHz off). */
        private const val CAP_EPSILON = 0.5
    }
}
