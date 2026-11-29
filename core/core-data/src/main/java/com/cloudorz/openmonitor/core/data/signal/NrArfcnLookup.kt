package com.cloudorz.openmonitor.core.data.signal

import android.os.Build
import android.telephony.CellIdentityNr
import com.cloudorz.openmonitor.core.model.signal.Slot
import java.util.concurrent.ConcurrentHashMap

/**
 * NR-ARFCN to band lookup with the three-tier fallback from CellularZ's
 * `NR_ArfcnUtil.java` + `SlotInfo.h()`:
 *  1. `CellIdentityNr.getBands()` (API 30+) filtered to (0, [SignalSentinel.NR_BAND_LIMIT]).
 *  2. Operator-default per [Slot.operator] (CMCC/CUCC/CTCC/CBN constants).
 *  3. null — caller renders "Unknown" or maps via the static frequency table.
 *
 * The static table covers 3GPP TS 38.101-1 / 38.101-2 bands (n1-n107, n255-n263).
 */
object NrArfcnLookup {
    val BANDS_CMCC = intArrayOf(28, 41, 79, 1, 258, 260)
    val BANDS_CUCC = intArrayOf(77, 78, 1, 8, 258)
    val BANDS_CNCC = intArrayOf(77, 78, 1, 5, 258)
    val BANDS_CBN = intArrayOf(28, 41, 78, 79, 8, 258)

    enum class DuplexMode { FDD, TDD, SDL, SUL }

    data class Range(val minMHz: Int, val maxMHz: Int) {
        val minKHz get() = minMHz * 1000
        val maxKHz get() = maxMHz * 1000
        operator fun contains(freqKHz: Int): Boolean = freqKHz in minKHz..<maxKHz
    }

    data class NrBand(
        val band: Int,
        val mode: DuplexMode,
        val up: Range?,
        val down: Range?,
        val name: String,
    )

    /**
     * Each row is one (n_min, n_max, f_min_MHz, f_max_MHz, f_global_kHz)
     * step from 38.101 §5.4.2 used to convert ARFCN to absolute frequency.
     */
    private data class Step(
        val fMinMHz: Int,
        val fMaxMHz: Int,
        val globalRasterKHz: Int,
        val nMin: Int,
        val nMax: Int,
    ) {
        val fMinKHz get() = fMinMHz * 1000
        val fMaxKHz get() = fMaxMHz * 1000
    }

    private val STEPS = listOf(
        Step(0, 3000, 5, 0, 599_999),
        Step(3000, 24_250, 15, 600_000, 2_016_666),
        Step(24_250, 100_000, 60, 2_016_667, 3_279_167),
    )

