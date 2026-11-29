package com.cloudorz.openmonitor.core.data.timeline

import com.cloudorz.openmonitor.core.model.fps.SessionEventCategory
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.CellularSnapshot
import com.cloudorz.openmonitor.core.model.signal.ServingState
import com.cloudorz.openmonitor.core.model.thermal.ThermalThrottleLevel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure mapping from the raw sources the session timeline listens to (daemon
 * `CellularEvent` JSON, framework [CellularSnapshot]s, thermal status codes,
 * charger broadcasts, display refresh rate) into [SessionTimelineEvent]s.
 * No Android framework calls — everything here is unit-tested in
 * `SessionTimelineMapperTest`.
 */
object SessionTimelineMapper {

    const val KIND_HANDOVER = "handover"
    const val KIND_RRC_REESTABLISHMENT = "rrc_reestablishment"
    const val KIND_IMS_REGISTRATION = "ims_registration"
    const val KIND_RAT_CHANGE = "rat_change"
    const val KIND_CELL_CHANGE = "cell_change"
    const val KIND_THERMAL_STATUS = "thermal_status"
    const val KIND_CHARGER_CONNECTED = "charger_connected"
    const val KIND_CHARGER_DISCONNECTED = "charger_disconnected"
    const val KIND_REFRESH_RATE = "refresh_rate"

    /** RAT label used while the data slot has no service. */
    const val RAT_NO_SERVICE = "No service"
    const val RAT_EMERGENCY_ONLY = "Emergency only"
    const val RAT_RADIO_OFF = "Radio off"

    private const val MAX_LABEL_LENGTH = 120

    /**
     * Daemon kinds that fire continuously while connected or on every
     * idle ↔ connected cycle (measurement reports, SIBs, paging, capability
     * / security handshakes, RRC setup / release, TAU, bearer and PDU
     * session set-up, the request/complete half of a pair, QMI signal
     * drop / recover). They would bury the chart in markers, so they only
     * make the timeline when they report a failure.
     */
    private val NOISY_DAEMON_KINDS = setOf(
        "lte_rrc_measurement_report",
        "nr_rrc_measurement_report",
        "lte_rrc_system_information",
        "nr_rrc_system_information",
        "lte_rrc_paging",
        "nr_rrc_paging",
        "lte_rrc_ue_capability_enquiry",
        "nr_rrc_ue_capability_enquiry",
        "lte_rrc_security_mode_command",
        "nr_rrc_security_mode_command",
        "lte_rrc_connection_request",
        "lte_rrc_connection_setup",
        "lte_rrc_connection_setup_complete",
        "lte_rrc_connection_release",
        "nr_rrc_setup",
        "nr_rrc_setup_complete",
        "nr_rrc_release",
        "nr_rrc_reconfiguration_complete",
        "lte_security_mode_command",
        "lte_security_mode_complete",
        "nr5g_security_mode_command",
        "nr5g_security_mode_complete",
        "lte_authentication_request",
        "lte_authentication_response",
        "nr5g_authentication_request",
        "nr5g_authentication_response",
        "nr5g_identity_request",
        "nr5g_identity_response",
        "lte_emm_information",
        "lte_esm_information_request",
        "lte_esm_information_response",
        "lte_service_request",
        "nr5g_service_request",
        "lte_tracking_area_update_request",
        "lte_tracking_area_update_accept",
        "lte_pdn_connectivity_request",
        "lte_activate_default_bearer_request",
        "lte_activate_default_bearer_accept",
        "lte_activate_dedicated_bearer_request",
        "lte_activate_dedicated_bearer_accept",
        "nr5g_pdu_session_establish_request",
        "nr5g_pdu_session_establish_accept",
        "nr5g_pdu_session_modification_request",
        "nr5g_pdu_session_release_request",
        "nr5g_pdu_session_release_accept",
        "nr5g_configuration_update_command",
        "nr5g_configuration_update_complete",
        "real_signal_drop",
        "real_signal_recover",
        "other_rrc",
        "other_nas",
    )

    /**
     * QMI (Path-B) diffs the framework tracker already records in every
     * mode — RAT changes and registration / no-service transitions. Keeping
     * both would put two markers on the chart for one event.
     */
    private val DUPLICATE_DAEMON_KINDS = setOf(
        "real_rat_change",
        "real_registration_state_change",
    )

    private val RECONFIGURATION_KINDS = setOf(
        "lte_rrc_connection_reconfiguration",
        "nr_rrc_reconfiguration",
    )

