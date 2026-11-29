package com.cloudorz.openmonitor.core.model.signal

/**
 * Radio Access Technology of a [Cell]. Mirrors `Cell.type` strings used by
 * CellularZ ("GSM" / "WCDMA" / "TDSCDMA" / "LTE" / "NR" / "CDMA") plus an
 * EVDO sibling for split CDMA reports and an UNKNOWN fallback.
 */
enum class RatType(val typeString: String) {
    GSM("GSM"),
    WCDMA("WCDMA"),
    TDSCDMA("TDSCDMA"),
    LTE("LTE"),
    NR("NR"),
    CDMA("CDMA"),
    EVDO("EVDO"),
    UNKNOWN("NONE");

    companion object {
        fun fromTypeString(value: String?): RatType {
            if (value == null) return UNKNOWN
            return entries.firstOrNull { it.typeString.equals(value, ignoreCase = true) } ?: UNKNOWN
        }
    }
}
