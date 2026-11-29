package com.cloudorz.openmonitor.core.model.signal

/**
 * Registration / serving status of a [Slot]. Drives the UI status banner so
 * the user can tell a *registered* serving cell apart from signal that the
 * modem merely *measured* while searching / unregistered / SIM-less.
 *
 * [REGISTERED] is the only state where [Slot.cell] is a real serving cell;
 * all other states mean [Slot.servingFromFallback] is true and [Slot.cell]
 * (if non-empty) came from a neighbor cell or the modem-wide SignalStrength.
 */
enum class ServingState {
    /** A registered serving cell exists — unchanged legacy behavior. */
    REGISTERED,

    /** Modem is scanning / out of service but may still report signal. */
    SEARCHING,

    /** Emergency-only (limited service). */
    EMERGENCY,

    /** Radio off (airplane mode / power-off). */
    POWER_OFF,

    /** No active subscription — fallback slot built from the default modem. */
    NO_SIM,

    /** Permission denied or no data available. */
    UNKNOWN,
}

/**
 * Per-SIM container — serving cell + neighbor cells + identity strings.
 * Mirrors CellularZ's `Slot.java`. Kotlin idiomatic: snake_case fields are
 * renamed to camelCase, but mcc/mnc/iccid/imei/imsi etc. keep their
 * telecom-canonical lowercase form.
 *
 * `isDataSlot` / `isVoiceSlot` use `Int` (0/1) to match the original wire
 * format for downstream consumers that may serialize.
 */
data class Slot(
    val slotSn: Int = 0,
    val isDataSlot: Int = 0,
    val isVoiceSlot: Int = 0,

    val mcc: String? = null,
    val mnc: String? = null,
    val iccid: String? = null,
    val imei: String? = null,
    val imsi: String? = null,
    val msisdn: String? = null,

    val datanet: String? = null,
    val voicenet: String? = null,
    val netoperator: String? = null,
    val simoperator: String? = null,

    val cell: Cell = Cell(),
    val ncells: List<Cell> = emptyList(),

    /** What the radio is doing — see [ServingState]. */
    val servingState: ServingState = ServingState.UNKNOWN,

    /**
     * True when [cell] is NOT a registered serving cell but a fallback
     * derived from a neighbor or the modem-wide SignalStrength (searching /
     * unregistered / no-SIM). The UI shows a status banner in this case so
     * the measured signal isn't mistaken for an attached cell.
     */
    val servingFromFallback: Boolean = false,
) {
    fun isCMCC(): Boolean = Operator.fromMccMnc(mcc, mnc) is Operator.CMCC
    fun isCUCC(): Boolean = Operator.fromMccMnc(mcc, mnc) is Operator.CUCC
    fun isCNCC(): Boolean = Operator.fromMccMnc(mcc, mnc) is Operator.CTCC
    fun isCBN(): Boolean = Operator.fromMccMnc(mcc, mnc) is Operator.CBN

    val operator: Operator get() = Operator.fromMccMnc(mcc, mnc)
}
