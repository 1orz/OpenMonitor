package com.cloudorz.openmonitor.core.model.events

import kotlinx.serialization.json.JsonObject

/**
 * Source RAT for an event. Filters the events tab. Mirrors the daemon
 * `events::Rat` enum (`daemon-rust/src/events/event.rs`); the wire format
 * uses `snake_case` so the on-wire values are `lte` / `nr5g` / `unknown`.
 *
 * Kept distinct from `core.model.signaling.Rat` because that one carries
 * a per-direction display glyph this event row doesn't need.
 */
enum class EventRat(val displayLabel: String, val wireName: String) {
    LTE("LTE", "lte"),
    NR5G("5G", "nr5g"),
    UNKNOWN("?", "unknown"),
}

/**
 * Top-level grouping shown as a filter chip in the events tab. Maps
 * 1:1 to daemon `events::EventCategory`. The chip-row only surfaces
 * NAS / RRC / Cell — `Other` is rendered as a row but doesn't get its
 * own chip because it's a catch-all bucket.
 */
enum class EventCategory(val wireName: String) {
    NAS("nas"),
    RRC("rrc"),
    CELL("cell"),
    OTHER("other"),
}

/**
 * Whether the event represents a success, a failure, or just an
 * in-flight step. Drives the leading colour-bar on each row
 * (green / red / grey).
 */
enum class EventOutcome(val wireName: String) {
    SUCCESS("success"),
    FAILURE("failure"),
    IN_PROGRESS("in_progress"),
}

/**
 * Stable event-kind identifier. Mirrors daemon `events::EventKind` byte
 * for byte; new variants on the Rust side must be added here too or the
 * mapper falls back to [OTHER_NAS] / [OTHER_RRC] for the row's spec name.
 *
 * Kept as a flat enum (not sealed) because (a) Kotlin enums round-trip
 * via [valueOf] cleanly from the wire `snake_case` strings, and (b) the
 * UI only needs the stable identifier — display labels are derived from
 * [CellularEvent.summary] which the daemon already formats.
 */
@Suppress("EnumNaming")
enum class EventKind(val wireName: String) {
    // ---- LTE NAS (EMM) ----
    LTE_ATTACH_REQUEST("lte_attach_request"),
    LTE_ATTACH_ACCEPT("lte_attach_accept"),
    LTE_ATTACH_REJECT("lte_attach_reject"),
    LTE_ATTACH_COMPLETE("lte_attach_complete"),
    LTE_DETACH_REQUEST("lte_detach_request"),
    LTE_DETACH_ACCEPT("lte_detach_accept"),
    LTE_SERVICE_REQUEST("lte_service_request"),
    LTE_SERVICE_REJECT("lte_service_reject"),
    LTE_TRACKING_AREA_UPDATE_REQUEST("lte_tracking_area_update_request"),
    LTE_TRACKING_AREA_UPDATE_ACCEPT("lte_tracking_area_update_accept"),
    LTE_TRACKING_AREA_UPDATE_REJECT("lte_tracking_area_update_reject"),
    LTE_AUTHENTICATION_REQUEST("lte_authentication_request"),
    LTE_AUTHENTICATION_RESPONSE("lte_authentication_response"),
    LTE_AUTHENTICATION_FAILURE("lte_authentication_failure"),
    LTE_SECURITY_MODE_COMMAND("lte_security_mode_command"),
    LTE_SECURITY_MODE_COMPLETE("lte_security_mode_complete"),
    LTE_SECURITY_MODE_REJECT("lte_security_mode_reject"),
    LTE_EMM_INFORMATION("lte_emm_information"),

    // ---- LTE NAS (ESM) ----
    LTE_PDN_CONNECTIVITY_REQUEST("lte_pdn_connectivity_request"),
    LTE_PDN_CONNECTIVITY_REJECT("lte_pdn_connectivity_reject"),
    LTE_ACTIVATE_DEFAULT_BEARER_REQUEST("lte_activate_default_bearer_request"),
    LTE_ACTIVATE_DEFAULT_BEARER_ACCEPT("lte_activate_default_bearer_accept"),
    LTE_ACTIVATE_DEDICATED_BEARER_REQUEST("lte_activate_dedicated_bearer_request"),
    LTE_ACTIVATE_DEDICATED_BEARER_ACCEPT("lte_activate_dedicated_bearer_accept"),
    LTE_ESM_INFORMATION_REQUEST("lte_esm_information_request"),
    LTE_ESM_INFORMATION_RESPONSE("lte_esm_information_response"),

    // ---- 5G NAS (5GMM) ----
    NR5G_REGISTRATION_REQUEST("nr5g_registration_request"),
    NR5G_REGISTRATION_ACCEPT("nr5g_registration_accept"),
    NR5G_REGISTRATION_REJECT("nr5g_registration_reject"),
    NR5G_REGISTRATION_COMPLETE("nr5g_registration_complete"),
    NR5G_DEREGISTRATION_REQUEST("nr5g_deregistration_request"),
    NR5G_DEREGISTRATION_ACCEPT("nr5g_deregistration_accept"),
    NR5G_SERVICE_REQUEST("nr5g_service_request"),
    NR5G_SERVICE_REJECT("nr5g_service_reject"),
    NR5G_AUTHENTICATION_REQUEST("nr5g_authentication_request"),
    NR5G_AUTHENTICATION_RESPONSE("nr5g_authentication_response"),
    NR5G_AUTHENTICATION_FAILURE("nr5g_authentication_failure"),
    NR5G_SECURITY_MODE_COMMAND("nr5g_security_mode_command"),
    NR5G_SECURITY_MODE_COMPLETE("nr5g_security_mode_complete"),
    NR5G_IDENTITY_REQUEST("nr5g_identity_request"),
    NR5G_IDENTITY_RESPONSE("nr5g_identity_response"),
    NR5G_CONFIGURATION_UPDATE_COMMAND("nr5g_configuration_update_command"),
    NR5G_CONFIGURATION_UPDATE_COMPLETE("nr5g_configuration_update_complete"),