    /**
     * IE names (Hampi's snake_case field names, as the daemon's IE walker
     * emits them) that mark an RRC reconfiguration as a handover: LTE
     * carries `mobilityControlInfo`, NR `reconfigurationWithSync`.
     */
    private val HANDOVER_IE_NAMES = setOf("mobility_control_info", "reconfiguration_with_sync")

    /** Word-boundary "IMS" so "IMSI" in a NAS summary doesn't match. */
    private val IMS_WORD = Regex("""\bims\b""")

    // ---- Daemon cellular events ---------------------------------------------

    /**
     * Map one daemon `CellularEvent` JSON object (the payload of a
     * `CellularEventFrame`) to a timeline event, or null when it's malformed
     * or routine signalling noise. Keeps the daemon's wire kind (so newer
     * `real_*` kinds unknown to the app's `EventKind` enum survive) except
     * where a more specific timeline kind is recognised.
     */
    fun fromDaemonEvent(event: JsonObject): SessionTimelineEvent? {
        val ts = event.primitive("timestamp_ms")?.longOrNull ?: return null
        val kind = event.primitive("kind")?.contentOrNull ?: return null
        val outcome = event.primitive("outcome")?.contentOrNull.orEmpty()
        val rat = event.primitive("rat")?.contentOrNull.orEmpty()
        val summary = event.primitive("summary")?.contentOrNull.orEmpty()
        val source = event.primitive("source")?.contentOrNull.orEmpty()
        val details = event["details"] as? JsonObject
        val timelineKind = classifyDaemonKind(kind, outcome, summary, details) ?: return null
        val detail = buildList {
            if (rat.isNotEmpty() && rat != "unknown") add("rat=$rat")
            if (outcome.isNotEmpty()) add("outcome=$outcome")
            if (source.isNotEmpty()) add("source=$source")
        }.joinToString(" ")
        return SessionTimelineEvent(
            timestamp = ts,
            category = SessionEventCategory.CELLULAR,
            kind = timelineKind,
            // Fixture (demo) rows stay visible but are tagged like the
            // Events tab's "M" badge so they can't pass for real captures.
            label = (if (source == "fixture") "[M] " else "") + summary.ifBlank { kind }.take(MAX_LABEL_LENGTH),
            detail = detail,
        )
    }

    /**
     * Timeline kind for a daemon event, or null to drop it. See
     * [NOISY_DAEMON_KINDS] for what gets filtered.
     */
    internal fun classifyDaemonKind(
        kind: String,
        outcome: String,
        summary: String,
        details: JsonObject?,
    ): String? {
        val lower = summary.lowercase()
        // Re-establishment has no dedicated EventKind; the daemon files it
        // under other_rrc with the message name in the summary.
        if ("reestablishment" in lower) return KIND_RRC_REESTABLISHMENT
        if ("regist" in lower && IMS_WORD.containsMatchIn(lower)) return KIND_IMS_REGISTRATION
        if (kind in RECONFIGURATION_KINDS) {
            return if (isHandover(details)) KIND_HANDOVER else null
        }
        if (kind in DUPLICATE_DAEMON_KINDS) return null
        if (kind in NOISY_DAEMON_KINDS) {
            return if (outcome == "failure") kind.removePrefix("real_") else null
        }
        // Path-B QMI state diffs: real_band_change → band_change etc.
        if (kind.startsWith("real_")) return kind.removePrefix("real_")
        return kind
    }

    /**
     * The daemon flags handovers as `details.handover = true` (it decodes
     * NR's CellGroupConfig containers, which the IE tree leaves as bytes).
     * Without the flag, walk `details.ies` for a handover IE whose value is
     * present: an absent OPTIONAL is serialised as `null` and still emitted
     * as an IE with an `unknown` value, so the bare name proves nothing.
     */
    internal fun isHandover(details: JsonObject?): Boolean {
        if (details == null) return false
        if ((details["handover"] as? JsonPrimitive)?.booleanOrNull == true) return true
        return hasPresentIe(details["ies"], HANDOVER_IE_NAMES)
    }

    private fun hasPresentIe(element: JsonElement?, names: Set<String>): Boolean {
        val ies = element as? JsonArray ?: return false
        for (item in ies) {
            val ie = item as? JsonObject ?: continue
            val value = ie["value"]
            val name = ie.primitive("name")?.contentOrNull
            if (name != null && name in names && isPresentValue(value)) return true
            // Nested IEs live under value = {"kind": "list", "entries": [...]}.
            if (value is JsonObject && hasPresentIe(value["entries"], names)) return true
        }
        return false
    }

