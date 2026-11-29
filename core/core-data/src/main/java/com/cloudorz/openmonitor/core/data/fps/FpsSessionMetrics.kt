package com.cloudorz.openmonitor.core.data.fps

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One recorded sampling window of an FPS session, reduced to what the session
 * statistics need. Built from either `FpsFrameRecord` (UI) or
 * `FpsFrameDataEntity` (CSV export) so both surfaces compute identical numbers.
 *
 * @param fps window FPS from the daemon. Every stored window is a daemon
 *   snapshot, so a session with any `fps > 0` window had live jank counters.
 * @param jankCount / bigJankCount the daemon's *cumulative* counters (reset to 0
 *   on an app switch). Only used as a fallback when no per-frame data exists.
 * @param frameTimesMs present-to-present frame times captured in this window,
 *   chronological. Empty for BASIC-mode or pre-v13 recordings. The daemon only
 *   keeps intervals in `(0, 500]` ms and at most [FpsSessionMetrics.DAEMON_MAX_WINDOW_FRAMES]
 *   per window (see `window_frame_times_x100` in daemon-rust/src/fps.rs).
 * @param powerW battery power as displayed (cell multiplier already applied);
 *   sign is ignored, `0` = unavailable.
 */
data class FpsMetricsSample(
    val timestampMs: Long,
    val fps: Double,
    val jankCount: Int = 0,
    val bigJankCount: Int = 0,
    val frameTimesMs: List<Int> = emptyList(),
    val powerW: Double = 0.0,
    val packageName: String = "",
)

/** Where the session's jank numbers came from. */
enum class JankSource {
    /** Re-detected from stored per-frame times with the PerfDog rules. */
    FRAMES,
    /** Deltas of the daemon's live counters (no per-frame data stored). */
    COUNTER,
    /** Neither was available. */
    NONE,
}

data class FpsSessionMetricsResult(
    val avgFps: Double = 0.0,
    val maxFps: Double = 0.0,
    val minFps: Double = 0.0,
    val stdDev: Double = 0.0,
    /** Coefficient of variation of the per-window FPS, %. */
    val cv: Double = 0.0,
    /** Estimated refresh rate / frame cap the app was targeting. */
    val targetFps: Int = 0,
    /** Windows at or above this FPS count as smooth (= target × [FpsSessionMetrics.SMOOTH_RATIO]). */
    val smoothThresholdFps: Double = 0.0,
    /** % of windows at or above [smoothThresholdFps]. */
    val smoothness: Double = 0.0,
    /** Displayed 1% / 5% low: frame-time based when [lowFromFrames], else per-window. */
    val onePercentLowFps: Double = 0.0,
    val fivePercentLowFps: Double = 0.0,
    val lowFromFrames: Boolean = false,
    /** Per-window lows (the legacy definition, kept for the performance score). */
    val windowOnePercentLowFps: Double = 0.0,
    val windowFivePercentLowFps: Double = 0.0,
    /** Total frames analysed (after de-duplicating repeated windows). */
    val frameCount: Int = 0,
    /** Jank count, *including* big janks (a BigJank also satisfies the Jank rule). */
    val jankCount: Int = 0,
    val bigJankCount: Int = 0,
    val jankSource: JankSource = JankSource.NONE,
    /** Time base for the jank rates, seconds: frame-covered time for FRAMES, wall time for COUNTER. */
    val analyzedSeconds: Double = 0.0,
    val jankPer10Min: Double = 0.0,
    val bigJankPer10Min: Double = 0.0,
    val jankPerHour: Double = 0.0,
    val bigJankPerHour: Double = 0.0,
    /** % of frame time spent in jank frames; null without per-frame data. */
    val stutterPct: Double? = null,
    val avgPowerW: Double = 0.0,
    val maxPowerW: Double = 0.0,
    /** avgFps / avgPowerW; null when no power data. */
    val fpsPerWatt: Double? = null,
    /** PerfDog jank / big-jank detected per input sample (same order/size as input). */
    val windowJank: List<Int> = emptyList(),
    val windowBigJank: List<Int> = emptyList(),
)

