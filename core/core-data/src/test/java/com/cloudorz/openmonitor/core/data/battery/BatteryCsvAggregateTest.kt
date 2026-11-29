package com.cloudorz.openmonitor.core.data.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [BatteryCsvDataSource.aggregateAppUsage] — the pure per-app
 * "usage scenario" aggregation.
 *
 * Locks in the accuracy fix: usage time = active foreground time on battery
 * (screen-on AND discharging), summed from capped inter-row elapsed deltas
 * rather than `rowCount * 5000ms`. See the function's KDoc for rationale.
 */
class BatteryCsvAggregateTest {

    /** Identity watts mapping keeps power assertions readable (rawPower == W). */
    private val rawWatts: (Long) -> Double = { it.toDouble() }

    private fun row(
        ts: Long,
        pkg: String = "com.a",
        userId: Int = 0,
        screenOn: Boolean = true,
        isCharging: Boolean = false,
        rawPower: Long = 0,
        tempTenthC: Int = 250,
    ) = BatteryCsvDataSource.CsvRow(
        timestampMs = ts,
        rawPower = rawPower,
        packageName = pkg,
        userId = userId,
        capacity = 50,
        screenOn = screenOn,
        tempTenthC = tempTenthC,
        voltageUv = 4_000_000,
        currentRaw = -100,
        isCharging = isCharging,
    )

    @Test
    fun `screen-off discharge rows produce no usage entry`() {
        val rows = listOf(
            row(0, screenOn = false),
            row(5_000, screenOn = false),
            row(10_000, screenOn = false),
        )
        // This is the standby phantom-time case: the daemon's sticky pkg keeps
        // getting written while locked. None of it should count as usage.
        assertTrue(BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts).isEmpty())
    }

    @Test
    fun `charging rows produce no usage entry`() {
        val rows = listOf(
            row(0, isCharging = true),
            row(5_000, isCharging = true),
        )
        assertTrue(BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts).isEmpty())
    }

    @Test
    fun `empty package rows are skipped`() {
        val rows = listOf(row(0, pkg = ""), row(5_000, pkg = ""))
        assertTrue(BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts).isEmpty())
    }

    @Test
    fun `duration sums elapsed deltas with a nominal first tick`() {
        val rows = listOf(row(0), row(5_000), row(10_000))
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        assertEquals(1, result.size)
        // delta 5000 + delta 5000 + nominal last tick 5000
        assertEquals(15_000L, result[0].durationMs)
    }

    @Test
    fun `large inter-row gap is capped, not summed wholesale`() {
        val rows = listOf(
            row(0),
            row(5_000),
            row(1_000_000), // ~16.5 min gap (doze / daemon restart) → capped
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        // 5000 + 15000 (GAP_DURATION_CAP_MS) + 5000 (last tick) = 25000
        assertEquals(25_000L, result[0].durationMs)
    }

    @Test
    fun `interleaved standby rows do not extend usage duration`() {
        val rows = listOf(
            row(0, screenOn = true),
            row(5_000, screenOn = false),   // standby, excluded
            row(10_000, screenOn = false),  // standby, excluded
            row(15_000, screenOn = true),
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        assertEquals(1, result.size)
        // t=0 owns only the 5000 up to the next (standby) row; t=15000 is the
        // last row and gets the nominal 5000 tick.
        assertEquals(10_000L, result[0].durationMs)
    }

    @Test
    fun `switching apps does not credit one app with another's foreground time`() {
        val rows = listOf(
            row(0, pkg = "com.a"),
            row(5_000, pkg = "com.a"),
            row(10_000, pkg = "com.b"),
            row(15_000, pkg = "com.a"),
            row(20_000, pkg = "com.b"),
            row(25_000, pkg = "com.a"),
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
            .associate { it.packageName to it.durationMs }
        assertEquals(20_000L, result["com.a"]) // 5000 x 3 + last tick 5000
        assertEquals(10_000L, result["com.b"])
        // Per-app sum == elapsed window (25000) + one nominal last tick.
        assertEquals(30_000L, result.values.sum())
    }

    @Test
    fun `avg and max stats use only gated rows`() {
        val rows = listOf(
            row(0, rawPower = 10, tempTenthC = 200),
            row(5_000, rawPower = 20, tempTenthC = 300),
            row(7_000, isCharging = true, rawPower = 1_000, tempTenthC = 900), // excluded
            row(10_000, screenOn = false, rawPower = 9_999, tempTenthC = 999), // excluded
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        assertEquals(1, result.size)
        assertEquals(15.0, result[0].avgPowerW, 0.001) // (10+20)/2, charge/standby ignored
        assertEquals(25.0, result[0].avgTemp, 0.001)   // (20.0+30.0)/2
        assertEquals(30.0, result[0].maxTemp, 0.001)   // not the 99.9 standby row
    }

    @Test
    fun `clones under different user ids stay separate`() {
        val rows = listOf(
            row(0, pkg = "com.x", userId = 0),
            row(5_000, pkg = "com.x", userId = 999),
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        assertEquals(2, result.size)
        assertEquals(setOf(0, 999), result.map { it.userId }.toSet())
    }

    @Test
    fun `results are sorted by duration descending`() {
        val rows = listOf(
            row(0, pkg = "com.a"),                       // next row at same ts → 0
            row(0, pkg = "com.b"),
            row(5_000, pkg = "com.b"),
            row(10_000, pkg = "com.b"),                  // 5000 + 5000 + 5000 → 15000
        )
        val result = BatteryCsvDataSource.aggregateAppUsage(rows, rawWatts)
        assertEquals(listOf("com.b", "com.a"), result.map { it.packageName })
    }
}
