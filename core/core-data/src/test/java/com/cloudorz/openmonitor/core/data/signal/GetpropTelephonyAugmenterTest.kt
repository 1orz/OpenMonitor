package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.common.CommandResult
import com.cloudorz.openmonitor.core.common.ShellExecutor
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies the `[key]: [value]` parser handles all six prop keys plus the
 * tri-state `_ovr` mapping (empty/0/1/other → false/false/true/null).
 */
class GetpropTelephonyAugmenterTest {

    private fun augmenter(stdout: String): GetpropTelephonyAugmenter {
        val executor = mockk<ShellExecutor>(relaxed = true)
        coEvery { executor.execute(any()) } returns
            CommandResult(exitCode = 0, stdout = stdout, stderr = "")
        return GetpropTelephonyAugmenter(executor)
    }

    @Test
    fun `parses full set of keys`() = runTest {
        val sample = """
            [gsm.version.baseband]: [g7250.40.92.42]
            [gsm.version.ril-impl]: [Qualcomm RIL 1.0]
            [persist.dbg.volte_avail_ovr]: [1]
            [persist.dbg.vt_avail_ovr]: [1]
            [persist.dbg.wfc_avail_ovr]: [0]
            [ro.telephony.default_network]: [22,22]
        """.trimIndent()
        val out = augmenter(sample).augment()
        assertNotNull(out)
        assertEquals("g7250.40.92.42", out!!.baseband)
        assertEquals("Qualcomm RIL 1.0", out.rilImpl)
        assertEquals(true, out.volteEnabled)
        assertEquals(true, out.vtEnabled)
        assertEquals(false, out.wfcEnabled)
        assertEquals("22,22", out.defaultNetworkPref)
    }

    @Test
    fun `empty values map to disabled or null`() = runTest {
        val sample = """
            [gsm.version.baseband]: []
            [persist.dbg.volte_avail_ovr]: []
        """.trimIndent()
        val out = augmenter(sample).augment()
        assertNotNull(out)
        assertNull(out!!.baseband)
        assertEquals(false, out.volteEnabled)
    }

    @Test
    fun `unrecognised ovr value yields null`() = runTest {
        val sample = """
            [persist.dbg.vt_avail_ovr]: [vendor-specific]
        """.trimIndent()
        val out = augmenter(sample).augment()
        assertNotNull(out)
        assertNull(out!!.vtEnabled)
    }

    @Test
    fun `empty stdout returns null`() = runTest {
        val executor = mockk<ShellExecutor>(relaxed = true)
        coEvery { executor.execute(any()) } returns
            CommandResult(exitCode = 0, stdout = "", stderr = "")
        val out = GetpropTelephonyAugmenter(executor).augment()
        assertNull(out)
    }

    @Test
    fun `executor failure returns null`() = runTest {
        val executor = mockk<ShellExecutor>(relaxed = true)
        coEvery { executor.execute(any()) } returns
            CommandResult(exitCode = 1, stdout = "", stderr = "denied")
        val out = GetpropTelephonyAugmenter(executor).augment()
        assertNull(out)
    }

    @Test
    fun `partial subset still extracts what it can`() = runTest {
        // Only baseband line — other fields stay null.
        val sample = "[gsm.version.baseband]: [g7250.40.92.42]"
        val out = augmenter(sample).augment()
        assertNotNull(out)
        assertEquals("g7250.40.92.42", out!!.baseband)
        assertNull(out.rilImpl)
        assertNull(out.volteEnabled)
        assertNull(out.defaultNetworkPref)
    }
}
