package com.cloudorz.openmonitor.core.data.signal

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies the reflection fallback chain in [ShizukuTelephonyProxy].
 *
 * We can't exercise the real Shizuku binder from a JVM unit test, but the
 * `invokeServiceState` / `invokeImeiForSlot` / `invokeSubscriberId` helpers
 * accept any object that exposes one of the candidate signatures by name —
 * so we substitute plain Java stubs that implement exactly one of the
 * three candidates and verify the right one is picked.
 */
class ShizukuTelephonyProxyTest {

    private fun newProxy(): ShizukuTelephonyProxy {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageName } returns "com.cloudorz.openmonitor"
        return ShizukuTelephonyProxy(ctx)
    }

    // 5-arg signature — most recent (API 33+).
    class FiveArgImei {
        @Suppress("unused")
        fun getImeiForSlot(slot: Int, callingPackage: String, callingFeatureId: String?): String =
            "IMEI-5ARG-$slot-$callingPackage-${callingFeatureId ?: "null"}"
    }

    // 2-arg signature — mid-era API.
    class TwoArgImei {
        @Suppress("unused")
        fun getImeiForSlot(slot: Int, callingPackage: String): String =
            "IMEI-2ARG-$slot-$callingPackage"
    }

    // 1-arg signature — legacy.
    class OneArgImei {
        @Suppress("unused")
        fun getImeiForSlot(slot: Int): String = "IMEI-1ARG-$slot"
    }

    // No matching method.
    class NoMethod

    // ServiceState stubs follow the same fallback ladder.
    class TwoArgServiceState {
        @Suppress("unused")
        fun getServiceStateForSubscriber(subId: Int, callingPackage: String): android.telephony.ServiceState? =
            // We can't construct ServiceState in a host JVM, but the test
            // path returns null so the next signature would be tried.
            null
    }

    @Test
    fun `invokeImeiForSlot picks 5-arg signature first`() {
        val out = newProxy().invokeImeiForSlot(FiveArgImei(), 0)
        assertEquals("IMEI-5ARG-0-com.cloudorz.openmonitor-null", out)
    }

    @Test
    fun `invokeImeiForSlot falls back to 2-arg`() {
        val out = newProxy().invokeImeiForSlot(TwoArgImei(), 1)
        assertEquals("IMEI-2ARG-1-com.cloudorz.openmonitor", out)
    }

    @Test
    fun `invokeImeiForSlot falls back to 1-arg`() {
        val out = newProxy().invokeImeiForSlot(OneArgImei(), 2)
        assertEquals("IMEI-1ARG-2", out)
    }

    @Test
    fun `invokeImeiForSlot returns null when no signature matches`() {
        val out = newProxy().invokeImeiForSlot(NoMethod(), 0)
        assertNull(out)
    }

    @Test
    fun `invokeServiceState returns null when method present but yields null`() {
        // Two-arg stub returns null; the proxy should accept that and not
        // throw — null is a valid telephony response.
        val out = newProxy().invokeServiceState(TwoArgServiceState(), 0)
        assertNull(out)
    }

    @Test
    fun `invokeSubscriberId picks among same fallback ladder`() {
        class TwoArgSubId {
            @Suppress("unused")
            fun getSubscriberIdForSubscriber(subId: Int, pkg: String): String = "SUB-$subId-$pkg"
        }
        val out = newProxy().invokeSubscriberId(TwoArgSubId(), 7)
        assertEquals("SUB-7-com.cloudorz.openmonitor", out)
    }
}
