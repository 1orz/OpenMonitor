package com.cloudorz.openmonitor.core.data

import com.cloudorz.openmonitor.core.common.logging.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Creates a polling Flow that emits data at the specified interval.
 * Supports adaptive interval based on data change rate.
 */
fun <T> pollingFlow(
    intervalMs: Long = 1000L,
    emitter: suspend () -> T
): Flow<T> = flow {
    while (currentCoroutineContext().isActive) {
        try {
            emit(emitter())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("OM-pollingFlow", "emitter failed, retrying next cycle", e)
        }
        delay(intervalMs)
    }
}

/**
 * Poll cadence while the screen is off: nothing is being looked at, so only
 * keep cached data (widget / notification reads) from going fully stale.
 */
const val SCREEN_OFF_POLL_INTERVAL_MS = 10_000L

/**
 * Creates a polling Flow with adaptive interval.
 * When data changes rapidly, the interval decreases. When stable, it increases.
 *
 * With [screenOn] given, ticks drop to [screenOffIntervalMs] while it is
 * `false` and the next tick fires as soon as it turns `true` again (the
 * interval then restarts from [defaultIntervalMs]). Pass equal min / max /
 * default to keep a fixed cadence and only get the screen-off slowdown.
 */
fun <T> adaptivePollingFlow(
    minIntervalMs: Long = 500L,
    maxIntervalMs: Long = 3000L,
    defaultIntervalMs: Long = 1000L,
    screenOn: StateFlow<Boolean>? = null,
    screenOffIntervalMs: Long = SCREEN_OFF_POLL_INTERVAL_MS,
    emitter: suspend () -> T,
    hasChanged: (old: T, new: T) -> Boolean = { a, b -> a != b }
): Flow<T> = flow {
    var currentInterval = defaultIntervalMs
    var lastValue: T? = null

    while (currentCoroutineContext().isActive) {
        try {
            val value = emitter()
            emit(value)

            @Suppress("UNCHECKED_CAST")
            currentInterval = nextAdaptiveInterval(
                currentInterval,
                changed = lastValue != null && hasChanged(lastValue as T, value),
                minIntervalMs = minIntervalMs,
                maxIntervalMs = maxIntervalMs,
            )

            lastValue = value
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("OM-pollingFlow", "adaptive emitter failed, retrying next cycle", e)
        }
        if (screenOn != null) {
            if (screenAwareDelay(currentInterval, screenOn, screenOffIntervalMs)) {
                currentInterval = defaultIntervalMs
            }
        } else {
            delay(currentInterval)
        }
    }
}

/**
 * [delay] for [intervalMs] while [screenOn] is `true`; while it is `false`,
 * wait up to [screenOffIntervalMs] instead but return as soon as the screen
 * comes back on. Returns `true` when cut short by a screen-on, so a poll
 * loop can refresh immediately for the user who just woke the device.
 */
suspend fun screenAwareDelay(
    intervalMs: Long,
    screenOn: StateFlow<Boolean>,
    screenOffIntervalMs: Long = SCREEN_OFF_POLL_INTERVAL_MS,
): Boolean {
    if (screenOn.value) {
        delay(intervalMs)
        return false
    }
    return withTimeoutOrNull(screenOffIntervalMs) { screenOn.first { it } } != null
}

/** One adaptive step: ×0.8 towards [minIntervalMs] on change, else ×1.2 towards [maxIntervalMs]. */
internal fun nextAdaptiveInterval(
    currentIntervalMs: Long,
    changed: Boolean,
    minIntervalMs: Long,
    maxIntervalMs: Long,
): Long = if (changed) {
    (currentIntervalMs * 0.8).toLong().coerceAtLeast(minIntervalMs)
} else {
    (currentIntervalMs * 1.2).toLong().coerceAtMost(maxIntervalMs)
}
