package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.model.signal.Slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NrArfcnLookupTest {

    @Test
    fun `n78 ARFCN resolves to band 78 around 3500 MHz`() {
        // 3500 MHz / 15 kHz raster from 3000 MHz step start (n_min=600000):
        // arfcn = (3500000 - 3000000)/15 + 600000 = 633333
        val info = NrArfcnLookup.lookup(633_333)
        assertNotNull(info)
        info!!
        // Band 77 (TDD 3300-4200 MHz) and band 78 (TDD 3300-3800 MHz) both
        // overlap 3500 MHz. Match both since the merged result lists all hits.
        assertTrue(
            "Expected n78 in candidates, got ${info.bands.map { it.band }}",
            info.bands.any { it.band == 78 },
        )
        assertTrue("Frequency in n78 range", info.frequencyKHz in 3_300_000..3_800_000)
        assertTrue(info.isTDD)
    }

    @Test
    fun `n41 ARFCN resolves to band 41 with TDD flag`() {
        // 2600 MHz target: nMin=600000 + (2600-3000)*1000/15... wait
        // n41 is 2496-2690. Use 2600 MHz: in 0-3000 range step is 5 kHz raster.
        // arfcn = (2600000 - 0) / 5 = 520_000
        val info = NrArfcnLookup.lookup(520_000)
        assertNotNull(info)
        info!!
        assertTrue("n41 expected, got ${info.bands.map { it.band }}", info.bands.any { it.band == 41 })
        assertTrue(info.isTDD)
    }

    @Test
    fun `n258 mmwave ARFCN resolves`() {
        // 26000 MHz. In step 24250-100000 with raster 60 kHz, n_min=2_016_667.
        // arfcn = (26000000 - 24250000)/60 + 2016667 = 1750000/60 + 2016667 ≈ 2046_4 ... compute precisely.
        // actually: (26000000 - 24250000) = 1_750_000 kHz; / 60 = 29_166; + 2_016_667 = 2_045_833
        val info = NrArfcnLookup.lookup(2_045_833)
        assertNotNull(info)
        info!!
        assertTrue("n258 expected, got ${info.bands.map { it.band }}", info.bands.any { it.band == 258 })
    }

    @Test
    fun `arfcnToFrequencyKHz round trips`() {
        val arfcn = 633_333
        val freq = NrArfcnLookup.arfcnToFrequencyKHz(arfcn)
        assertTrue(freq > 0)
        val back = NrArfcnLookup.frequencyKHzToArfcn(freq)
        assertEquals(arfcn, back)
    }

    @Test
    fun `CUCC live ARFCNs convert to expected absolute frequencies`() {
        // Real values captured from a OnePlus Ace 6 on China Unicom NR:
        // n78 SA carrier — 633984 lands at 3509.76 MHz (FrequencyRange HIGH).
        assertEquals(3_509_760, NrArfcnLookup.arfcnToFrequencyKHz(633_984))
        // n1 carrier — 428910 lands at 2144.55 MHz (FrequencyRange MID).
        assertEquals(2_144_550, NrArfcnLookup.arfcnToFrequencyKHz(428_910))
    }

    @Test
    fun `out-of-range ARFCN returns null and -1 frequency`() {
        assertEquals(-1, NrArfcnLookup.arfcnToFrequencyKHz(99_999_999))
        assertNull(NrArfcnLookup.lookup(99_999_999))
    }

    @Test
    fun `resolveBands falls back to CMCC defaults when slot is CMCC`() {
        val slot = Slot(mcc = "460", mnc = "00")
        val bands = NrArfcnLookup.resolveBands(null, slot)
        assertNotNull(bands)
        assertTrue(bands!!.contentEquals(NrArfcnLookup.BANDS_CMCC))
    }

    @Test
    fun `resolveBands returns null for non-Chinese operator without identity`() {
        val slot = Slot(mcc = "262", mnc = "01")
        assertNull(NrArfcnLookup.resolveBands(null, slot))
    }
}
