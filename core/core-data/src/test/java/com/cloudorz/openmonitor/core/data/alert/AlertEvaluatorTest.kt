package com.cloudorz.openmonitor.core.data.alert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertEvaluatorTest {

    private val minute = 60_000L

    /** Only [type] enabled, at [threshold]. */
    private fun only(
        type: AlertRuleType,
        threshold: Float = type.defaultThreshold,
        gamingOnly: Boolean = true,
        cooldownMinutes: Int = 10,
    ) = AlertConfig(
        enabled = true,
        rules = AlertRuleType.entries.associateWith {
            AlertRule(enabled = it == type, threshold = if (it == type) threshold else it.defaultThreshold)
        },
        batteryLowOnlyWhileGaming = gamingOnly,
        cooldownMinutes = cooldownMinutes,
    )

    private fun AlertEvaluator.feed(config: AlertConfig, sample: AlertSample, at: Long) =
        evaluate(config, sample, at).map { it.type }

    // ---- debounce ---------------------------------------------------------

    @Test
    fun `single spike does not fire, sustained breach fires once`() {
        val e = AlertEvaluator(sustainSamples = 2)
        val c = only(AlertRuleType.BATTERY_TEMP, 45f)
        assertTrue(e.feed(c, AlertSample(batteryTempC = 46.0), 0).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryTempC = 40.0), 1_000).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryTempC = 46.0), 2_000).isEmpty())
        val fired = e.evaluate(c, AlertSample(batteryTempC = 47.0), 3_000)
        assertEquals(1, fired.size)
        assertEquals(AlertRuleType.BATTERY_TEMP, fired[0].type)
        assertEquals(47.0, fired[0].value, 1e-9)
        assertEquals(45.0, fired[0].threshold, 1e-9)
        // Still hot: latched, no repeat.
        assertTrue(e.feed(c, AlertSample(batteryTempC = 48.0), 4_000).isEmpty())
    }

    // ---- hysteresis + cooldown -------------------------------------------

    @Test
    fun `rule re-arms only past the hysteresis band and after cooldown`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_TEMP, 45f, cooldownMinutes = 5)
        assertEquals(listOf(AlertRuleType.BATTERY_TEMP), e.feed(c, AlertSample(batteryTempC = 45.0), 0))
        // 44 °C is inside the 2 °C band: not re-armed.
        assertTrue(e.feed(c, AlertSample(batteryTempC = 44.0), 10 * minute).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryTempC = 46.0), 11 * minute).isEmpty())
        // 43 °C clears; next breach fires (cooldown long passed).
        assertTrue(e.feed(c, AlertSample(batteryTempC = 43.0), 12 * minute).isEmpty())
        assertEquals(listOf(AlertRuleType.BATTERY_TEMP), e.feed(c, AlertSample(batteryTempC = 46.0), 13 * minute))
        // Clears and breaches again within the cooldown: suppressed…
        assertTrue(e.feed(c, AlertSample(batteryTempC = 40.0), 14 * minute).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryTempC = 46.0), 15 * minute).isEmpty())
        // …until the cooldown expires while still breached.
        assertEquals(listOf(AlertRuleType.BATTERY_TEMP), e.feed(c, AlertSample(batteryTempC = 46.0), 18 * minute))
    }

    @Test
    fun `missing data neither fires nor re-arms`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.CPU_TEMP, 80f, cooldownMinutes = 1)
        assertEquals(listOf(AlertRuleType.CPU_TEMP), e.feed(c, AlertSample(cpuTempC = 90.0), 0))
        assertTrue(e.feed(c, AlertSample(cpuTempC = null), 10 * minute).isEmpty())
        assertTrue(e.feed(c, AlertSample(cpuTempC = 90.0), 11 * minute).isEmpty())
    }

    // ---- master switch / disabled rules ------------------------------------

    @Test
    fun `master switch off fires nothing and resets latches`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_TEMP, 45f)
        assertEquals(1, e.evaluate(c, AlertSample(batteryTempC = 50.0), 0).size)
        assertTrue(e.evaluate(c.copy(enabled = false), AlertSample(batteryTempC = 50.0), 1_000).isEmpty())
        // Reset cleared the cooldown too: turning it back on fires right away.
        assertEquals(1, e.evaluate(c, AlertSample(batteryTempC = 50.0), 2_000).size)
    }

    @Test
    fun `disabled rule is ignored`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_TEMP)
        assertTrue(e.evaluate(c, AlertSample(cpuTempC = 200.0, thermalStatus = 6), 0).isEmpty())
    }

    // ---- per-rule semantics -------------------------------------------------

    @Test
    fun `thermal status fires at or above the configured level`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.THERMAL_STATUS, 3f)
        assertTrue(e.feed(c, AlertSample(thermalStatus = 2), 0).isEmpty())
        assertEquals(listOf(AlertRuleType.THERMAL_STATUS), e.feed(c, AlertSample(thermalStatus = 3), 1_000))
        // Back to MODERATE re-arms (no hysteresis on discrete levels).
        assertTrue(e.feed(c, AlertSample(thermalStatus = 2), 2_000).isEmpty())
        assertTrue(e.feed(c, AlertSample(thermalStatus = 4), 3_000).isEmpty()) // cooldown
    }

    @Test
    fun `thermal headroom is compared as percent`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.THERMAL_HEADROOM, 90f)
        assertTrue(e.feed(c, AlertSample(thermalHeadroom = 0.85f), 0).isEmpty())
        assertTrue(e.feed(c, AlertSample(thermalHeadroom = Float.NaN), 1_000).isEmpty())
        val fired = e.evaluate(c, AlertSample(thermalHeadroom = 0.95f), 2_000)
        assertEquals(95.0, fired.single().value, 1e-4)
    }

    @Test
    fun `cpu throttle at 100 percent fires on any cap but not when uncapped`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.CPU_THROTTLED, 100f)
        assertTrue(e.feed(c, AlertSample(cpuCapPercent = 100.0), 0).isEmpty())
        assertTrue(e.feed(c, AlertSample(cpuCapPercent = 99.8), 1_000).isEmpty()) // rounding slack
        assertEquals(listOf(AlertRuleType.CPU_THROTTLED), e.feed(c, AlertSample(cpuCapPercent = 80.0), 2_000))
    }

    @Test
    fun `cpu throttle with lower threshold tolerates mild caps`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.CPU_THROTTLED, 80f)
        assertTrue(e.feed(c, AlertSample(cpuCapPercent = 90.0), 0).isEmpty())
        assertEquals(listOf(AlertRuleType.CPU_THROTTLED), e.feed(c, AlertSample(cpuCapPercent = 60.0), 1_000))
    }

    @Test
    fun `battery low only while gaming and discharging`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_LOW, 20f, gamingOnly = true)
        assertTrue(e.feed(c, AlertSample(batteryLevel = 10, charging = false, gaming = false), 0).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryLevel = 10, charging = true, gaming = true), 1_000).isEmpty())
        assertEquals(
            listOf(AlertRuleType.BATTERY_LOW),
            e.feed(c, AlertSample(batteryLevel = 20, charging = false, gaming = true), 2_000),
        )
    }

    @Test
    fun `battery low without gaming gate and hysteresis above threshold`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_LOW, 20f, gamingOnly = false, cooldownMinutes = 1)
        assertEquals(listOf(AlertRuleType.BATTERY_LOW), e.feed(c, AlertSample(batteryLevel = 19, charging = false), 0))
        // 21 % is within the 2 % band — a flapping gauge doesn't re-arm.
        assertTrue(e.feed(c, AlertSample(batteryLevel = 21, charging = false), 5 * minute).isEmpty())
        assertTrue(e.feed(c, AlertSample(batteryLevel = 20, charging = false), 6 * minute).isEmpty())
        // Plugging in counts as cleared.
        assertTrue(e.feed(c, AlertSample(batteryLevel = 20, charging = true), 7 * minute).isEmpty())
        assertEquals(listOf(AlertRuleType.BATTERY_LOW), e.feed(c, AlertSample(batteryLevel = 18, charging = false), 8 * minute))
    }

    @Test
    fun `several rules can fire on the same sample`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = AlertConfig(
            enabled = true,
            rules = AlertConfig.defaultRules() +
                (AlertRuleType.CPU_TEMP to AlertRule(true, 80f)),
        )
        val fired = e.feed(c, AlertSample(batteryTempC = 50.0, cpuTempC = 95.0, thermalStatus = 3), 0)
        assertEquals(
            listOf(AlertRuleType.BATTERY_TEMP, AlertRuleType.CPU_TEMP, AlertRuleType.THERMAL_STATUS),
            fired,
        )
    }

    @Test
    fun `implausible temperatures are ignored`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.CPU_TEMP, 80f)
        assertTrue(e.feed(c, AlertSample(cpuTempC = 6553.5), 0).isEmpty())
    }

    @Test
    fun `out of range thresholds are clamped`() {
        val e = AlertEvaluator(sustainSamples = 1)
        val c = only(AlertRuleType.BATTERY_TEMP, 999f)
        val fired = e.evaluate(c, AlertSample(batteryTempC = 61.0), 0)
        assertEquals(AlertRuleType.BATTERY_TEMP.maxThreshold.toDouble(), fired.single().threshold, 1e-9)
    }

    // ---- helpers ------------------------------------------------------------

    @Test
    fun `breach and clear predicates`() {
        assertTrue(AlertEvaluator.isBreached(AlertRuleType.CPU_TEMP, 85.0, 85.0))
        assertFalse(AlertEvaluator.isCleared(AlertRuleType.CPU_TEMP, 83.0, 85.0))
        assertTrue(AlertEvaluator.isCleared(AlertRuleType.CPU_TEMP, 82.0, 85.0))
        assertTrue(AlertEvaluator.isBreached(AlertRuleType.BATTERY_LOW, 15.0, 15.0))
        assertTrue(AlertEvaluator.isCleared(AlertRuleType.BATTERY_LOW, 17.0, 15.0))
    }

    @Test
    fun `cpu cap math`() {
        assertNull(CpuThrottleMath.minCapPercent(emptyList()))
        assertNull(CpuThrottleMath.minCapPercent(listOf(0L to 2_000_000L)))
        assertEquals(100.0, CpuThrottleMath.minCapPercent(listOf(1_800_000L to 1_800_000L))!!, 1e-9)
        assertEquals(
            50.0,
            CpuThrottleMath.minCapPercent(
                listOf(1_800_000L to 1_800_000L, 1_500_000L to 3_000_000L, 2_000_000L to 2_500_000L),
            )!!,
            1e-9,
        )
        // A scaling max above hardware max (odd kernels) is clamped.
        assertEquals(100.0, CpuThrottleMath.minCapPercent(listOf(2_100_000L to 2_000_000L))!!, 1e-9)
    }

    @Test
    fun `slider steps match range`() {
        // 35..60 step 1 → 26 positions → 24 intermediate steps.
        assertEquals(24, AlertRuleType.BATTERY_TEMP.sliderSteps)
        // 1..6 step 1 → 6 positions → 4 steps.
        assertEquals(4, AlertRuleType.THERMAL_STATUS.sliderSteps)
    }
}