    private fun isPresentValue(value: JsonElement?): Boolean = when (value) {
        null, JsonNull -> false
        is JsonObject -> value.primitive("kind")?.contentOrNull != "unknown"
        else -> true
    }

    private fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

    // ---- Framework serving cell / RAT ------------------------------------------

    /**
     * Identity of a serving cell. Fields are nullable because the framework
     * may withhold some of them (location permission, OEM quirks); see
     * [isSameCell] for how partial identities compare.
     */
    data class CellId(
        val type: String,
        val globalId: Long?,
        val pci: Int?,
        val arfcn: Int?,
    )

    /**
     * What the tracker needs from one [CellularSnapshot]: the data slot's
     * RAT label (null = unknown, don't compare) and serving cell (null = none
     * / unknown).
     */
    data class ServingCellState(
        val rat: String?,
        val cell: CellId?,
        val cellLabel: String = "",
    )

    /**
     * Extract the data SIM's serving state. Null while the snapshot carries
     * no usable slot (listeners not attached yet, permission missing, no SIM)
     * so start-up and permission gaps never produce bogus "lost service"
     * markers.
     */
    fun servingCellState(snapshot: CellularSnapshot): ServingCellState? {
        val slot = snapshot.slots.firstOrNull { it.isDataSlot == 1 } ?: snapshot.activeSlot ?: return null
        return when (slot.servingState) {
            ServingState.REGISTERED -> {
                val cell = slot.cell
                ServingCellState(
                    rat = ratLabel(slot.datanet ?: cell.type, snapshot.augmentation?.displayOverride),
                    cell = cellId(cell),
                    cellLabel = cellLabel(cell),
                )
            }
            ServingState.SEARCHING -> ServingCellState(rat = RAT_NO_SERVICE, cell = null)
            ServingState.EMERGENCY -> ServingCellState(rat = RAT_EMERGENCY_ONLY, cell = null)
            ServingState.POWER_OFF -> ServingCellState(rat = RAT_RADIO_OFF, cell = null)
            ServingState.NO_SIM, ServingState.UNKNOWN -> null
        }
    }

    /**
     * Human RAT label from the framework data network type plus the
     * TelephonyDisplayInfo override: LTE with an NR override is EN-DC (NSA),
     * a plain NR network type is SA.
     */
    internal fun ratLabel(networkType: String?, displayOverride: String?): String? {
        val base = networkType?.takeIf { it.isNotBlank() && it != "UNKNOWN" } ?: return null
        return when {
            base == "LTE" && displayOverride?.startsWith("NR") == true -> "LTE+NR NSA"
            base == "NR" -> "NR SA"
            else -> base
        }
    }

    internal fun cellId(cell: Cell): CellId? {
        val type = cell.type ?: return null
        val id = when (type) {
            "NR" -> CellId(type, cell.nci, cell.nrPci, cell.nrarfcn)
            "LTE" -> CellId(type, cell.eci?.toLong(), cell.pci, cell.earfcn)
            "GSM" -> CellId(type, cell.ci?.toLong(), cell.bsic, cell.arfcn)
            "WCDMA", "TDSCDMA" -> CellId(type, cell.ci?.toLong(), cell.psc, cell.uarfcn)
            "CDMA" -> CellId(type, cell.bid?.toLong(), null, null)
            else -> return null
        }
        return id.takeIf { it.globalId != null || it.pci != null || it.arfcn != null }
    }

    /**
     * Same cell unless a field both sides know differs. A field that only one
     * side reports (e.g. the ECI briefly withheld) is not a change.
     */
    internal fun isSameCell(a: CellId, b: CellId): Boolean {
        if (a.type != b.type) return false
        fun <T> differs(x: T?, y: T?) = x != null && y != null && x != y
        return !differs(a.globalId, b.globalId) && !differs(a.pci, b.pci) && !differs(a.arfcn, b.arfcn)
    }

    internal fun cellLabel(cell: Cell): String = when (cell.type) {
        "NR" -> listOfNotNull(
            "NR",
            cell.nrPci?.let { "PCI $it" },
            cell.nrarfcn?.let { "ARFCN $it" },
        ).joinToString(" ")
        "LTE" -> listOfNotNull(
            "LTE",
            cell.pci?.let { "PCI $it" },
            cell.earfcn?.let { "EARFCN $it" },
        ).joinToString(" ")
        else -> cell.getIdentity()
    }

    // ---- Thermal / charger / refresh rate ----------------------------------