    // ---- 5G NAS (5GSM) ----
    NR5G_PDU_SESSION_ESTABLISH_REQUEST("nr5g_pdu_session_establish_request"),
    NR5G_PDU_SESSION_ESTABLISH_ACCEPT("nr5g_pdu_session_establish_accept"),
    NR5G_PDU_SESSION_ESTABLISH_REJECT("nr5g_pdu_session_establish_reject"),
    NR5G_PDU_SESSION_MODIFICATION_REQUEST("nr5g_pdu_session_modification_request"),
    NR5G_PDU_SESSION_RELEASE_REQUEST("nr5g_pdu_session_release_request"),
    NR5G_PDU_SESSION_RELEASE_ACCEPT("nr5g_pdu_session_release_accept"),

    // ---- RRC (LTE + NR) ----
    LTE_RRC_CONNECTION_REQUEST("lte_rrc_connection_request"),
    LTE_RRC_CONNECTION_SETUP("lte_rrc_connection_setup"),
    LTE_RRC_CONNECTION_SETUP_COMPLETE("lte_rrc_connection_setup_complete"),
    LTE_RRC_CONNECTION_RECONFIGURATION("lte_rrc_connection_reconfiguration"),
    LTE_RRC_CONNECTION_RELEASE("lte_rrc_connection_release"),
    LTE_RRC_SECURITY_MODE_COMMAND("lte_rrc_security_mode_command"),
    LTE_RRC_UE_CAPABILITY_ENQUIRY("lte_rrc_ue_capability_enquiry"),
    LTE_RRC_MEASUREMENT_REPORT("lte_rrc_measurement_report"),
    LTE_RRC_SYSTEM_INFORMATION("lte_rrc_system_information"),
    LTE_RRC_PAGING("lte_rrc_paging"),

    NR_RRC_SETUP("nr_rrc_setup"),
    NR_RRC_SETUP_COMPLETE("nr_rrc_setup_complete"),
    NR_RRC_RECONFIGURATION("nr_rrc_reconfiguration"),
    NR_RRC_RECONFIGURATION_COMPLETE("nr_rrc_reconfiguration_complete"),
    NR_RRC_RELEASE("nr_rrc_release"),
    NR_RRC_SECURITY_MODE_COMMAND("nr_rrc_security_mode_command"),
    NR_RRC_UE_CAPABILITY_ENQUIRY("nr_rrc_ue_capability_enquiry"),
    NR_RRC_MEASUREMENT_REPORT("nr_rrc_measurement_report"),
    NR_RRC_SYSTEM_INFORMATION("nr_rrc_system_information"),
    NR_RRC_PAGING("nr_rrc_paging"),

    // ---- Catch-all so the UI never misses a row ----
    OTHER_NAS("other_nas"),
    OTHER_RRC("other_rrc"),
    ;

    companion object {
        private val byWire: Map<String, EventKind> by lazy {
            entries.associateBy { it.wireName }
        }

        /** Look up an [EventKind] by its on-wire `snake_case` name. */
        fun fromWire(name: String): EventKind? = byWire[name]
    }
}

/**
 * One high-level cellular event surfaced by the daemon's event
 * recogniser. Mirrors `daemon-rust/src/events/event.rs::CellularEvent`.
 * `details` is kept as a raw [JsonObject] so the UI can render unknown
 * keys without forcing every new field through a typed schema migration.
 */
data class CellularEvent(
    /** Wall-clock epoch millis the underlying record was received. */
    val timestampMs: Long,
    val rat: EventRat,
    val category: EventCategory,
    val outcome: EventOutcome,
    val kind: EventKind,
    /** Human-readable one-line summary for the events list. */
    val summary: String,
    /** Structured details bag (cause codes, redacted IMSI, TAC, …). */
    val details: JsonObject,
    /**
     * Provenance tag from daemon `CellularEvent.source`. `"fixture"`
     * marks events derived from synthesised DIAG records (UI renders
     * an "M" mock badge); `"diag"` / `"qmi"` / any other non-empty
     * string marks real-modem captures. Null when the daemon predates
     * the field (treated as real).
     */
    val source: String? = null,
) {
    /**
     * Stable identity for `LazyColumn` keys. Under high-throughput strace-tap
     * bursts the daemon can emit multiple events in the same millisecond
     * with the same `kind` and an identical short `summary` (e.g.
     * `other_rrc` with summary "RRC frame received"). Same-string
     * `summary.hashCode()` collisions then crash LazyColumn with
     * `IllegalArgumentException: Key … was already used`. We mix in
     * `details` (the JSON payload that varies per event), `rat`,
     * `category`, `outcome` to add entropy. The ViewModel still dedupes
     * by id as defense in depth.
     */
    val id: String
        get() = "$timestampMs-${kind.wireName}-${summary.hashCode()}-${details.hashCode()}-${rat.name}-${category.name}-${outcome.name}"

    /**
     * Whether this row was synthesised (fixture / demo) rather than
     * captured from a real modem. Drives the "M" mock badge in the
     * events row composable.
     */
    val isMock: Boolean
        get() = source == "fixture"
}
