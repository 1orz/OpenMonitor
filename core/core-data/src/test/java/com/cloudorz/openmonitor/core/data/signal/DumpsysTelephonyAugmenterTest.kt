package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.common.CommandResult
import com.cloudorz.openmonitor.core.common.ShellExecutor
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.RatType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Each field in the dumpsys parser must extract independently — a single
 * malformed substring on an OEM stack should not cascade into nulling the
 * other fields.
 */
class DumpsysTelephonyAugmenterTest {

    private fun augmenter(stdout: String): DumpsysTelephonyAugmenter {
        val executor = mockk<ShellExecutor>(relaxed = true)
        coEvery { executor.execute("dumpsys telephony.registry") } returns
            CommandResult(exitCode = 0, stdout = stdout, stderr = "")
        return DumpsysTelephonyAugmenter(executor)
    }

    @Test
    fun `parses canonical Pixel API 34 sample`() = runTest {
        val sample = """
            TelephonyRegistry:
              mServiceState=ServiceState
                mNrState=CONNECTED
                mNrFrequencyRange=2
                mIsEndcAvailable=true
                mIsUsingCarrierAggregation=true
              mPhysicalChannelConfigs={
                {mConnectionStatus=PrimaryServing,mPhysicalCellId=42,mBand=78,mCellBandwidthDownlinkKhz=100000,mNetworkType=NR}
                {mConnectionStatus=SecondaryServing,mPhysicalCellId=99,mBand=66,mCellBandwidthDownlinkKhz=20000,mNetworkType=LTE}
              }
              mCellBandwidths=[100000,20000]
        """.trimIndent()

        val out = augmenter(sample).augment()?.get(0)
        assertNotNull(out)
        assertEquals("CONNECTED", out!!.nrState)
        assertEquals(NrFrequencyRange.MID, out.nrFrequencyRange)
        assertEquals(true, out.endcAvailable)
        assertEquals(true, out.isUsingCa)
        assertEquals(2, out.physicalChannels.size)
        val primary = out.physicalChannels[0]
        assertEquals(42, primary.pci)
        assertEquals(78, primary.band)
        assertEquals(100000, primary.bandwidthKhz)
        assertEquals(ConnectionStatus.PRIMARY, primary.connectionStatus)
        assertEquals(RatType.NR, primary.rat)
        val secondary = out.physicalChannels[1]
        assertEquals(ConnectionStatus.SECONDARY, secondary.connectionStatus)
        assertEquals(RatType.LTE, secondary.rat)
        assertEquals(listOf(100000, 20000), out.cellBandwidthsKhz)
    }

    @Test
    fun `parses NSA frequency-range LOW HIGH MMWAVE UNKNOWN`() = runTest {
        for ((raw, expected) in listOf(
            "0" to NrFrequencyRange.UNKNOWN,
            "1" to NrFrequencyRange.LOW,
            "3" to NrFrequencyRange.HIGH,
            "4" to NrFrequencyRange.MMWAVE,
        )) {
            val sample = "mNrState=NOT_RESTRICTED\nmNrFrequencyRange=$raw\n"
            val out = augmenter(sample).augment()?.get(0)
            assertEquals("for raw=$raw", expected, out?.nrFrequencyRange)
        }
    }

    @Test
    fun `extracts downlink uplink channels and uplink bandwidth and freq range`() = runTest {
        // AOSP PhysicalChannelConfig.toString() format ships these four extras
        // on API 30+. Our richer CA UI relies on them — ensure they round-trip.
        val sample = """
            mPhysicalChannelConfigs={
              {mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=100000,mCellBandwidthUplinkKhz=100000,mNetworkType=NR,mFrequencyRange=2,mDownlinkChannelNumber=633984,mUplinkChannelNumber=633984,mPhysicalCellId=776,mBand=78}
            }
        """.trimIndent()
        val out = augmenter(sample).augment()?.get(0)
        assertNotNull(out)
        val pcc = out!!.physicalChannels.first()
        assertEquals(776, pcc.pci)
        assertEquals(78, pcc.band)
        assertEquals(100000, pcc.bandwidthKhz)
        assertEquals(100000, pcc.uplinkBandwidthKhz)
        assertEquals(633984, pcc.downlinkChannel)
        assertEquals(633984, pcc.uplinkChannel)
        assertEquals(2, pcc.frequencyRange)
        assertEquals(RatType.NR, pcc.rat)
        assertEquals(ConnectionStatus.PRIMARY, pcc.connectionStatus)
    }

    @Test
    fun `tolerates AOSP bracketed PhysicalChannelConfig form`() = runTest {
        val sample = """
            mPhysicalChannelConfigs=[PhysicalChannelConfig: {mConnectionStatus=PrimaryServing,mPhysicalCellId=7,mBand=41,mCellBandwidthDownlinkKhz=15000,mNetworkType=LTE}]
        """.trimIndent()
        val out = augmenter(sample).augment()?.get(0)
        assertNotNull(out)
        assertEquals(1, out!!.physicalChannels.size)
        assertEquals(7, out.physicalChannels[0].pci)
        assertEquals(RatType.LTE, out.physicalChannels[0].rat)
    }

    @Test
    fun `missing fields do not cascade to others`() = runTest {
        // Only mNrState is present — others should remain null.
        val sample = """
            TelephonyRegistry:
              mNrState=NONE
        """.trimIndent()
        val out = augmenter(sample).augment()?.get(0)
        assertNotNull(out)
        assertEquals("NONE", out!!.nrState)
        assertNull(out.nrFrequencyRange)
        assertNull(out.endcAvailable)
        assertNull(out.isUsingCa)
        assertTrue(out.physicalChannels.isEmpty())
        assertTrue(out.cellBandwidthsKhz.isEmpty())
    }

