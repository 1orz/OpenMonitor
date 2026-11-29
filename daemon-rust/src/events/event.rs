//! `CellularEvent` — the canonical row type for the events timeline UI.
//!
//! Keep variants flat (one per high-value transition). Detail bags use a
//! `details: serde_json::Value` so we can add new fields without breaking
//! the IPC wire format. The `category` and `outcome` enums drive UI
//! grouping / colouring (success / failure / informational).

use serde::{Deserialize, Serialize};

/// Source RAT for the event. Filters the events tab.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Rat {
    Lte,
    Nr5g,
    /// Used when the event doesn't belong to a specific RAT (e.g. RRC
    /// release where we lost track).
    Unknown,
}

/// Top-level grouping shown as a chip in the events tab.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EventCategory {
    /// NAS layer (EMM / ESM / 5GMM / 5GSM).
    Nas,
    /// RRC layer (connection management).
    Rrc,
    /// Paging / cell-level events.
    Cell,
    /// Anything not in the above buckets (informational).
    Other,
}

/// Whether the event represents a success, a failure, or just a step
/// along the way. UI uses this for colouring (green/red/grey).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EventOutcome {
    /// A successful transition (Attach Accept, Setup Complete, …).
    Success,
    /// A failure / reject (Attach Reject, Setup Failure).
    Failure,
    /// An in-flight request or informational message
    /// (Attach Request, Measurement Report, …).
    InProgress,
}

/// One high-level event. `kind` is a stable identifier (matches the
/// `EventKind` enum below); `details` is a free-form JSON object the UI
/// renders as key/value rows.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CellularEvent {
    /// Wall-clock epoch millis the underlying record was received.
    pub timestamp_ms: i64,
    /// RAT the event originated on.
    pub rat: Rat,
    pub category: EventCategory,
    pub outcome: EventOutcome,
    /// Stable kind identifier — see [`EventKind`].
    pub kind: EventKind,
    /// Human-readable one-line summary for the events list.
    pub summary: String,
    /// Optional structured details (cause code, IMSI redacted, TAC, etc.).
    /// JSON object, never null — empty object `{}` if no details apply.
    pub details: serde_json::Value,
    /// Provenance tag — drives the "M" badge in the App.
    ///
    /// * `"fixture"`  — synthesised via fake DIAG records (unit/demo).
    /// * `"diag"`     — derived from a real SEQPACKET diag-router record.
    /// * `"qmi"`      — emitted by the QMI indication state-diff worker
    ///                  (always a real modem source).
    ///
    /// `#[serde(default)]` so daemon builds that pre-date this field
    /// continue to deserialize cleanly (defaults to empty string; the
    /// App treats anything other than `"fixture"` as real).
    #[serde(default)]
    pub source: String,
}