/**
 * Pure, Android-free FPS session statistics.
 *
 * Definitions (PerfDog's published Jank / BigJank / Stutter rules):
 *
 * - **Jank**: a frame whose present-to-present time is both
 *   (a) > 2 × the mean of the *previous three* frame times, and
 *   (b) > 2 film-frame times = 2 × 1000/24 ms ≈ **83.33 ms**.
 * - **BigJank**: (a) as above and (b) > 3 film-frame times = **125 ms**.
 *   Every BigJank is also a Jank, so [FpsSessionMetricsResult.jankCount]
 *   includes big janks.
 * - **Stutter** (%): Σ frame time of Jank frames / Σ all frame time.
 * - **Capture limits**: the daemon drops present-to-present intervals over
 *   500 ms (it can't tell a freeze from an idle / paused app) and keeps at most
 *   [DAEMON_MAX_WINDOW_FRAMES] frames per window. So a > 500 ms freeze is never
 *   counted as a BigJank and is missing from Stutter and the frame-time lows;
 *   a capped window loses its oldest frames, so the 3-frame history restarts
 *   there rather than spanning the gap.
 * - **Jank/10min, Jank/h**: count normalised by the analysed time. With frame
 *   data that is the time the stored frames cover (the recorder may not keep
 *   every daemon window), so the rate stays unbiased by sampling gaps.
 * - **1% / 5% low**: with ≥ [MIN_FRAMES_FOR_FRAME_LOWS] frames, the average
 *   FPS over the slowest 1% / 5% of frames = n × 1000 / Σ(their frame times)
 *   (the "X% low average" used by PresentMon/CapFrameX). Otherwise falls back
 *   to the average of the lowest 1% / 5% per-window FPS values.
 * - **Target FPS**: 95th percentile of per-window FPS, snapped to the nearest
 *   common refresh rate / frame cap within ±8%. Smooth windows are those
 *   ≥ target × 0.75 (= the old fixed 45 FPS for a 60 FPS target).
 * - **FPS/W**: average FPS / average |power| over windows with power data.
 *
 * Note the daemon's *live* jank counters use a different, 60 Hz-relative rule
 * (2 × mean of previous two frames and > 2 × 16.7 ms); they are only used here
 * when no per-frame data exists.
 */
object FpsSessionMetrics {

    /** One film frame at 24 fps, ms. */
    const val FILM_FRAME_MS: Double = 1000.0 / 24.0
    const val JANK_THRESHOLD_MS: Double = 2 * FILM_FRAME_MS
    const val BIG_JANK_THRESHOLD_MS: Double = 3 * FILM_FRAME_MS
    /** Frames of history in the moving average. */
    const val HISTORY_FRAMES: Int = 3
    const val SMOOTH_RATIO: Double = 0.75
    const val MIN_FRAMES_FOR_FRAME_LOWS: Int = 100
    /** `MAX_WINDOW_FRAMES` in the daemon's `window_frame_times_x100`: a window
     *  this full was truncated at its start. */
    const val DAEMON_MAX_WINDOW_FRAMES: Int = 128

    /** Common panel refresh rates and in-game frame caps. */
    private val STANDARD_RATES = intArrayOf(24, 25, 30, 40, 45, 48, 50, 60, 72, 75, 90, 100, 120, 144, 165, 240)
    private const val SNAP_TOLERANCE = 0.08

