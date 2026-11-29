package com.cloudorz.openmonitor.core.model.signal

/**
 * Unified cell model covering all RAT types tracked by [RatType]. Every
 * field is nullable when "absent or sentinel-filtered"; the data-layer
 * collector populates exactly the subset relevant to [type].
 *
 * Sentinel filtering happens upstream in `SignalSentinel`; consumers can
 * treat null as "no measurement" without further checks.
 */
data class Cell(
    /** RAT label as the original Java pojo wrote it ("LTE", "NR", "GSM", ...). */
    val type: String? = null,

    // LTE
    val rssi: Int? = null,
    val rsrp: Int? = null,
    val rsrq: Int? = null,
    val sinr: Int? = null,
    val cqi: Int? = null,
    val eci: Int? = null,
    val tac: Int? = null,
    val pci: Int? = null,
    val earfcn: Int? = null,
    val bandWidth: Int? = null,

    // NR
    val nci: Long? = null,
    val nrTac: Int? = null,
    val nrPci: Int? = null,
    val nrarfcn: Int? = null,
    val csiRsrp: Int? = null,
    val csiRsrq: Int? = null,
    val csiSinr: Int? = null,
    val ssRsrp: Int? = null,
    val ssRsrq: Int? = null,
    val ssSinr: Int? = null,
    val nrBands: IntArray? = null,

    // GSM
    val rxlev: Int? = null,
    val lac: Int? = null,
    val ci: Int? = null,
    val arfcn: Int? = null,
    val bsic: Int? = null,

    // WCDMA / TDSCDMA
    val psc: Int? = null,
    val uarfcn: Int? = null,

    // CDMA
    val nid: Int? = null,
    val sid: Int? = null,
    val bid: Int? = null,
    val cdmaDbm: Int? = null,
    val cdmaEcio: Int? = null,

    // EVDO
    val evdoDbm: Int? = null,
    val evdoEcio: Int? = null,
    val evdoSnr: Int? = null,
) {
    /**
     * Stable identifier per [getIdentity] in the original `Cell.java`. Used
     * to dedupe neighbor lists and key chart series.
     */
    fun getIdentity(): String = when (type) {
        "NR" -> "NR$nci"
        "LTE" -> "LTE$eci"
        "GSM" -> "GSM$lac:$ci"
        "WCDMA" -> "WCDMA$lac:$ci"
        "TDSCDMA" -> "TDSCDMA$lac:$ci"
        "CDMA" -> "CDMA$nid:$sid:$bid"
        else -> ""
    }

    /** True when at least one cell-identifier field is non-null. */
    fun hasId(): Boolean =
        nrTac != null || nrPci != null || nci != null ||
        tac != null || pci != null || eci != null ||
        lac != null || ci != null ||
        nid != null || bid != null || sid != null

    /**
     * True when at least one signal-strength measurement is present. Lets the
     * UI surface a cell that the modem measured while searching / unregistered
     * even though it carries no [hasId] identity yet.
     */
    fun hasSignal(): Boolean =
        rsrp != null || rsrq != null || sinr != null || rssi != null ||
        csiRsrp != null || csiRsrq != null || csiSinr != null ||
        ssRsrp != null || ssRsrq != null || ssSinr != null ||
        rxlev != null || cdmaDbm != null || evdoDbm != null

    // IntArray-aware equals/hashCode/toString — auto-generated data-class
    // versions compare arrays by reference, which would defeat
    // distinctUntilChanged on the reactive snapshot stream.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Cell) return false
        if (type != other.type) return false
        if (rssi != other.rssi) return false
        if (rsrp != other.rsrp) return false
        if (rsrq != other.rsrq) return false
        if (sinr != other.sinr) return false
        if (cqi != other.cqi) return false
        if (eci != other.eci) return false
        if (tac != other.tac) return false
        if (pci != other.pci) return false
        if (earfcn != other.earfcn) return false
        if (bandWidth != other.bandWidth) return false
        if (nci != other.nci) return false
        if (nrTac != other.nrTac) return false
        if (nrPci != other.nrPci) return false
        if (nrarfcn != other.nrarfcn) return false
        if (csiRsrp != other.csiRsrp) return false
        if (csiRsrq != other.csiRsrq) return false
        if (csiSinr != other.csiSinr) return false
        if (ssRsrp != other.ssRsrp) return false
        if (ssRsrq != other.ssRsrq) return false
        if (ssSinr != other.ssSinr) return false
        if (nrBands == null) {
            if (other.nrBands != null) return false
        } else {
            if (other.nrBands == null) return false
            if (!nrBands.contentEquals(other.nrBands)) return false
        }
        if (rxlev != other.rxlev) return false
        if (lac != other.lac) return false
        if (ci != other.ci) return false
        if (arfcn != other.arfcn) return false
        if (bsic != other.bsic) return false
        if (psc != other.psc) return false
        if (uarfcn != other.uarfcn) return false
        if (nid != other.nid) return false
        if (sid != other.sid) return false
        if (bid != other.bid) return false
        if (cdmaDbm != other.cdmaDbm) return false
        if (cdmaEcio != other.cdmaEcio) return false
        if (evdoDbm != other.evdoDbm) return false
        if (evdoEcio != other.evdoEcio) return false
        if (evdoSnr != other.evdoSnr) return false
        return true
    }

    override fun hashCode(): Int {
        var result = type?.hashCode() ?: 0
        result = 31 * result + (rssi ?: 0)
        result = 31 * result + (rsrp ?: 0)
        result = 31 * result + (rsrq ?: 0)
        result = 31 * result + (sinr ?: 0)
        result = 31 * result + (cqi ?: 0)
        result = 31 * result + (eci ?: 0)
        result = 31 * result + (tac ?: 0)
        result = 31 * result + (pci ?: 0)
        result = 31 * result + (earfcn ?: 0)
        result = 31 * result + (bandWidth ?: 0)
        result = 31 * result + (nci?.hashCode() ?: 0)
        result = 31 * result + (nrTac ?: 0)
        result = 31 * result + (nrPci ?: 0)
        result = 31 * result + (nrarfcn ?: 0)
        result = 31 * result + (csiRsrp ?: 0)
        result = 31 * result + (csiRsrq ?: 0)
        result = 31 * result + (csiSinr ?: 0)
        result = 31 * result + (ssRsrp ?: 0)
        result = 31 * result + (ssRsrq ?: 0)
        result = 31 * result + (ssSinr ?: 0)
        result = 31 * result + (nrBands?.contentHashCode() ?: 0)
        result = 31 * result + (rxlev ?: 0)
        result = 31 * result + (lac ?: 0)
        result = 31 * result + (ci ?: 0)
        result = 31 * result + (arfcn ?: 0)
        result = 31 * result + (bsic ?: 0)
        result = 31 * result + (psc ?: 0)
        result = 31 * result + (uarfcn ?: 0)
        result = 31 * result + (nid ?: 0)
        result = 31 * result + (sid ?: 0)
        result = 31 * result + (bid ?: 0)
        result = 31 * result + (cdmaDbm ?: 0)
        result = 31 * result + (cdmaEcio ?: 0)
        result = 31 * result + (evdoDbm ?: 0)
        result = 31 * result + (evdoEcio ?: 0)
        result = 31 * result + (evdoSnr ?: 0)
        return result
    }

    override fun toString(): String =
        "Cell(type=$type, identity=${getIdentity()}, " +
            "rsrp=$rsrp, rsrq=$rsrq, sinr=$sinr, rssi=$rssi, " +
            "ssRsrp=$ssRsrp, ssRsrq=$ssRsrq, ssSinr=$ssSinr, " +
            "nrBands=${nrBands?.contentToString()})"
}
