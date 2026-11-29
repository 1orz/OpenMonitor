package com.cloudorz.openmonitor.core.data.alert

/**
 * Which way a reading has to move to breach its threshold.
 *
 * [hysteresis] is the distance back past the threshold a reading must
 * travel before a fired rule re-arms, so a value hovering on the line
 * can't re-trigger on every sample.
 */
enum class AlertDirection { ABOVE, BELOW }

/**
 * User-configurable alert rules. The threshold unit depends on the rule:
 *
 *  - [BATTERY_TEMP] / [CPU_TEMP]: °C, fires at or above.
 *  - [CPU_THROTTLED]: percent of `cpuinfo_max_freq`; fires when any policy's
 *    `scaling_max_freq` is capped below it (100 = any cap at all).
 *  - [BATTERY_LOW]: percent charge, fires at or below (not while charging;
 *    optionally only while a game is in the foreground).
 *  - [THERMAL_STATUS]: `PowerManager.THERMAL_STATUS_*` code, fires at or above.
 *  - [THERMAL_HEADROOM]: `getThermalHeadroom()` × 100, fires at or above
 *    (100 = the platform forecasts SEVERE throttling).
 */
enum class AlertRuleType(
    val direction: AlertDirection,
    val defaultEnabled: Boolean,
    val defaultThreshold: Float,
    val minThreshold: Float,
    val maxThreshold: Float,
    val step: Float,
    val hysteresis: Float,
) {
    BATTERY_TEMP(AlertDirection.ABOVE, true, 45f, 35f, 60f, 1f, 2f),
    CPU_TEMP(AlertDirection.ABOVE, false, 85f, 50f, 110f, 1f, 3f),
    CPU_THROTTLED(AlertDirection.BELOW, false, 100f, 50f, 100f, 5f, 0f),
    BATTERY_LOW(AlertDirection.BELOW, false, 20f, 5f, 50f, 1f, 2f),
    THERMAL_STATUS(AlertDirection.ABOVE, true, 3f, 1f, 6f, 1f, 0f),
    THERMAL_HEADROOM(AlertDirection.ABOVE, false, 90f, 50f, 150f, 5f, 5f),
    ;

    /** Number of slider steps between [minThreshold] and [maxThreshold] (Compose `Slider.steps`). */
    val sliderSteps: Int
        get() = (((maxThreshold - minThreshold) / step).toInt() - 1).coerceAtLeast(0)

    fun clampThreshold(value: Float): Float = value.coerceIn(minThreshold, maxThreshold)
}

data class AlertRule(
    val enabled: Boolean,
    val threshold: Float,
)

/**
 * Full alert configuration. [rules] always holds an entry for every
 * [AlertRuleType] — [rule] falls back to the type's defaults regardless.
 */
data class AlertConfig(
    /** Master switch; nothing is evaluated while off. */
    val enabled: Boolean = false,
    val rules: Map<AlertRuleType, AlertRule> = defaultRules(),
    /** [AlertRuleType.BATTERY_LOW] only fires while a game is in the foreground. */
    val batteryLowOnlyWhileGaming: Boolean = true,
    /** Minimum gap between two notifications of the same rule, even once re-armed. */
    val cooldownMinutes: Int = DEFAULT_COOLDOWN_MINUTES,
    /** Briefly flash a red frame over the screen when an alert fires. */
    val overlayFlash: Boolean = false,
) {
    fun rule(type: AlertRuleType): AlertRule =
        rules[type] ?: AlertRule(type.defaultEnabled, type.defaultThreshold)

    fun isRuleActive(type: AlertRuleType): Boolean = enabled && rule(type).enabled

    val cooldownMs: Long get() = cooldownMinutes.coerceAtLeast(0) * 60_000L

    companion object {
        const val DEFAULT_COOLDOWN_MINUTES = 10
        const val MIN_COOLDOWN_MINUTES = 1
        const val MAX_COOLDOWN_MINUTES = 60

        fun defaultRules(): Map<AlertRuleType, AlertRule> =
            AlertRuleType.entries.associateWith { AlertRule(it.defaultEnabled, it.defaultThreshold) }
    }
}

/**
 * One sample of everything the rules look at. Any field may be null when
 * the current privilege mode / device can't supply it; rules reading a null
 * field are simply skipped for that sample.
 */
data class AlertSample(
    val batteryTempC: Double? = null,
    val cpuTempC: Double? = null,
    /** Lowest `scaling_max_freq / cpuinfo_max_freq` across CPU policies, in percent. */
    val cpuCapPercent: Double? = null,
    val batteryLevel: Int? = null,
    val charging: Boolean? = null,
    /** A game (or an FPS recording) is in the foreground. */
    val gaming: Boolean = false,
    /** `PowerManager.THERMAL_STATUS_*` code. */
    val thermalStatus: Int? = null,
    /** `PowerManager.getThermalHeadroom()`; 1.0 == SEVERE. */
    val thermalHeadroom: Float? = null,
)

/** A rule that just fired. [value] / [threshold] are in the rule's own unit. */
data class AlertEvent(
    val type: AlertRuleType,
    val value: Double,
    val threshold: Double,
)