    val BANDS: List<NrBand> = listOf(
        NrBand(1, DuplexMode.FDD, Range(1920, 1980), Range(2110, 2170), "IMT"),
        NrBand(2, DuplexMode.FDD, Range(1850, 1910), Range(1930, 1990), "PCS"),
        NrBand(3, DuplexMode.FDD, Range(1710, 1785), Range(1805, 1880), "DCS"),
        NrBand(5, DuplexMode.FDD, Range(824, 849), Range(869, 894), "CLR"),
        NrBand(7, DuplexMode.FDD, Range(2500, 2570), Range(2620, 2690), "IMT-E"),
        NrBand(8, DuplexMode.FDD, Range(880, 915), Range(925, 960), "Extended GSM"),
        NrBand(12, DuplexMode.FDD, Range(699, 716), Range(729, 746), "Lower SMH"),
        NrBand(13, DuplexMode.FDD, Range(777, 787), Range(746, 756), "700c"),
        NrBand(14, DuplexMode.FDD, Range(788, 798), Range(758, 768), "Upper SMH"),
        NrBand(18, DuplexMode.FDD, Range(815, 830), Range(860, 875), "Lower 800 (Japan)"),
        NrBand(20, DuplexMode.FDD, Range(832, 862), Range(791, 821), "Digital Dividend (EU)"),
        NrBand(24, DuplexMode.FDD, Range(1626, 1660), Range(1525, 1559), "1600L"),
        NrBand(25, DuplexMode.FDD, Range(1850, 1915), Range(1930, 1995), "Extended PCS"),
        NrBand(26, DuplexMode.FDD, Range(814, 849), Range(859, 894), "850+"),
        NrBand(28, DuplexMode.FDD, Range(703, 748), Range(758, 803), "APT"),
        NrBand(29, DuplexMode.SDL, null, Range(717, 728), "Lower SMH"),
        NrBand(30, DuplexMode.FDD, Range(2305, 2315), Range(2350, 2360), "WCS"),
        NrBand(31, DuplexMode.FDD, Range(452, 457), Range(462, 467), "450"),
        NrBand(34, DuplexMode.TDD, Range(2010, 2025), null, "IMT"),
        NrBand(38, DuplexMode.TDD, Range(2570, 2620), null, "IMT-E"),
        NrBand(39, DuplexMode.TDD, Range(1880, 1920), null, "DCS-IMT Gap"),
        NrBand(40, DuplexMode.TDD, Range(2300, 2400), null, "S-Band"),
        NrBand(41, DuplexMode.TDD, Range(2496, 2690), null, "BRS"),
        NrBand(47, DuplexMode.TDD, Range(5855, 5925), null, "v2x"),
        NrBand(48, DuplexMode.TDD, Range(3550, 3700), null, "CBRS (US)"),
        NrBand(50, DuplexMode.TDD, Range(1432, 1517), null, "L-Band"),
        NrBand(51, DuplexMode.TDD, Range(1427, 1432), null, "L-Band Extension"),
        NrBand(53, DuplexMode.TDD, Range(2483, 2495), null, "2500"),
        NrBand(54, DuplexMode.TDD, Range(1670, 1675), null, "1700"),
        NrBand(65, DuplexMode.FDD, Range(1920, 2010), Range(2110, 2200), "Extended IMT"),
        NrBand(66, DuplexMode.FDD, Range(1710, 1780), Range(2110, 2200), "Extended AWS"),
        NrBand(67, DuplexMode.SDL, null, Range(738, 758), "700 EU"),
        NrBand(70, DuplexMode.FDD, Range(1695, 1710), Range(1995, 2020), "AWS-4"),
        NrBand(71, DuplexMode.FDD, Range(663, 698), Range(617, 652), "Digital Dividend (US)"),
        NrBand(72, DuplexMode.FDD, Range(451, 456), Range(461, 466), "450"),
        NrBand(74, DuplexMode.FDD, Range(1427, 1470), Range(1475, 1518), "Lower L-Band (Japan)"),
        NrBand(75, DuplexMode.SDL, null, Range(1432, 1517), "L-Band"),
        NrBand(76, DuplexMode.SDL, null, Range(1427, 1432), "Extended L-Band"),
        NrBand(77, DuplexMode.TDD, Range(3300, 4200), null, "C-Band"),
        NrBand(78, DuplexMode.TDD, Range(3300, 3800), null, "C-Band"),
        NrBand(79, DuplexMode.TDD, Range(4400, 5000), null, "C-Band"),
        NrBand(80, DuplexMode.SUL, Range(1710, 1785), null, "DCS"),
        NrBand(81, DuplexMode.SUL, Range(880, 915), null, "Extended GSM"),
        NrBand(82, DuplexMode.SUL, Range(832, 862), null, "Digital Dividend (EU)"),
        NrBand(83, DuplexMode.SUL, Range(703, 748), null, "APT"),
        NrBand(84, DuplexMode.SUL, Range(1920, 1980), null, "IMT"),
        NrBand(85, DuplexMode.FDD, Range(698, 716), Range(728, 746), "700a+"),
        NrBand(86, DuplexMode.SUL, Range(1710, 1780), null, "Extended AWS"),
        NrBand(89, DuplexMode.SUL, Range(824, 849), null, "CLR"),
        NrBand(90, DuplexMode.TDD, Range(2496, 2690), null, "BRS"),
        NrBand(91, DuplexMode.FDD, Range(832, 862), Range(1427, 1432), "1500-"),
        NrBand(92, DuplexMode.FDD, Range(832, 862), Range(1432, 1517), "1500+"),
        NrBand(93, DuplexMode.FDD, Range(880, 915), Range(1427, 1432), "1500-"),
        NrBand(94, DuplexMode.FDD, Range(880, 915), Range(1432, 1517), "1500+"),
        NrBand(95, DuplexMode.SUL, Range(2010, 2025), null, "UL n34"),
        NrBand(96, DuplexMode.TDD, Range(5925, 7125), null, "6GHz"),
        NrBand(97, DuplexMode.SUL, Range(2300, 2400), null, "UL n40"),
        NrBand(98, DuplexMode.SUL, Range(1800, 1920), null, "UL n39"),
        NrBand(99, DuplexMode.SUL, Range(1626, 1660), null, "UL n24"),
        NrBand(100, DuplexMode.FDD, Range(874, 880), Range(919, 925), "RMR 900"),
        NrBand(101, DuplexMode.TDD, Range(1900, 1910), null, "RMR 1900"),
        NrBand(102, DuplexMode.TDD, Range(5925, 6425), null, "Lower 6G"),
        NrBand(104, DuplexMode.TDD, Range(6425, 7125), null, "7GHz"),
        NrBand(105, DuplexMode.FDD, Range(663, 703), Range(612, 652), "APT 600"),
        NrBand(106, DuplexMode.FDD, Range(896, 901), Range(935, 940), "900"),
        NrBand(109, DuplexMode.FDD, Range(703, 733), Range(1432, 1517), "1500"),
        NrBand(254, DuplexMode.FDD, Range(1610, 1626), Range(2483, 2500), "NTN 2.5G"),
        NrBand(255, DuplexMode.FDD, Range(1626, 1660), Range(1525, 1559), "NTN 1.6G"),
        NrBand(256, DuplexMode.FDD, Range(1980, 2010), Range(2170, 2200), "NTN 2G"),
        NrBand(257, DuplexMode.TDD, Range(26_500, 29_500), null, "LMDS"),
        NrBand(258, DuplexMode.TDD, Range(24_250, 27_500), null, "K-band"),
        NrBand(259, DuplexMode.TDD, Range(39_500, 43_500), null, "41G"),
        NrBand(260, DuplexMode.TDD, Range(37_000, 40_000), null, "Ka-band"),
        NrBand(261, DuplexMode.TDD, Range(27_500, 28_350), null, "Ka-band"),
        NrBand(262, DuplexMode.TDD, Range(47_200, 48_200), null, "48G"),
        NrBand(263, DuplexMode.TDD, Range(57_000, 71_000), null, "Unlicensed"),
    )

