package com.cloudorz.openmonitor.core.data.ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonInterestTest {

    @Test
    fun `no owner means everything`() {
        assertNull(DaemonInterest.effective(emptyList()))
    }

    @Test
    fun `single narrow owner is sent as is`() {
        val overlay = setOf(DaemonInterest.FPS, DaemonInterest.CPU)
        assertEquals(overlay, DaemonInterest.effective(listOf(overlay)))
    }

    @Test
    fun `owners are unioned`() {
        val a = setOf(DaemonInterest.FPS)
        val b = setOf(DaemonInterest.MEM, DaemonInterest.CPU)
        assertEquals(
            setOf(DaemonInterest.FPS, DaemonInterest.MEM, DaemonInterest.CPU),
            DaemonInterest.effective(listOf(a, b)),
        )
    }

    @Test
    fun `union covering everything collapses to the default`() {
        val overlay = setOf(DaemonInterest.FPS)
        assertNull(DaemonInterest.effective(listOf(overlay, DaemonInterest.ALL)))
    }

    @Test
    fun `empty declared set stays empty`() {
        assertEquals(emptySet<String>(), DaemonInterest.effective(listOf(emptySet())))
    }
}