    /** THERMAL_STATUS_* transition, or null when either side is unknown or unchanged. */
    fun thermalChange(timestamp: Long, previous: Int?, current: Int?): SessionTimelineEvent? {
        if (previous == null || current == null || previous == current) return null
        val from = ThermalThrottleLevel.fromCode(previous)
        val to = ThermalThrottleLevel.fromCode(current)
        return SessionTimelineEvent(
            timestamp = timestamp,
            category = SessionEventCategory.THERMAL,
            kind = KIND_THERMAL_STATUS,
            label = "${from.name} → ${to.name}",
            detail = "status=$current",
        )
    }

    /**
     * Charger transition from two successive `BatteryManager.EXTRA_PLUGGED`
     * values (0 = on battery). Null when unchanged or not yet primed. A
     * switch between two plug types (AC → wireless) counts as a plug-in.
     */
    fun chargerChange(timestamp: Long, previousPlug: Int?, currentPlug: Int): SessionTimelineEvent? {
        if (previousPlug == null || previousPlug == currentPlug) return null
        if (currentPlug == 0) {
            return SessionTimelineEvent(
                timestamp = timestamp,
                category = SessionEventCategory.CHARGER,
                kind = KIND_CHARGER_DISCONNECTED,
                label = "Charger unplugged",
            )
        }
        val type = plugTypeLabel(currentPlug)
        return SessionTimelineEvent(
            timestamp = timestamp,
            category = SessionEventCategory.CHARGER,
            kind = KIND_CHARGER_CONNECTED,
            label = if (type != null) "Charger plugged ($type)" else "Charger plugged",
            detail = "plugged=$currentPlug",
        )
    }

    /**
     * `BatteryManager.EXTRA_PLUGGED` → label. Literal values (AC=1, USB=2,
     * WIRELESS=4, DOCK=8) because BATTERY_PLUGGED_DOCK is API 33.
     */
    internal fun plugTypeLabel(plugType: Int): String? = when (plugType) {
        1 -> "AC"
        2 -> "USB"
        4 -> "Wireless"
        8 -> "Dock"
        else -> null
    }

    /** Refresh-rate transition in whole Hz, or null when unchanged / not yet primed. */
    fun refreshRateChange(timestamp: Long, previousHz: Int?, currentHz: Int): SessionTimelineEvent? {
        if (previousHz == null || previousHz <= 0 || currentHz <= 0 || previousHz == currentHz) return null
        return SessionTimelineEvent(
            timestamp = timestamp,
            category = SessionEventCategory.REFRESH_RATE,
            kind = KIND_REFRESH_RATE,
            label = "$previousHz Hz → $currentHz Hz",
        )
    }
}

/**
 * Turns a stream of [SessionTimelineMapper.ServingCellState]s into RAT and
 * serving-cell change events. The first known value only primes the tracker
 * — a recording never starts with a marker for the state it was already in.
 */
class CellularTimelineTracker {
    private var lastRat: String? = null
    private var lastCell: SessionTimelineMapper.CellId? = null
    private var lastCellLabel: String = ""

    fun onState(timestamp: Long, state: SessionTimelineMapper.ServingCellState?): List<SessionTimelineEvent> {
        if (state == null) return emptyList()
        val out = mutableListOf<SessionTimelineEvent>()

        val rat = state.rat
        if (rat != null) {
            val previous = lastRat
            if (previous != null && previous != rat) {
                out += SessionTimelineEvent(
                    timestamp = timestamp,
                    category = SessionEventCategory.RAT_CHANGE,
                    kind = SessionTimelineMapper.KIND_RAT_CHANGE,
                    label = "$previous → $rat",
                )
            }
            lastRat = rat
        }

        // A null cell (no service) keeps the last one: when service comes
        // back on the same cell that's not a cell change — the RAT marker
        // already covers the outage.
        val cell = state.cell
        if (cell != null) {
            val previous = lastCell
            if (previous != null && !SessionTimelineMapper.isSameCell(previous, cell)) {
                out += SessionTimelineEvent(
                    timestamp = timestamp,
                    category = SessionEventCategory.CELL_CHANGE,
                    kind = SessionTimelineMapper.KIND_CELL_CHANGE,
                    label = "${lastCellLabel.ifBlank { previous.type }} → ${state.cellLabel.ifBlank { cell.type }}",
                    detail = listOfNotNull(
                        cell.globalId?.let { "id=$it" },
                        cell.pci?.let { "pci=$it" },
                        cell.arfcn?.let { "arfcn=$it" },
                    ).joinToString(" "),
                )
            }
            lastCell = cell
            lastCellLabel = state.cellLabel
        }
        return out
    }
}

