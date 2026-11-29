package com.cloudorz.openmonitor.core.data.datasource

import com.cloudorz.openmonitor.core.data.battery.BatteryFrameworkMath
import com.cloudorz.openmonitor.core.model.thermal.ThermalThrottleLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure helpers behind the BASIC (no-root) data path. */
class BasicModeMathTest {

    // ---- thermal headroom ------------------------------------------------

    @Test
    fun `headroom NaN, infinite and negative map to null`() {
        assertNull(ThermalStatusDataSource.sanitizeHeadroom(Float.NaN))
        assertNull(ThermalStatusDataSource.sanitizeHeadroom(Float.POSITIVE_INFINITY))
        assertNull(ThermalStatusDataSource.sanitizeHeadroom(-0.1f))
        assertNull(ThermalStatusDataSource.sanitizeHeadroom(null))
    }

    @Test
    fun `headroom keeps valid values and caps runaway ones`() {
        assertEquals(0.42f, ThermalStatusDataSource.sanitizeHeadroom(0.42f)!!, 1e-6f)
        assertEquals(1.1f, ThermalStatusDataSource.sanitizeHeadroom(1.1f)!!, 1e-6f)
        assertEquals(2f, ThermalStatusDataSource.sanitizeHeadroom(50f)!!, 1e-6f)
    }

    @Test
    fun `thermal level maps PowerManager codes`() {
        assertEquals(ThermalThrottleLevel.NONE, ThermalThrottleLevel.fromCode(0))
        assertEquals(ThermalThrottleLevel.SEVERE, ThermalThrottleLevel.fromCode(3))
        assertEquals(ThermalThrottleLevel.SHUTDOWN, ThermalThrottleLevel.fromCode(6))
        assertEquals(ThermalThrottleLevel.UNKNOWN, ThermalThrottleLevel.fromCode(null))
        assertEquals(ThermalThrottleLevel.UNKNOWN, ThermalThrottleLevel.fromCode(-1))
        assertEquals(ThermalThrottleLevel.UNKNOWN, ThermalThrottleLevel.fromCode(42))
    }

    // ---- cpuidle load ----------------------------------------------------

    @Test
    fun `cpuidle load is one minus idle fraction`() {
        // 250 ms idle in a 1 s window → 75 % busy.
        assertEquals(75.0, CpuIdleLoadMath.loadPercent(250_000L, 1_000_000L)!!, 1e-9)
        // Fully idle / fully busy.
        assertEquals(0.0, CpuIdleLoadMath.loadPercent(1_000_000L, 1_000_000L)!!, 1e-9)
        assertEquals(100.0, CpuIdleLoadMath.loadPercent(0L, 1_000_000L)!!, 1e-9)
    }

    @Test
    fun `cpuidle load clamps residency overshoot and rejects bad windows`() {
        // Residency accounting can overshoot the wall clock slightly.
        assertEquals(0.0, CpuIdleLoadMath.loadPercent(1_050_000L, 1_000_000L)!!, 1e-9)
        assertNull(CpuIdleLoadMath.loadPercent(10L, 0L))
        assertNull(CpuIdleLoadMath.loadPercent(-5L, 1_000L))
    }

    @Test
    fun `frequency ratio and online average`() {
        assertEquals(50.0, CpuIdleLoadMath.frequencyRatioPercent(1_000_000L, 2_000_000L), 1e-9)
        assertEquals(0.0, CpuIdleLoadMath.frequencyRatioPercent(1_000_000L, 0L), 1e-9)
        assertEquals(100.0, CpuIdleLoadMath.frequencyRatioPercent(3_000_000L, 2_000_000L), 1e-9)
        // Core 1 offline (freq 0) is excluded from the mean.
        assertEquals(30.0, CpuIdleLoadMath.averageOnline(listOf(20.0, 0.0, 40.0), listOf(1000, 0, 1200)), 1e-9)
        // No freq info → all cores count.
        assertEquals(20.0, CpuIdleLoadMath.averageOnline(listOf(20.0, 0.0, 40.0), null), 1e-9)
        assertEquals(0.0, CpuIdleLoadMath.averageOnline(emptyList(), null), 1e-9)
    }

