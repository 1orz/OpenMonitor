package com.cloudorz.openmonitor.core.data.fps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FpsSessionMetricsTest {

    private fun sample(
        ts: Long,
        frames: List<Int> = emptyList(),
        fps: Double = 60.0,
        pkg: String = "com.game",
        jank: Int = 0,
        bigJank: Int = 0,
        powerW: Double = 0.0,
    ) = FpsMetricsSample(
        timestampMs = ts,
        fps = fps,
        jankCount = jank,
        bigJankCount = bigJank,
        frameTimesMs = frames,
        powerW = powerW,
        packageName = pkg,
    )

    // ---- defaults ----

    @Test
    fun `empty input yields zeroed result`() {
        val r = FpsSessionMetrics.compute(emptyList())
        assertEquals(0.0, r.avgFps, 0.0)
        assertEquals(JankSource.NONE, r.jankSource)
        assertNull(r.stutterPct)
        assertNull(r.fpsPerWatt)
    }

    // ---- PerfDog jank rules ----

    @Test
    fun `frame over 2x history and over 83ms is a jank but not big jank`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(17, 17, 17, 100))))
        assertEquals(JankSource.FRAMES, r.jankSource)
        assertEquals(1, r.jankCount)
        assertEquals(0, r.bigJankCount)
    }

    @Test
    fun `frame over 125ms is both jank and big jank`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(17, 17, 17, 130))))
        assertEquals(1, r.jankCount)
        assertEquals(1, r.bigJankCount)
    }

    @Test
    fun `frame below film threshold is not a jank even if over 2x history`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(17, 17, 17, 80))))
        assertEquals(0, r.jankCount)
    }

    @Test
    fun `frame under 2x history average is not a jank`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(50, 50, 50, 99))))
        assertEquals(0, r.jankCount)
    }

    @Test
    fun `first three frames have no history and are never jank`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(200, 17, 300))))
        assertEquals(0, r.jankCount)
    }

    @Test
    fun `history carries across windows of the same app`() {
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, listOf(17, 17, 17)), sample(1000, listOf(100))),
        )
        assertEquals(1, r.jankCount)
        assertEquals(listOf(0, 1), r.windowJank)
    }

    @Test
    fun `history resets on app switch`() {
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, listOf(17, 17, 17), pkg = "a"), sample(1000, listOf(100), pkg = "b")),
        )
        assertEquals(0, r.jankCount)
    }

    @Test
    fun `stale repeated window is not counted twice`() {
        val frames = listOf(17, 17, 17, 100)
        val r = FpsSessionMetrics.compute(listOf(sample(0, frames), sample(500, frames)))
        assertEquals(1, r.jankCount)
        assertEquals(4, r.frameCount)
        assertEquals(listOf(1, 0), r.windowJank)
    }

    @Test
    fun `identical steady windows one sampling step apart are both counted`() {
        // At a steady 60 Hz every frame rounds to 17 ms, so two real windows match.
        val frames = List(30) { 17 }
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, frames), sample(1000, frames), sample(2000, frames)),
        )
        assertEquals(90, r.frameCount)
        assertEquals(90 * 17 / 1000.0, r.analyzedSeconds, 1e-9)
    }

    @Test
    fun `identical steady window read well inside the sampling step is a stale repeat`() {
        val frames = List(30) { 17 }
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, frames), sample(1000, frames), sample(1100, frames), sample(2000, frames)),
        )
        assertEquals(90, r.frameCount)
    }

    @Test
    fun `history restarts after a window truncated at the daemon frame cap`() {
        // 128 frames = capped window: its oldest frames are missing, so the
        // 100 ms frame must not be judged against the previous window's history.
        val capped = listOf(100) + List(FpsSessionMetrics.DAEMON_MAX_WINDOW_FRAMES - 1) { 8 }
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, listOf(17, 17, 17)), sample(1000, capped)),
        )
        assertEquals(0, r.jankCount)
    }

    @Test
    fun `stutter is share of frame time spent in jank frames`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, listOf(17, 17, 17, 100))))
        assertEquals(100.0 * 100.0 / 151.0, r.stutterPct!!, 1e-6)
    }

    @Test
    fun `jank rates are normalised by covered frame time`() {
        // 2990 x 20 ms + one 200 ms frame = exactly 60 s, one (big) jank.
        val frames = List(2990) { 20 } + 200
        val r = FpsSessionMetrics.compute(listOf(sample(0, frames)))
        assertEquals(60.0, r.analyzedSeconds, 1e-9)
        assertEquals(1, r.jankCount)
        assertEquals(10.0, r.jankPer10Min, 1e-9)
        assertEquals(60.0, r.jankPerHour, 1e-9)
        assertEquals(10.0, r.bigJankPer10Min, 1e-9)
        assertEquals(60.0, r.bigJankPerHour, 1e-9)
    }

    // ---- counter fallback ----

    @Test
    fun `counter deltas treat first sample as baseline and drops as resets`() {
        assertEquals(6, FpsSessionMetrics.counterDeltas(listOf(5, 6, 8, 1, 3)))
        assertEquals(0, FpsSessionMetrics.counterDeltas(listOf(42)))
    }

    @Test
    fun `without frames jank falls back to daemon counters over wall time`() {
        val samples = listOf(
            sample(0, jank = 5, bigJank = 0),
            sample(1000, jank = 6, bigJank = 0),
            sample(2000, jank = 8, bigJank = 1),
            sample(3000, jank = 1, bigJank = 1),
            sample(4000, jank = 3, bigJank = 1),
        )
        val r = FpsSessionMetrics.compute(samples)
        assertEquals(JankSource.COUNTER, r.jankSource)
        assertEquals(7, r.jankCount) // 6 jank + 1 big (inclusive)
        assertEquals(1, r.bigJankCount)
        assertEquals(5.0, r.analyzedSeconds, 1e-9)
        assertNull(r.stutterPct)
        assertEquals(7 * 600.0 / 5.0, r.jankPer10Min, 1e-9)
    }

    @Test
    fun `clean daemon session without frames reports zero jank not missing data`() {
        val samples = List(5) { sample(it * 1000L) }
        val r = FpsSessionMetrics.compute(samples)
        assertEquals(JankSource.COUNTER, r.jankSource)
        assertEquals(0, r.jankCount)
        assertEquals(0.0, r.jankPerHour, 0.0)
    }

    @Test
    fun `session that never drew has no jank source`() {
        val r = FpsSessionMetrics.compute(List(3) { sample(it * 1000L, fps = 0.0) })
        assertEquals(JankSource.NONE, r.jankSource)
    }

    // ---- target FPS / smoothness ----

    @Test
    fun `target fps snaps to common refresh rates`() {
        assertEquals(60, FpsSessionMetrics.estimateTargetFps(listOf(58.0, 59.0, 60.0, 60.0, 61.0)))
        assertEquals(120, FpsSessionMetrics.estimateTargetFps(listOf(110.0, 117.0, 119.5)))
        assertEquals(30, FpsSessionMetrics.estimateTargetFps(listOf(29.0, 30.0, 0.0, 0.0)))
        assertEquals(35, FpsSessionMetrics.snapToStandardRate(35.0))
        assertEquals(0, FpsSessionMetrics.estimateTargetFps(listOf(0.0, 0.0)))
    }

    @Test
    fun `smoothness threshold is relative to target`() {
        val samples = List(19) { sample(it * 1000L, fps = 120.0) } + sample(19_000, fps = 80.0)
        val r = FpsSessionMetrics.compute(samples)
        assertEquals(120, r.targetFps)
        assertEquals(90.0, r.smoothThresholdFps, 1e-9)
        assertEquals(95.0, r.smoothness, 1e-9)
    }

    @Test
    fun `60 fps target keeps the legacy 45 fps threshold`() {
        val r = FpsSessionMetrics.compute(listOf(sample(0, fps = 60.0), sample(1000, fps = 44.0)))
        assertEquals(45.0, r.smoothThresholdFps, 1e-9)
        assertEquals(50.0, r.smoothness, 1e-9)
    }

    // ---- lows ----

    @Test
    fun `lows come from frame times when enough frames`() {
        val frames = List(99) { 10 } + 100
        val r = FpsSessionMetrics.compute(listOf(sample(0, frames)))
        assertTrue(r.lowFromFrames)
        assertEquals(10.0, r.onePercentLowFps, 1e-9)
        assertEquals(5 * 1000.0 / 140.0, r.fivePercentLowFps, 1e-9)
    }

    @Test
    fun `lows fall back to window fps without frames`() {
        val samples = List(20) { sample(it * 1000L, fps = if (it == 0) 30.0 else 60.0) }
        val r = FpsSessionMetrics.compute(samples)
        assertFalse(r.lowFromFrames)
        assertEquals(30.0, r.onePercentLowFps, 1e-9)
        assertEquals(30.0, r.fivePercentLowFps, 1e-9)
        assertEquals(r.onePercentLowFps, r.windowOnePercentLowFps, 0.0)
    }

    // ---- power ----

    @Test
    fun `fps per watt uses mean absolute power of windows with data`() {
        val r = FpsSessionMetrics.compute(
            listOf(sample(0, powerW = 2.0), sample(1000, powerW = -2.0), sample(2000, powerW = 0.0)),
        )
        assertEquals(2.0, r.avgPowerW, 1e-9)
        assertEquals(30.0, r.fpsPerWatt!!, 1e-9)
    }

    @Test
    fun `fps per watt is null without power`() {
        assertNull(FpsSessionMetrics.compute(listOf(sample(0))).fpsPerWatt)
    }
}
