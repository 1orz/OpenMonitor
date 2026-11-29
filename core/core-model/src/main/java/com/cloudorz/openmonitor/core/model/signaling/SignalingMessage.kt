package com.cloudorz.openmonitor.core.model.signaling

/**
 * Radio Access Technology a [SignalingMessage] was captured on. Every
 * RRC/NAS frame is tagged with this so the UI can tint LTE vs NR rows; the
 * set includes the legacy 2G/3G families for completeness.
 *
 * Kept distinct from `core.model.signal.RatType` because the signaling
 * stream is sampled by the daemon DIAG decoder, whereas the live cell list
 * comes from `TelephonyManager`. The two paths report different identifier
 * sets (DIAG has no notion of CDMA-EVDO split, the AOSP API has no notion
 * of "DL_DCCH"), so we deliberately don't share an enum.
 */
enum class Rat(val displayLabel: String) {
    LTE("LTE"),
    NR5G("5G"),
    GSM("GSM"),
    WCDMA("3G"),
    UNKNOWN("?"),
}

/** Uplink (UE -> network) or Downlink (network -> UE) direction of a PDU. */
enum class Direction(val arrowGlyph: String) {
    UPLINK("↑"),     // ↑
    DOWNLINK("↓"),   // ↓
    UNKNOWN("·"),
}

/**
 * RRC/NAS logical channel a PDU was carried on. Mirrors 3GPP TS 36.331
 * (LTE) and TS 38.331 (NR) names verbatim so the UI label matches the
 * spec — easier when cross-referencing with a Wireshark capture.
 *
 * The NAS pseudo-channel covers EMM/ESM (LTE NAS) and 5GMM/5GSM (5G NAS)
 * messages which ride over UL_DCCH / DL_DCCH at the RRC layer but render
 * to users as their own protocol family.
 */
enum class RrcChannel(val displayName: String) {
    UL_CCCH("UL_CCCH"),
    UL_DCCH("UL_DCCH"),
    DL_CCCH("DL_CCCH"),
    DL_DCCH("DL_DCCH"),
    BCCH_BCH("BCCH_BCH"),
    BCCH_DL_SCH("BCCH_DL_SCH"),
    PCCH("PCCH"),
    MCCH("MCCH"),
    NAS("NAS"),
    IMS("SIP"),
    UNKNOWN("?"),
}

/**
 * Reference to the serving cell at the moment a [SignalingMessage] was
 * sampled. Lightweight by design — only the identifiers the UI needs to
 * group frames; the full signal-strength block lives in `CellularSnapshot`.
 */
data class CellRef(
    val pci: Int,
    val arfcn: Int,
    val rat: Rat,
)

/**
 * A single decoded (or partially-decoded) RRC / NAS PDU surfaced by the
 * daemon DIAG decoder. The hex blob is always populated; [decodedJson] is
 * filled in once the ASN.1 decoder lands (Phase 3.2 / 3.3 in the parity
 * plan). Until then the UI shows the hex + heuristic message-name only.
 *
 * Timestamps are epoch millis (UTC) so the UI can format them with the
 * device-local zone via `DateFormat`. The daemon-side qclock value is
 * deliberately discarded — it isn't comparable across modem reboots and
 * a UI that wants relative ordering can subtract host timestamps.
 */
data class SignalingMessage(
    val timestamp: Long,
    val rat: Rat,
    val direction: Direction,
    val channel: RrcChannel,
    val logCode: Int,
    val logCodeName: String,
    val cell: CellRef,
    val pduHex: String,
    val pduLengthBytes: Int,
    val messageName: String? = null,
    val decodedJson: String? = null,
    /**
     * Provenance tag passed through from the daemon's
     * `DiagLogRecord.source` field. `"fixture"` for synthesised records
     * (Cellular tab uses this to render an "M" mock badge); `"diag"` or
     * any other non-empty string for real modem captures; null when the
     * daemon predates the field (treated as real).
     */
    val source: String? = null,
    /**
     * True when the daemon flagged this RRC frame as encrypted (8 Elite /
     * X80 firmware ciphers a subset of signalling). The row renders a 🔒
     * badge so the user knows the PDU body is opaque — distinct from a
     * "decode failed" raw row.
     */
    val encrypted: Boolean = false,
) {
    /**
     * Stable identity for `LazyColumn` keys. At 500+ frames/sec, multiple
     * frames legitimately share a
     * timestamp + log_code + leading PDU bytes (especially short repetitive
     * frames like 0xB1B2 PHY measurements), so the previous 16-char prefix
     * collided. We now include the full PDU length + full PDU hex + cell
     * info — collisions only occur on byte-identical duplicate frames,
     * which is the contract for stable keys anyway.
     */
    val id: String
        get() = "$timestamp-${logCode.toString(16)}-$pduLengthBytes-${pduHex.hashCode().toString(16)}-${cell.pci}-${cell.arfcn}"

    /** Convenience: 0xB0C0-style hex render of the log code for the UI. */
    val logCodeHex: String
        get() = "0x" + logCode.toString(16).uppercase().padStart(4, '0')

    /**
     * Whether this row was synthesised (fixture / demo) rather than
     * captured from a real modem. Drives the "M" mock badge in the
     * signaling row composable.
     */
    val isMock: Boolean
        get() = source == "fixture"
}