    @Test
    fun `splits multi-SIM dump per phone id`() = runTest {
        // Data on SIM2: Phone 1 carries the NR CA list, Phone 0 is LTE-only.
        val sample = """
            last known state:
              Phone Id=0
                mNrState=NONE
                mPhysicalChannelConfigs=[]
                mCellBandwidths=[20000]
              Phone Id=1
                mNrState=CONNECTED
                mPhysicalChannelConfigs=[{mConnectionStatus=PrimaryServing,mPhysicalCellId=776,mBand=78,mCellBandwidthDownlinkKhz=100000,mNetworkType=NR}, {mConnectionStatus=SecondaryServing,mPhysicalCellId=12,mBand=41,mCellBandwidthDownlinkKhz=60000,mNetworkType=NR}]
                mCellBandwidths=[100000,60000]
        """.trimIndent()
        val out = augmenter(sample).augment()
        assertNotNull(out)
        assertEquals(setOf(0, 1), out!!.keys)
        val phone0 = out.getValue(0)
        assertEquals("NONE", phone0.nrState)
        assertTrue(phone0.physicalChannels.isEmpty())
        assertEquals(listOf(20000), phone0.cellBandwidthsKhz)
        val phone1 = out.getValue(1)
        assertEquals("CONNECTED", phone1.nrState)
        assertEquals(listOf(78, 41), phone1.physicalChannels.map { it.band })
        assertEquals(listOf(100000, 60000), phone1.cellBandwidthsKhz)
    }

    @Test
    fun `executor failure returns null`() = runTest {
        val executor = mockk<ShellExecutor>(relaxed = true)
        coEvery { executor.execute("dumpsys telephony.registry") } returns
            CommandResult(exitCode = 1, stdout = "", stderr = "permission denied")
        val out = DumpsysTelephonyAugmenter(executor).augment()
        assertNull(out)
    }

    @Test
    fun `garbage input is fail-soft and yields zero fields`() = runTest {
        val sample = "completely unrelated text 12345 ###"
        val out = augmenter(sample).augment()?.get(0)
        assertNotNull(out)
        assertNull(out!!.nrState)
        assertNull(out.nrFrequencyRange)
        assertTrue(out.physicalChannels.isEmpty())
        assertTrue(out.cellBandwidthsKhz.isEmpty())
    }

    @Test
    fun `cellBandwidths handles whitespace`() = runTest {
        val sample = "mCellBandwidths=[ 100000 , 20000 , 5000 ]"
        val out = augmenter(sample).augment()?.get(0)
        assertEquals(listOf(100000, 20000, 5000), out!!.cellBandwidthsKhz)
    }

    @Test
    fun `reads bare isUsingCarrierAggregation token from ServiceState toString`() = runTest {
        // Real AOSP `ServiceState.toString()` (verified on OxygenOS 15 /
        // 8 Elite) prints `isUsingCarrierAggregation=` with no `m` prefix.
        val sample =
            "mServiceState={..., isUsingCarrierAggregation=false, mArfcnRsrpBoost=0, ...}"
        val out = augmenter(sample).augment()?.get(0)
        assertEquals(false, out!!.isUsingCa)
    }

    @Test
    fun `parses enum-name mFrequencyRange in physical channel config`() = runTest {
        // Newer AOSP prints the enum name, not the int, for mFrequencyRange.
        val sample =
            "mPhysicalChannelConfigs=[{mConnectionStatus=PrimaryServing," +
                "mNetworkType=NR,mFrequencyRange=MID,mDownlinkChannelNumber=633984," +
                "mPhysicalCellId=776,mBand=78}]"
        val out = augmenter(sample).augment()?.get(0)
        val pcc = out!!.physicalChannels.single()
        assertEquals(2, pcc.frequencyRange)
        assertEquals(78, pcc.band)
    }

    @Test
    fun `drops degenerate all-zero placeholder physical channel config`() = runTest {
        // The exact degenerate row OxygenOS 15 emits on an active NR SA
        // carrier — no channel identity, should not surface as a carrier.
        val sample =
            "mPhysicalChannelConfigs=[{mConnectionStatus=PrimaryServing," +
                "mCellBandwidthDownlinkKhz=0,mCellBandwidthUplinkKhz=0,mNetworkType=NR," +
                "mFrequencyRange=UNKNOWN,mDownlinkChannelNumber=0,mUplinkChannelNumber=0," +
                "mContextIds=[0, 0],mPhysicalCellId=0,mBand=0,mDownlinkFrequency=0," +
                "mUplinkFrequency=0}]"
        val out = augmenter(sample).augment()?.get(0)
        assertTrue(out!!.physicalChannels.isEmpty())
    }

    @Test
    fun `keeps real carrier even when bandwidth is zero`() = runTest {
        // Band + channel present but bandwidth unknown (0) is a real carrier.
        val sample =
            "mPhysicalChannelConfigs=[{mConnectionStatus=PrimaryServing,mNetworkType=NR," +
                "mCellBandwidthDownlinkKhz=0,mDownlinkChannelNumber=633984," +
                "mPhysicalCellId=776,mBand=78}]"
        val out = augmenter(sample).augment()?.get(0)
        assertEquals(1, out!!.physicalChannels.size)
        assertEquals(78, out.physicalChannels[0].band)
    }
}