    // ---- GPU busy parsing --------------------------------------------------

    @Test
    fun `gpu busy formats normalise to percent`() {
        assertEquals(42.0, BasicGpuLoadEstimator.parseBusy("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", "42 %\n")!!, 1e-9)
        assertEquals(17.0, BasicGpuLoadEstimator.parseBusy("/sys/kernel/gpu/gpu_busy", "17")!!, 1e-9)
        assertEquals(8.0, BasicGpuLoadEstimator.parseBusy("/sys/kernel/ged/hal/gpu_utilization", "8 0 92")!!, 1e-9)
        assertNull(BasicGpuLoadEstimator.parseBusy("/sys/kernel/gpu/gpu_busy", "n/a"))
    }

    // ---- battery ---------------------------------------------------------

    @Test
    fun `charge counter estimate scales to full capacity`() {
        // 2 500 000 µAh at 50 % → 5 000 000 µAh full.
        assertEquals(5_000_000L, BatteryFrameworkMath.estimateFullChargeUah(2_500_000L, 50))
        assertEquals(4_000_000L, BatteryFrameworkMath.estimateFullChargeUah(4_000_000L, 100))
    }

    @Test
    fun `charge counter estimate refuses noisy or implausible inputs`() {
        assertNull(BatteryFrameworkMath.estimateFullChargeUah(null, 50))
        assertNull(BatteryFrameworkMath.estimateFullChargeUah(0L, 50))
        // Below the minimum level the 1 % quantisation dominates.
        assertNull(BatteryFrameworkMath.estimateFullChargeUah(500_000L, 10))
        assertNull(BatteryFrameworkMath.estimateFullChargeUah(2_500_000L, -1))
        // Counter reported in mAh (2 500) instead of µAh → implausible.
        assertNull(BatteryFrameworkMath.estimateFullChargeUah(2_500L, 50))
    }

    @Test
    fun `charger watts from max current and voltage extras`() {
        // 3 A × 9 V = 27 W.
        assertEquals(27.0, BatteryFrameworkMath.chargerWatts(3_000_000, 9_000_000)!!, 1e-9)
        assertNull(BatteryFrameworkMath.chargerWatts(0, 5_000_000))
        assertNull(BatteryFrameworkMath.chargerWatts(2_000_000, 0))
    }

    @Test
    fun `unsupported battery properties map to null`() {
        assertNull(BatteryFrameworkMath.supportedOrNull(Int.MIN_VALUE))
        assertNull(BatteryFrameworkMath.supportedOrNull(0))
        assertEquals(-350_000, BatteryFrameworkMath.supportedOrNull(-350_000))
        assertNull(BatteryFrameworkMath.supportedOrNull(Long.MIN_VALUE))
        assertEquals(12L, BatteryFrameworkMath.supportedOrNull(12L))
    }

    // ---- power monitors --------------------------------------------------

    @Test
    fun `power rail average is delta energy over delta time`() {
        // 30 J over 30 s = 1 W = 1000 mW.
        val prev = PowerRailMath.Sample(energyMicroJoules = 10_000_000L, timestampMs = 1_000L)
        val cur = PowerRailMath.Sample(energyMicroJoules = 40_000_000L, timestampMs = 31_000L)
        assertEquals(1000.0, PowerRailMath.averageMilliwatts(prev, cur)!!, 1e-9)
    }

    @Test
    fun `power rail average rejects cache hits, resets and unavailable`() {
        val prev = PowerRailMath.Sample(energyMicroJoules = 10_000_000L, timestampMs = 1_000L)
        assertNull(PowerRailMath.averageMilliwatts(prev, prev))
        assertNull(PowerRailMath.averageMilliwatts(prev, PowerRailMath.Sample(5L, 2_000L)))
        assertNull(
            PowerRailMath.averageMilliwatts(prev, PowerRailMath.Sample(PowerRailMath.ENERGY_UNAVAILABLE, 2_000L)),
        )
    }
}
