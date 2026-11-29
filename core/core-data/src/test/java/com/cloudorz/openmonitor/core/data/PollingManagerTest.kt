package com.cloudorz.openmonitor.core.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PollingManagerTest {

    @Test
    fun `adaptive step shrinks on change and grows when stable`() {
        assertEquals(800L, nextAdaptiveInterval(1_000, changed = true, minIntervalMs = 500, maxIntervalMs = 3_000))
        assertEquals(500L, nextAdaptiveInterval(550, changed = true, minIntervalMs = 500, maxIntervalMs = 3_000))
        assertEquals(1_200L, nextAdaptiveInterval(1_000, changed = false, minIntervalMs = 500, maxIntervalMs = 3_000))
        assertEquals(3_000L, nextAdaptiveInterval(2_900, changed = false, minIntervalMs = 500, maxIntervalMs = 3_000))
        // Equal bounds pin the cadence.
        assertEquals(1_000L, nextAdaptiveInterval(1_000, changed = false, minIntervalMs = 1_000, maxIntervalMs = 1_000))
    }

    @Test
    fun `screen off slows polling and screen on resumes at once`() = runTest {
        val clock = testScheduler
        val screen = MutableStateFlow(false)
        val stamps = mutableListOf<Long>()
        val job = launch {
            adaptivePollingFlow(
                minIntervalMs = 1_000,
                maxIntervalMs = 1_000,
                defaultIntervalMs = 1_000,
                screenOn = screen,
                screenOffIntervalMs = 10_000,
                emitter = { clock.currentTime },
            ).collect { stamps += it }
        }

        advanceTimeBy(25_000)
        runCurrent()
        assertEquals(listOf(0L, 10_000L, 20_000L), stamps)

        screen.value = true
        runCurrent()
        assertEquals(25_000L, stamps.last())

        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(26_000L, stamps.last())
        job.cancel()
    }

    @Test
    fun `screen aware delay`() = runTest {
        val on = MutableStateFlow(true)
        val start = testScheduler.currentTime
        assertFalse(screenAwareDelay(500, on, screenOffIntervalMs = 10_000))
        assertEquals(500L, testScheduler.currentTime - start)

        val off = MutableStateFlow(false)
        val t0 = testScheduler.currentTime
        assertFalse(screenAwareDelay(500, off, screenOffIntervalMs = 10_000))
        assertEquals(10_000L, testScheduler.currentTime - t0)

        val t1 = testScheduler.currentTime
        launch {
            kotlinx.coroutines.delay(3_000)
            off.value = true
        }
        assertTrue(screenAwareDelay(500, off, screenOffIntervalMs = 10_000))
        assertEquals(3_000L, testScheduler.currentTime - t1)
    }
}
