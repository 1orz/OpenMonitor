package com.cloudorz.openmonitor.core.data.ipc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The daemon samples a single `threads_pid`; [ConcurrentThreadsSubs] decides
 * which pid that is. Newest subscriber wins, and the topic falls back to the
 * newest remaining pid (or 0) when the active pid's last subscriber leaves.
 */
class ConcurrentThreadsSubsTest {

    private val sent = mutableListOf<Int>()
    private val subs = ConcurrentThreadsSubs { sent += it }

    @Test
    fun `single pid switches on and off`() {
        subs.add(100)
        subs.remove(100)
        assertEquals(listOf(100, 0), sent)
    }

    @Test
    fun `second pid takes over and hands back when it leaves`() {
        subs.add(100)
        subs.add(200)
        subs.remove(200)
        subs.remove(100)
        assertEquals(listOf(100, 200, 100, 0), sent)
    }

    @Test
    fun `new pid added before old one is removed stays active`() {
        // FpsRecordingManager pid change: cancel old collector, launch new
        // one — the new add() can land before the old finally { remove() }.
        subs.add(100)
        subs.add(200)
        subs.remove(100)
        assertEquals(listOf(100, 200), sent)
    }

    @Test
    fun `same pid is ref-counted`() {
        subs.add(100)
        subs.add(100)
        subs.remove(100)
        assertEquals(listOf(100), sent)
        subs.remove(100)
        assertEquals(listOf(100, 0), sent)
    }

    @Test
    fun `remove of unknown pid is a no-op`() {
        subs.add(100)
        subs.remove(300)
        assertEquals(listOf(100), sent)
    }
}
