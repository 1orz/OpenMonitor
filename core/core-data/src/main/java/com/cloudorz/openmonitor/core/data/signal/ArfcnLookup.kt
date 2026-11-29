package com.cloudorz.openmonitor.core.data.signal

import java.util.concurrent.ConcurrentHashMap

/**
 * GSM/LTE EARFCN to band lookup. Static designation table mirrors
 * `ArfcnUtil.java` — eight ranges covering GSM 450/480/750/850/900/1800/1900.
 *
 * For LTE EARFCN above the GSM range the original CellularZ code returns
 * an empty result; OpenMonitor follows the same behaviour. Adding the full
 * 3GPP LTE band table (E-UTRA Band 1-71) is a future extension.
 */
object ArfcnLookup {
    data class EarfcnBand(
        val band: String,
        val designation: String,
        val minArfcn: Int,
        val maxArfcn: Int,
        val freqUlBaseMHz: Float,
        val freqDlAddMHz: Int,
    )

    data class ArfcnInfo(
        val band: EarfcnBand,
        val arfcn: Int,
        val freqUlMHz: Float,
        val freqDlMHz: Float,
    )

    val BANDS: List<EarfcnBand> = listOf(
        EarfcnBand("GSM 500", "GSM 450", 259, 293, 450.6f, 10),
        EarfcnBand("GSM 500", "GSM 480", 306, 340, 479.0f, 10),
        EarfcnBand("GSM 700", "GSM 750", 438, 511, 747.2f, 30),
        EarfcnBand("GSM 850", "GSM 850", 128, 251, 824.2f, 45),
        EarfcnBand("GSM 900", "GSM 900", 0, 124, 890.0f, 45),
        EarfcnBand("GSM 900", "GSM 900", 955, 1023, 890.0f, 45),
        EarfcnBand("GSM 1800", "DCS 1800", 512, 885, 1710.2f, 95),
        EarfcnBand("GSM 1900", "PCS 1900", 512, 810, 1850.2f, 80),
    )

    private val cache = ConcurrentHashMap<Int, List<ArfcnInfo>>()

    /**
     * Returns the bands that contain [earfcn]. List has up to two entries —
     * 512..810 falls in both DCS 1800 and PCS 1900 ranges, mirroring
     * CellularZ's behaviour of returning both candidates.
     */
    fun lookup(earfcn: Int): List<ArfcnInfo> = cache.getOrPut(earfcn) {
        BANDS.mapNotNull { designation ->
            if (earfcn !in designation.minArfcn..designation.maxArfcn) return@mapNotNull null
            // Original logic: when max==1023 (extended GSM 900), the offset
            // is `earfcn - 1024`, otherwise `earfcn - min`. Spacing is 0.2 MHz.
            val offset = if (designation.maxArfcn == 1023) earfcn - 1024 else earfcn - designation.minArfcn
            val freqUl = designation.freqUlBaseMHz + offset * 0.2f
            ArfcnInfo(
                band = designation,
                arfcn = earfcn,
                freqUlMHz = freqUl,
                freqDlMHz = freqUl + designation.freqDlAddMHz,
            )
        }
    }

    /** Returns the first band hit, or null if [earfcn] is out of range. */
    fun lookupFirst(earfcn: Int): ArfcnInfo? = lookup(earfcn).firstOrNull()
}