    data class NrBandInfo(
        val arfcn: Int,
        val frequencyKHz: Int,
        val isTDD: Boolean,
        val bands: List<NrBand>,
    )

    // ConcurrentHashMap forbids null values, so positive hits live in
    // [hitCache] and known misses live in [missKeys] — together they form
    // a memo table without re-running the lookup on repeats.
    private val hitCache = ConcurrentHashMap<String, NrBandInfo>()
    private val missKeys: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * NR-ARFCN to absolute frequency (kHz). Returns -1 outside the table.
     */
    fun arfcnToFrequencyKHz(arfcn: Int): Int {
        for (s in STEPS) {
            if (arfcn in s.nMin..s.nMax) {
                return s.fMinKHz + s.globalRasterKHz * (arfcn - s.nMin)
            }
        }
        return -1
    }

    /**
     * Reverse direction — frequency to ARFCN. Returns -1 if [freqKHz] is
     * outside any step.
     */
    fun frequencyKHzToArfcn(freqKHz: Int): Int {
        for (s in STEPS) {
            if (freqKHz >= s.fMinKHz && freqKHz < s.fMaxKHz) {
                return ((freqKHz - s.fMinKHz) / s.globalRasterKHz) + s.nMin
            }
        }
        return -1
    }

    /**
     * Look up ARFCN with optional [hintBands] from `CellIdentityNr.getBands()`.
     * Mirrors `NR_ArfcnUtil.c()` — first try only matching bands (so
     * CMCC reporting B41 doesn't get confused by overlapping B7), fall
     * back to all matching bands.
     */
    fun lookup(arfcn: Int, hintBands: IntArray? = null): NrBandInfo? {
        val key = buildString {
            append(arfcn)
            if (hintBands != null) {
                for (b in hintBands) {
                    append(',')
                    append(b)
                }
            }
        }
        hitCache[key]?.let { return it }
        if (key in missKeys) return null

        val all = candidatesFor(arfcn)
        val filtered = if (hintBands != null && hintBands.isNotEmpty()) {
            val sorted = hintBands.sortedArray()
            all.filter { info ->
                info.bands.firstOrNull()?.let { sorted.binarySearch(it.band) >= 0 } == true
            }
        } else all
        val source = filtered.ifEmpty { all }

        return if (source.isEmpty()) {
            missKeys.add(key)
            null
        } else {
            val merged = source.first().copy(bands = source.flatMap { it.bands })
            hitCache[key] = merged
            merged
        }
    }

