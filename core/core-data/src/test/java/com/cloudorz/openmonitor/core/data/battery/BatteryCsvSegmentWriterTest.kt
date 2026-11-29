package com.cloudorz.openmonitor.core.data.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The app-side writer must produce byte-compatible segments with the
 * daemon's `battery/writer.rs`, since [BatteryCsvDataSource] reads both.
 */
class BatteryCsvSegmentWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun row(ts: Long, charging: Boolean, pkg: String = "com.foo") = BatteryCsvSegmentWriter.Row(
        timestampMs = ts,
        isCharging = charging,
        packageName = pkg,
        userId = 0,
        capacity = 80,
        screenOn = true,
        tempX10 = 312,
        voltageUv = 4_172_000L,
        currentRaw = -835_000L,
    )

    @Test
    fun `line format matches the daemon schema`() {
        val line = BatteryCsvSegmentWriter.formatLine(row(1_700_000_000_000L, charging = false))
        assertEquals(
            "1700000000000,-3483620000000,com.foo,0,80,1,312,4172000,-835000",
            line,
        )
        assertEquals(9, line.split(',').size)
    }

    @Test
    fun `package delimiters are stripped`() {
        assertEquals("weirdpkgname", BatteryCsvSegmentWriter.sanitizePackage("weird,pkg\nname"))
    }

    @Test
    fun `power saturates instead of overflowing`() {
        val r = row(0L, charging = false).copy(voltageUv = Long.MAX_VALUE, currentRaw = 2L)
        assertEquals(Long.MAX_VALUE, r.powerRaw)
    }

    @Test
    fun `segments rotate on status flip and land in charge or discharge dirs`() {
        val root = tmp.newFolder("battery")
        val writer = BatteryCsvSegmentWriter(root)
        writer.write(row(1_000L, charging = false))
        writer.write(row(6_000L, charging = false))
        writer.write(row(11_000L, charging = true))
        writer.close()

        val discharge = File(root, "discharge/1000.csv")
        val charge = File(root, "charge/11000.csv")
        assertTrue(discharge.isFile)
        assertTrue(charge.isFile)
        val dLines = discharge.readLines()
        assertEquals(BatteryCsvSegmentWriter.CSV_HEADER, dLines.first())
        assertEquals(3, dLines.size) // header + 2 rows
        assertEquals(2, charge.readLines().size)
    }

    @Test
    fun `segments rotate after 24 hours`() {
        val root = tmp.newFolder("battery")
        val writer = BatteryCsvSegmentWriter(root)
        writer.write(row(0L, charging = false))
        writer.write(row(BatteryCsvSegmentWriter.MAX_SEGMENT_MS + 1L, charging = false))
        writer.close()
        val files = File(root, "discharge").listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("0.csv", "${BatteryCsvSegmentWriter.MAX_SEGMENT_MS + 1L}.csv"), files)
    }
}
