package com.cloudorz.openmonitor.core.data.battery

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies the Phase 2 incremental parse cache in [BatteryCsvDataSource]:
 * unchanged segments are reused, appended rows surface (length grew →
 * re-parse), and deleted segments (daemon clearHistory) are evicted. The
 * cache must not change *what* [BatteryCsvDataSource.loadRowsOnce] returns,
 * only avoid redundant parsing — so these assert on the returned rows.
 */
class BatteryCsvCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val calibration = mockk<BatteryCalibration>(relaxed = true) {
        every { isDetected } returns true // skip auto-calibrate side effects
        every { isChargeSegment(BatteryCalibration.CHARGE_DIR) } returns true
        every { isChargeSegment(BatteryCalibration.DISCHARGE_DIR) } returns false
    }

    private fun newSource(filesDir: File): BatteryCsvDataSource {
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        return BatteryCsvDataSource(context, calibration)
    }

    private fun segmentFile(filesDir: File, dir: String, startTs: Long): File =
        File(filesDir, "battery/$dir/$startTs.csv")

    private fun writeSegment(filesDir: File, dir: String, startTs: Long, vararg lines: String) {
        segmentFile(filesDir, dir, startTs).apply {
            parentFile?.mkdirs()
            writeText(
                buildString {
                    append("timestamp,power,packageName,userId,capacity,isDisplayOn,temp,voltage,current\n")
                    lines.forEach { append(it).append('\n') }
                },
            )
        }
    }

    /** A discharge data row: ts,power,pkg,userId,cap,isDisplayOn,temp,voltage,current */
    private fun line(ts: Long) = "$ts,0,com.a,0,50,1,250,4000000,-100"

    @Test
    fun `appended rows surface on the next read`() = runTest {
        val filesDir = tmp.newFolder("files")
        writeSegment(filesDir, BatteryCalibration.DISCHARGE_DIR, 1_000, line(1_000), line(6_000))
        val src = newSource(filesDir)

        assertEquals(2, src.loadRowsOnce(0, 1_000_000).size)

        // Daemon appends a third row to the still-open segment.
        segmentFile(filesDir, BatteryCalibration.DISCHARGE_DIR, 1_000).appendText(line(11_000) + "\n")
        assertEquals(
            "appended row must surface — file grew, so the cache re-parses it",
            3,
            src.loadRowsOnce(0, 1_000_000).size,
        )
    }

    @Test
    fun `unchanged segment yields stable results across reads`() = runTest {
        val filesDir = tmp.newFolder("files")
        writeSegment(filesDir, BatteryCalibration.DISCHARGE_DIR, 1_000, line(1_000), line(6_000))
        val src = newSource(filesDir)

        val a = src.loadRowsOnce(0, 1_000_000)
        val b = src.loadRowsOnce(0, 1_000_000) // served from cache
        assertEquals(a.map { it.timestampMs }, b.map { it.timestampMs })
    }

    @Test
    fun `deleted segments are evicted (clearHistory)`() = runTest {
        val filesDir = tmp.newFolder("files")
        writeSegment(filesDir, BatteryCalibration.DISCHARGE_DIR, 1_000, line(1_000))
        val src = newSource(filesDir)
        assertEquals(1, src.loadRowsOnce(0, 1_000_000).size)

        // Simulate daemon clearHistory wiping the segment.
        segmentFile(filesDir, BatteryCalibration.DISCHARGE_DIR, 1_000).delete()
        assertEquals(0, src.loadRowsOnce(0, 1_000_000).size)
    }
}