    fun compute(samples: List<FpsMetricsSample>): FpsSessionMetricsResult {
        if (samples.isEmpty()) return FpsSessionMetricsResult()

        // ---- per-window FPS statistics (legacy definitions) ----
        val fpsList = samples.map { it.fps }
        val avgFps = fpsList.average()
        val maxFps = fpsList.max()
        val minFps = fpsList.min()
        val stdDev = if (fpsList.size > 1)
            sqrt(fpsList.sumOf { d -> (d - avgFps) * (d - avgFps) } / fpsList.size) else 0.0
        val cv = if (avgFps > 0) stdDev / avgFps * 100.0 else 0.0
        val sortedFps = fpsList.sorted()
        val windowFiveLow = if (fpsList.size >= 20)
            sortedFps.take((fpsList.size * 0.05).toInt().coerceAtLeast(1)).average()
        else minFps
        val windowOneLow = when {
            fpsList.size >= 100 -> sortedFps.take((fpsList.size * 0.01).toInt().coerceAtLeast(1)).average()
            fpsList.size >= 20 -> sortedFps.first()
            else -> minFps
        }

        val targetFps = estimateTargetFps(fpsList)
        val smoothThreshold = targetFps * SMOOTH_RATIO
        val smoothness = if (targetFps > 0)
            fpsList.count { it >= smoothThreshold } * 100.0 / fpsList.size else 0.0

        // ---- per-frame jank analysis ----
        val frames = analyzeFrames(samples)
        val hasFrames = frames.frameCount > 0

        val jankSource: JankSource
        val jank: Int
        val bigJank: Int
        val analyzedSeconds: Double
        if (hasFrames) {
            jankSource = JankSource.FRAMES
            jank = frames.windowJank.sum()
            bigJank = frames.windowBigJank.sum()
            analyzedSeconds = frames.totalMs / 1000.0
        } else {
            val j = counterDeltas(samples.map { it.jankCount })
            val b = counterDeltas(samples.map { it.bigJankCount })
            // Availability comes from where the data came from, not the counter
            // values: a clean daemon session legitimately keeps them at 0.
            val countersAvailable = samples.any { it.fps > 0.0 }
            jankSource = if (countersAvailable) JankSource.COUNTER else JankSource.NONE
            bigJank = b
            // Daemon counters are exclusive (big jank not counted as jank).
            jank = j + b
            analyzedSeconds = wallSeconds(samples)
        }

        val stutter = if (hasFrames && frames.totalMs > 0) frames.jankMs * 100.0 / frames.totalMs else null

        val onePctLow: Double
        val fivePctLow: Double
        val lowFromFrames = frames.frameCount >= MIN_FRAMES_FOR_FRAME_LOWS
        if (lowFromFrames) {
            val sorted = frames.allFrames.copyOf()
            sorted.sort()
            onePctLow = slowestAverageFps(sorted, 0.01)
            fivePctLow = slowestAverageFps(sorted, 0.05)
        } else {
            onePctLow = windowOneLow
            fivePctLow = windowFiveLow
        }

        val powers = samples.map { abs(it.powerW) }.filter { it > 0.0 }
        val avgPower = if (powers.isNotEmpty()) powers.average() else 0.0
        val maxPower = powers.maxOrNull() ?: 0.0
        val fpsPerWatt = if (avgPower > 0.0 && avgFps > 0.0) avgFps / avgPower else null

        return FpsSessionMetricsResult(
            avgFps = avgFps,
            maxFps = maxFps,
            minFps = minFps,
            stdDev = stdDev,
            cv = cv,
            targetFps = targetFps,
            smoothThresholdFps = smoothThreshold,
            smoothness = smoothness,
            onePercentLowFps = onePctLow,
            fivePercentLowFps = fivePctLow,
            lowFromFrames = lowFromFrames,
            windowOnePercentLowFps = windowOneLow,
            windowFivePercentLowFps = windowFiveLow,
            frameCount = frames.frameCount,
            jankCount = jank,
            bigJankCount = bigJank,
            jankSource = jankSource,
            analyzedSeconds = analyzedSeconds,
            jankPer10Min = ratePer(jank, analyzedSeconds, 600.0),
            bigJankPer10Min = ratePer(bigJank, analyzedSeconds, 600.0),
            jankPerHour = ratePer(jank, analyzedSeconds, 3600.0),
            bigJankPerHour = ratePer(bigJank, analyzedSeconds, 3600.0),
            stutterPct = stutter,
            avgPowerW = avgPower,
            maxPowerW = maxPower,
            fpsPerWatt = fpsPerWatt,
            windowJank = frames.windowJank,
            windowBigJank = frames.windowBigJank,
        )
    }

    /**
     * Estimated target FPS: p95 of the per-window FPS (ignoring zero windows,
     * i.e. the app was idle / not drawing), snapped to a standard rate.
     * `0` when nothing was drawn.
     */
    fun estimateTargetFps(fpsList: List<Double>): Int {
        val drawn = fpsList.filter { it > 0.0 }.sorted()
        if (drawn.isEmpty()) return 0
        val idx = (ceil(0.95 * drawn.size).toInt() - 1).coerceIn(0, drawn.size - 1)
        return snapToStandardRate(drawn[idx])
    }

    fun snapToStandardRate(fps: Double): Int {
        if (fps <= 0.0) return 0
        val nearest = STANDARD_RATES.minBy { abs(it - fps) }
        return if (abs(nearest - fps) <= nearest * SNAP_TOLERANCE) nearest
        else fps.roundToInt().coerceAtLeast(1)
    }

    /**
     * Sum of positive increments of a cumulative counter. A drop means the
     * daemon reset it (app switch), so the new value is all fresh counts.
     * The first sample is a baseline — it holds counts from before recording.
     */
    fun counterDeltas(values: List<Int>): Int {
        var total = 0
        for (i in 1 until values.size) {
            val d = values[i] - values[i - 1]
            total += if (d >= 0) d else values[i].coerceAtLeast(0)
        }
        return total
    }

    internal class FrameAnalysis(
        val frameCount: Int,
        val totalMs: Long,
        val jankMs: Long,
        /** Every analysed frame time, chronological; size == [frameCount]. */
        val allFrames: IntArray,
        val windowJank: List<Int>,
        val windowBigJank: List<Int>,
    )

