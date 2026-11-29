package com.cloudorz.openmonitor.core.model.signal

/**
 * Mobile network operator. Currently models the four Chinese carriers that
 * CellularZ supports (CMCC / CUCC / CTCC / CBN) plus an OTHER bucket for
 * everything else. MCC=460 + MNC mapping mirrors `Slot.java` exactly.
 *
 * Carrier brand short codes (CMCC/CUCC/CTCC/CBN) are not translated.
 */
sealed class Operator(val code: String) {
    data object CMCC : Operator("CMCC")
    data object CUCC : Operator("CUCC")
    data object CTCC : Operator("CTCC")
    data object CBN : Operator("CBN")
    data object OTHER : Operator("OTHER")

    companion object {
        fun fromMccMnc(mcc: String?, mnc: String?): Operator {
            if (mcc != "460" || mnc == null) return OTHER
            return when (mnc) {
                "00", "02", "04", "07", "08", "20" -> CMCC
                "01", "06", "09" -> CUCC
                "03", "05", "11" -> CTCC
                "13", "15" -> CBN
                else -> OTHER
            }
        }
    }
}
