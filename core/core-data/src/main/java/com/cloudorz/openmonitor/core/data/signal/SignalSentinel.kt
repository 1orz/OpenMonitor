package com.cloudorz.openmonitor.core.data.signal

/**
 * Sentinel value tables and filtering helpers. Mirrors the 30+ "invalid"
 * arrays scoped statically inside CellularZ's `SlotInfo.java` (constants Z,
 * a0, ..., t0).
 *
 * `Integer.MAX_VALUE` / `Long.MAX_VALUE` are universal sentinels — any field
 * that reads as MAX_VALUE is treated as "no measurement".
 */
object SignalSentinel {
    const val NR_BAND_LIMIT = 264

    val NCI_SENTINELS = longArrayOf(-1L, 0L, 268435455L)
    val NRARFCN_SENTINELS = intArrayOf(-1)

    val NR_RSRP_SENTINELS = intArrayOf(-2147483647, -65535, 32767, -44, -1, 0, 255, 65535)
    val NR_RSRQ_SENTINELS = intArrayOf(-2147483647, -65535, 32767, -3, -1, 0, 255, 65535)
    val NR_SINR_SENTINELS = intArrayOf(-2147483647, -65535, 32767, -1, 0, 40, 255, 65535)

    val TAC_SENTINELS = intArrayOf(-1, 0, 65535)
    val PCI_SENTINELS = intArrayOf(-1)
    val ECI_SENTINELS = intArrayOf(-1, 0, 268435455)
    val EARFCN_SENTINELS = intArrayOf(-1, 0, 268435455)
    val RSSI_SENTINELS = intArrayOf(-120, -115, -113, -1, 0, 99, 85, 255)
    val RSRP_SENTINELS = intArrayOf(-1, 0, 4, 255)
    val RSRQ_SENTINELS = intArrayOf(-1, 0, 4, 255, -225)
    val SINR_SENTINELS = intArrayOf(0, 255, 268435455)
    val CQI_SENTINELS = intArrayOf(-1, 268435455)
    val BAND_WIDTH_SENTINELS = intArrayOf(-1, 0, 268435455, Int.MAX_VALUE)

    val LAC_SENTINELS = intArrayOf(-1, 0)
    val CI_SENTINELS = intArrayOf(-1)
    val GSM_RXLEV_SENTINELS = intArrayOf(-120, -115, -113, -1, 0)
    val WCDMA_RXLEV_SENTINELS = intArrayOf(-120, -1, 0)
    val GSM_ARFCN_SENTINELS = intArrayOf(-1, 0)
    val BSIC_SENTINELS = intArrayOf(-1, 0, 99)
    val PSC_SENTINELS = intArrayOf(-1)
    val UARFCN_SENTINELS = intArrayOf(-1, 0)

    val NID_SENTINELS = intArrayOf(-1, 65535)
    val BID_SENTINELS = intArrayOf(-1)
    val SID_SENTINELS = intArrayOf(-1)
    val CDMA_DBM_SENTINELS = intArrayOf(-1, 0, 17410, -120, 16384)
    val CDMA_ECIO_SENTINELS = intArrayOf(-1, 0, -160, 255, 32767)
    val EVDO_DBM_SENTINELS = intArrayOf(-1, -3, -7, 0, -120, Int.MIN_VALUE, -2147483647, 32767)
    val EVDO_ECIO_SENTINELS = intArrayOf(-160, -1, 0, 32767, Int.MIN_VALUE, -2147483647, 255)
    val EVDO_SNR_SENTINELS = intArrayOf(-1, 0, 255, 32767)

    /**
     * Returns `value`, or null if it's `Int.MAX_VALUE` or matches any
     * value in [sentinels]. Mirrors the original B(int, int...) — pass
     * the static IntArray constants from this object directly.
     */
    fun filter(value: Int, sentinels: IntArray): Int? {
        if (value == Int.MAX_VALUE) return null
        for (s in sentinels) if (value == s) return null
        return value
    }

    /** Long equivalent — mirrors the original C(long, long...). */
    fun filter(value: Long, sentinels: LongArray): Long? {
        if (value == Long.MAX_VALUE) return null
        for (s in sentinels) if (value == s) return null
        return value
    }
}