    /**
     * Runs the PerfDog state machine across all stored frames in order. The
     * three-frame history carries over between consecutive windows of the same
     * app and resets on an app switch, a window without frame data, or a
     * window the daemon truncated (its oldest frames are missing). A window
     * that re-reads a stale daemon snapshot (see [isStaleRepeat]) is skipped
     * so frames aren't counted twice.
     */
    internal fun analyzeFrames(samples: List<FpsMetricsSample>): FrameAnalysis {
        val windowJank = ArrayList<Int>(samples.size)
        val windowBig = ArrayList<Int>(samples.size)
        // Unboxed: a long session holds hundreds of thousands of frames.
        val all = IntArray(samples.sumOf { it.frameTimesMs.size })
        var n = 0
        val stepMs = medianStepMs(samples)
        val history = ArrayDeque<Int>(HISTORY_FRAMES)
        var totalMs = 0L
        var jankMs = 0L
        var prev: FpsMetricsSample? = null
        var prevPkg: String? = null

        for (s in samples) {
            var j = 0
            var b = 0
            val ft = s.frameTimesMs
            if (ft.isEmpty()) {
                history.clear()
            } else if (prev != null && isStaleRepeat(prev, s, stepMs)) {
                // duplicate window: contributes nothing
            } else {
                if (prevPkg != null && s.packageName != prevPkg) history.clear()
                if (ft.size >= DAEMON_MAX_WINDOW_FRAMES) history.clear()
                for (t in ft) {
                    if (t <= 0) continue
                    if (history.size == HISTORY_FRAMES) {
                        val avg = history.sum() / HISTORY_FRAMES.toDouble()
                        if (t > 2.0 * avg && t > JANK_THRESHOLD_MS) {
                            j++
                            jankMs += t
                            if (t > BIG_JANK_THRESHOLD_MS) b++
                        }
                    }
                    if (history.size == HISTORY_FRAMES) history.removeFirst()
                    history.addLast(t)
                    totalMs += t
                    all[n++] = t
                }
            }
            prev = s
            prevPkg = s.packageName
            windowJank.add(j)
            windowBig.add(b)
        }
        return FrameAnalysis(n, totalMs, jankMs, all.copyOf(n), windowJank, windowBig)
    }

    /**
     * Same daemon snapshot read twice: every field the daemon produces for the
     * window is identical, *and* either it arrived much sooner than the normal
     * sampling step or the frame list has varied pacing. At a steady refresh
     * rate every frame rounds to the same ms (60 Hz -> all 17), so two real
     * consecutive windows can match field for field; those are only dropped
     * when the timing says they can't be two separate windows. A repeated list
     * with mixed frame times is too specific to recur by chance.
     */
    private fun isStaleRepeat(prev: FpsMetricsSample, cur: FpsMetricsSample, stepMs: Long): Boolean {
        val identical = cur.frameTimesMs == prev.frameTimesMs &&
            cur.fps == prev.fps &&
            cur.jankCount == prev.jankCount &&
            cur.bigJankCount == prev.bigJankCount
        if (!identical) return false
        val early = cur.timestampMs - prev.timestampMs < stepMs / 2
        val first = cur.frameTimesMs.first()
        val varied = cur.frameTimesMs.any { it != first }
        return early || varied
    }

    /** Average FPS over the slowest [fraction] of frames; [ascFrames] sorted ascending. */
    internal fun slowestAverageFps(ascFrames: IntArray, fraction: Double): Double {
        if (ascFrames.isEmpty()) return 0.0
        val n = ceil(ascFrames.size * fraction).toInt().coerceIn(1, ascFrames.size)
        var sum = 0L
        for (i in ascFrames.size - n until ascFrames.size) sum += ascFrames[i]
        return if (sum > 0) n * 1000.0 / sum else 0.0
    }

    /** Wall-clock span covered by the samples, including the last window. */
    internal fun wallSeconds(samples: List<FpsMetricsSample>): Double {
        if (samples.isEmpty()) return 0.0
        if (samples.size == 1) return 1.0
        val step = medianStepMs(samples)
        val span = (samples.last().timestampMs - samples.first().timestampMs).coerceAtLeast(0L) + step
        return span / 1000.0
    }

    /** Median positive gap between consecutive samples (the sampling step), ms. */
    internal fun medianStepMs(samples: List<FpsMetricsSample>): Long {
        val gaps = samples.zipWithNext { a, b -> b.timestampMs - a.timestampMs }.filter { it > 0 }.sorted()
        return if (gaps.isNotEmpty()) gaps[gaps.size / 2] else 1000L
    }

    private fun ratePer(count: Int, seconds: Double, per: Double): Double =
        if (seconds >= 1.0) count * per / seconds else 0.0
}