/// Enumerated event kinds. Add variants here when new sequences are
/// recognised. The `#[serde(rename_all = "snake_case")]` keeps the wire
/// format readable from Kotlin.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EventKind {
    // ---- LTE NAS (EMM) ----
    LteAttachRequest,
    LteAttachAccept,
    LteAttachReject,
    LteAttachComplete,
    LteDetachRequest,
    LteDetachAccept,
    LteServiceRequest,
    LteServiceReject,
    LteTrackingAreaUpdateRequest,
    LteTrackingAreaUpdateAccept,
    LteTrackingAreaUpdateReject,
    LteAuthenticationRequest,
    LteAuthenticationResponse,
    LteAuthenticationFailure,
    LteSecurityModeCommand,
    LteSecurityModeComplete,
    LteSecurityModeReject,
    LteEmmInformation,

    // ---- LTE NAS (ESM) ----
    LtePdnConnectivityRequest,
    LtePdnConnectivityReject,
    LteActivateDefaultBearerRequest,
    LteActivateDefaultBearerAccept,
    LteActivateDedicatedBearerRequest,
    LteActivateDedicatedBearerAccept,
    LteEsmInformationRequest,
    LteEsmInformationResponse,

    // ---- 5G NAS (5GMM) ----
    Nr5gRegistrationRequest,
    Nr5gRegistrationAccept,
    Nr5gRegistrationReject,
    Nr5gRegistrationComplete,
    Nr5gDeregistrationRequest,
    Nr5gDeregistrationAccept,
    Nr5gServiceRequest,
    Nr5gServiceReject,
    Nr5gAuthenticationRequest,
    Nr5gAuthenticationResponse,
    Nr5gAuthenticationFailure,
    Nr5gSecurityModeCommand,
    Nr5gSecurityModeComplete,
    Nr5gIdentityRequest,
    Nr5gIdentityResponse,
    Nr5gConfigurationUpdateCommand,
    Nr5gConfigurationUpdateComplete,

    // ---- 5G NAS (5GSM) ----
    Nr5gPduSessionEstablishRequest,
    Nr5gPduSessionEstablishAccept,
    Nr5gPduSessionEstablishReject,
    Nr5gPduSessionModificationRequest,
    Nr5gPduSessionReleaseRequest,
    Nr5gPduSessionReleaseAccept,

    // ---- RRC (LTE + NR) ----
    LteRrcConnectionRequest,
    LteRrcConnectionSetup,
    LteRrcConnectionSetupComplete,
    LteRrcConnectionReconfiguration,
    LteRrcConnectionRelease,
    LteRrcSecurityModeCommand,
    LteRrcUeCapabilityEnquiry,
    LteRrcMeasurementReport,
    LteRrcSystemInformation,
    LteRrcPaging,

    NrRrcSetup,
    NrRrcSetupComplete,
    NrRrcReconfiguration,
    NrRrcReconfigurationComplete,
    NrRrcRelease,
    NrRrcSecurityModeCommand,
    NrRrcUeCapabilityEnquiry,
    NrRrcMeasurementReport,
    NrRrcSystemInformation,
    NrRrcPaging,

    // ---- Catch-all so the UI never misses a row ----
    /// An EMM / ESM / 5GMM / 5GSM message we recognised by name but
    /// haven't pulled into its own EventKind variant yet. The
    /// `summary` field carries the spec name.
    OtherNas,
    /// A non-Reconfiguration RRC message — covers MCCH / BCCH /
    /// MibConfig / SidelinkUEInformation etc.
    OtherRrc,

    // ---- Real QMI-indication-sourced events (Path B) ----
    //
    // These are emitted by `events::qmi_state::QmiStateTracker` after
    // diffing successive `DiagSession::subscribe_indications()` payloads.
    // Distinguished from the DIAG-log-derived events above by the `real_`
    // prefix; the App treats them as the same wire shape but tags them
    // with a different source badge.
    /// LTE / NR service status flipped (e.g. attached → searching).
    RealRegistrationStateChange,
    /// `serving_plmn` string changed.
    RealPlmnChange,
    /// Active RAT changed (LTE-only ↔ ENDC NSA ↔ NR5G SA, etc.).
    RealRatChange,
    /// LTE RSRP dropped more than 8 dB since the last sample.
    RealSignalDrop,
    /// LTE RSRP recovered more than 8 dB since the last sample.
    RealSignalRecover,
    /// `rf_band` reported a new active band on the LTE / NR5G chain.
    RealBandChange,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_kind_round_trip() {
        let ev = CellularEvent {
            timestamp_ms: 1_700_000_000_000,
            rat: Rat::Lte,
            category: EventCategory::Nas,
            outcome: EventOutcome::Failure,
            kind: EventKind::LteAttachReject,
            summary: "Attach reject (#15 No suitable cells)".into(),
            details: serde_json::json!({ "cause": 15 }),
            source: "diag".into(),
        };
        let j = serde_json::to_string(&ev).unwrap();
        assert!(j.contains("lte_attach_reject"), "got {j}");
        assert!(j.contains("\"cause\":15"), "got {j}");
        assert!(j.contains("\"source\":\"diag\""), "got {j}");
        let back: CellularEvent = serde_json::from_str(&j).unwrap();
        assert_eq!(back.kind, EventKind::LteAttachReject);
        assert_eq!(back.outcome, EventOutcome::Failure);
        assert_eq!(back.source, "diag");
    }

    #[test]
    fn source_defaults_when_missing_in_json() {
        // Older daemon builds (pre-source-field) must still deserialize.
        let raw = r#"{
            "timestamp_ms": 1,
            "rat": "lte",
            "category": "nas",
            "outcome": "in_progress",
            "kind": "lte_attach_request",
            "summary": "x",
            "details": {}
        }"#;
        let ev: CellularEvent = serde_json::from_str(raw).unwrap();
        assert_eq!(ev.source, "");
    }
}
