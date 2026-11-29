package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.data.signal.FrameworkTelephonyMapper.CONNECTION_NONE
import com.cloudorz.openmonitor.core.data.signal.FrameworkTelephonyMapper.CONNECTION_PRIMARY_SERVING
import com.cloudorz.openmonitor.core.data.signal.FrameworkTelephonyMapper.CONNECTION_SECONDARY_SERVING
import com.cloudorz.openmonitor.core.data.signal.FrameworkTelephonyMapper.CarrierInput
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.RatType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameworkTelephonyMapperTest {

    private val ltePrimaryB3 = CarrierInput(
        rat = RatType.LTE,
        connectionStatus = CONNECTION_PRIMARY_SERVING,
        pci = 101,
        arfcn = 1650,
        band = 3,
        bandwidthKhz = 20_000,
    )

    @Test
    fun `nothing framework-derived yields null`() {
        assertNull(FrameworkTelephonyMapper.map(null, emptyList(), listOf(ltePrimaryB3), 0L))
        assertNull(FrameworkTelephonyMapper.map(null, emptyList(), emptyList(), 0L))
    }

    @Test
    fun `bandwidth list pads secondary carriers and flags CA`() {
        val aug = FrameworkTelephonyMapper.map(
            overrideNetworkType = FrameworkTelephonyMapper.OVERRIDE_LTE_CA,
            cellBandwidthsKhz = listOf(20_000, 10_000, 5_000),
            carriers = listOf(ltePrimaryB3),
            nowMs = 123L,
        )!!
        assertTrue(aug.fromFramework)
        assertEquals(true, aug.isUsingCa)
        assertEquals(3, aug.physicalChannels.size)
        assertEquals(ConnectionStatus.PRIMARY, aug.physicalChannels[0].connectionStatus)
        assertEquals(101, aug.physicalChannels[0].pci)
        assertEquals(3, aug.physicalChannels[0].band)
        assertEquals(ConnectionStatus.SECONDARY, aug.physicalChannels[1].connectionStatus)
        assertEquals(10_000, aug.physicalChannels[1].bandwidthKhz)
        assertEquals(RatType.LTE, aug.physicalChannels[2].rat)
        assertEquals(listOf(20_000, 10_000, 5_000), aug.cellBandwidthsKhz)
        assertEquals("LTE_CA", aug.displayOverride)
        assertEquals(false, aug.endcAvailable)
        assertEquals(123L, aug.lastUpdateMs)
    }

    @Test
    fun `single bandwidth means no CA`() {
        val aug = FrameworkTelephonyMapper.map(null, listOf(20_000), listOf(ltePrimaryB3), 0L)!!
        assertEquals(false, aug.isUsingCa)
        assertEquals(1, aug.physicalChannels.size)
        assertNull(aug.endcAvailable)
    }

    @Test
    fun `NR secondary serving cell marks EN-DC connected`() {
        val nrLeg = CarrierInput(
            rat = RatType.NR,
            connectionStatus = CONNECTION_SECONDARY_SERVING,
            pci = 500,
            arfcn = 627_264, // n78, 3.4 GHz
            band = 78,
        )
        val neighbor = CarrierInput(rat = RatType.LTE, connectionStatus = CONNECTION_NONE, pci = 7)
        val aug = FrameworkTelephonyMapper.map(
            overrideNetworkType = FrameworkTelephonyMapper.OVERRIDE_NR_NSA,
            cellBandwidthsKhz = emptyList(),
            carriers = listOf(ltePrimaryB3, nrLeg, neighbor),
            nowMs = 0L,
        )!!
        assertEquals(true, aug.endcAvailable)
        assertEquals("CONNECTED", aug.nrState)
        assertEquals(NrFrequencyRange.HIGH, aug.nrFrequencyRange)
        // Neighbours never become carriers.
        assertEquals(2, aug.physicalChannels.size)
        val nr = aug.physicalChannels.single { it.rat == RatType.NR }
        assertEquals(78, nr.band)
        assertEquals(3, nr.frequencyRange)
        assertEquals("NR_NSA", aug.displayOverride)
    }

    @Test
    fun `NR_NSA icon alone is EN-DC capable but not CONNECTED`() {
        val aug = FrameworkTelephonyMapper.map(
            overrideNetworkType = FrameworkTelephonyMapper.OVERRIDE_NR_NSA,
            cellBandwidthsKhz = emptyList(),
            carriers = listOf(ltePrimaryB3),
            nowMs = 0L,
        )!!
        assertEquals(true, aug.endcAvailable)
        assertNull(aug.nrState)
        // No CA evidence → no carrier list (the tab shows its primary-only note).
        assertTrue(aug.physicalChannels.isEmpty())
        assertNull(aug.isUsingCa)
    }

    @Test
    fun `override NONE is known but not EN-DC`() {
        val aug = FrameworkTelephonyMapper.map(
            FrameworkTelephonyMapper.OVERRIDE_NONE, emptyList(), emptyList(), 0L,
        )!!
        assertFalse(aug.endcAvailable!!)
        assertNull(aug.displayOverride)
    }

    @Test
    fun `NR frequency range buckets`() {
        assertEquals(NrFrequencyRange.LOW, FrameworkTelephonyMapper.nrFrequencyRange(126_270)) // n28 ~631 MHz
        assertEquals(NrFrequencyRange.MID, FrameworkTelephonyMapper.nrFrequencyRange(504_990)) // n41 ~2.5 GHz
        assertEquals(NrFrequencyRange.HIGH, FrameworkTelephonyMapper.nrFrequencyRange(633_984)) // n78 ~3.5 GHz
        assertEquals(NrFrequencyRange.MMWAVE, FrameworkTelephonyMapper.nrFrequencyRange(2_070_015)) // n258
        assertEquals(NrFrequencyRange.UNKNOWN, FrameworkTelephonyMapper.nrFrequencyRange(-1))
    }
}
