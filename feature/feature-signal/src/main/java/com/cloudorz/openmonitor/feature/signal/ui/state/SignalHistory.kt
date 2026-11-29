package com.cloudorz.openmonitor.feature.signal.ui.state

/**
 * 60-second windowed buffer for trend charts. Each list keeps
 * `(timestampMs, value)` in ascending order; entries older than the window
 * are trimmed by [SignalViewModel] before emitting.
 *
 * UI-only derived state — not part of the data layer.
 */
data class SignalHistory(
    val rsrp: List<TimedValue> = emptyList(),
    val csiRsrp: List<TimedValue> = emptyList(),
    val sinr: List<TimedValue> = emptyList(),
    val appDl: List<TimedValue> = emptyList(),
    val appUl: List<TimedValue> = emptyList(),
)

data class TimedValue(val timestampMs: Long, val value: Float)