/**
 * Debounces display refresh-rate samples: LTPO / VRR panels can bounce
 * (120 → 60 → 120 Hz) every second, which would put a marker on every poll.
 * A new rate only becomes a transition once it has held for [minHoldMs];
 * the event is stamped when the rate first appeared. Feed every observed
 * rate to [onSample], then call [onSettled] once the hold time has passed
 * without a newer sample. The first rate only primes the debouncer.
 */
class RefreshRateDebouncer(private val minHoldMs: Long = DEFAULT_MIN_HOLD_MS) {
    companion object {
        const val DEFAULT_MIN_HOLD_MS = 2_000L
    }

    private var committedHz: Int? = null
    private var pendingHz: Int? = null
    private var pendingSince = 0L

    fun onSample(timestamp: Long, hz: Int) {
        if (hz <= 0) return
        if (committedHz == null) {
            committedHz = hz
            return
        }
        when (hz) {
            // Bounced back before the new rate settled: no transition.
            committedHz -> pendingHz = null
            pendingHz -> Unit
            else -> {
                pendingHz = hz
                pendingSince = timestamp
            }
        }
    }

    /** The settled transition, or null while nothing pending has held long enough. */
    fun onSettled(now: Long): SessionTimelineEvent? {
        val pending = pendingHz ?: return null
        if (now - pendingSince < minHoldMs) return null
        val event = SessionTimelineMapper.refreshRateChange(pendingSince, committedHz, pending)
        committedHz = pending
        pendingHz = null
        return event
    }
}

/** Maps event timestamps onto the FPS charts' x axis (frame-record index). */
object SessionTimelineAxis {
    /** Events this far outside the recorded frames still snap to the edge. */
    const val DEFAULT_EDGE_TOLERANCE_MS = 3_000L

    /**
     * Fractional record index for [timestamp], linearly interpolated between
     * the two frame records around it, so a marker lands exactly where the
     * same instant falls on the charts (whose x is the record index, see
     * `VicoLineChart`). [frameTimestamps] must be ascending. Null when the
     * event is further than [edgeToleranceMs] outside the recorded range.
     */
    fun toChartX(
        frameTimestamps: List<Long>,
        timestamp: Long,
        edgeToleranceMs: Long = DEFAULT_EDGE_TOLERANCE_MS,
    ): Double? {
        if (frameTimestamps.isEmpty()) return null
        val first = frameTimestamps.first()
        val last = frameTimestamps.last()
        if (timestamp < first - edgeToleranceMs || timestamp > last + edgeToleranceMs) return null
        if (timestamp <= first) return 0.0
        if (timestamp >= last) return (frameTimestamps.size - 1).toDouble()
        var lo = 0
        var hi = frameTimestamps.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (frameTimestamps[mid] <= timestamp) lo = mid else hi = mid
        }
        val t0 = frameTimestamps[lo]
        val t1 = frameTimestamps[hi]
        val fraction = if (t1 > t0) (timestamp - t0).toDouble() / (t1 - t0) else 0.0
        return lo + fraction
    }
}

/** The "Session Events" section appended to the FPS session CSV export. */
object SessionTimelineCsv {
    const val SECTION_TITLE = "Session Events"
    const val HEADER = "timestamp,offset(s),category,kind,label,detail"

    /**
     * Append a blank separator line, the section title, the header and one
     * row per event. Writes nothing when [events] is empty so sessions
     * without events export exactly as before. Offsets are seconds from
     * [sessionStartMs] (the first frame record's timestamp).
     */
    fun appendSection(out: Appendable, events: List<SessionTimelineEvent>, sessionStartMs: Long) {
        if (events.isEmpty()) return
        out.append('\n')
        out.append(SECTION_TITLE).append('\n')
        out.append(HEADER).append('\n')
        for (e in events) {
            val offset = String.format(java.util.Locale.ROOT, "%.1f", (e.timestamp - sessionStartMs) / 1000.0)
            out.append(e.timestamp.toString()).append(',')
                .append(offset).append(',')
                .append(escape(e.category.storageName)).append(',')
                .append(escape(e.kind)).append(',')
                .append(escape(e.label)).append(',')
                .append(escape(e.detail)).append('\n')
        }
    }

    /** RFC 4180 quoting: wrap in quotes when the field has a comma, quote or newline. */
    fun escape(field: String): String =
        if (field.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + field.replace("\"", "\"\"") + "\""
        } else {
            field
        }
}