    private fun candidatesFor(arfcn: Int): List<NrBandInfo> {
        val freqKHz = arfcnToFrequencyKHz(arfcn)
        if (freqKHz < 0) return emptyList()
        val out = mutableListOf<NrBandInfo>()
        for (band in BANDS) {
            when (band.mode) {
                DuplexMode.FDD -> {
                    if (band.down != null && freqKHz in band.down) {
                        out.add(NrBandInfo(arfcn, freqKHz, isTDD = false, bands = listOf(band)))
                    } else if (band.up != null && freqKHz in band.up) {
                        out.add(NrBandInfo(arfcn, freqKHz, isTDD = false, bands = listOf(band)))
                    }
                }
                DuplexMode.TDD -> if (band.up != null && freqKHz in band.up) {
                    out.add(NrBandInfo(arfcn, freqKHz, isTDD = true, bands = listOf(band)))
                }
                DuplexMode.SDL -> if (band.down != null && freqKHz in band.down) {
                    out.add(NrBandInfo(arfcn, freqKHz, isTDD = false, bands = listOf(band)))
                }
                DuplexMode.SUL -> if (band.up != null && freqKHz in band.up) {
                    out.add(NrBandInfo(arfcn, freqKHz, isTDD = false, bands = listOf(band)))
                }
            }
        }
        return out
    }

    /**
     * Three-tier band resolution per the spec.
     *
     * @param cellIdentityNr null falls through to operator default.
     * @param slot used for `isCMCC()/isCUCC()/...` operator detection.
     */
    fun resolveBands(cellIdentityNr: CellIdentityNr?, slot: Slot): IntArray? {
        if (cellIdentityNr != null) {
            val raw: IntArray? = if (Build.VERSION.SDK_INT >= 30) {
                cellIdentityNr.bands
            } else {
                runCatching {
                    val method = cellIdentityNr.javaClass.getMethod("getBands")
                    method.invoke(cellIdentityNr) as? IntArray
                }.getOrNull()
            }
            val filtered = raw
                ?.filter { it in 1 until SignalSentinel.NR_BAND_LIMIT }
                ?.toIntArray()
            if (filtered != null && filtered.isNotEmpty()) return filtered
        }
        return when {
            slot.isCMCC() -> BANDS_CMCC
            slot.isCUCC() -> BANDS_CUCC
            slot.isCNCC() -> BANDS_CNCC
            slot.isCBN() -> BANDS_CBN
            else -> null
        }
    }
}
