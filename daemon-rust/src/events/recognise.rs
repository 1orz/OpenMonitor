//! Map one `DiagLogRecord` to zero-or-one `CellularEvent`.
//!
//! Stateless dispatcher — every interesting NAS / RRC `Decoded` variant
//! produces an event the moment it's seen. Sequence-tracked events (RACH
//! attempt → response, intra-LTE handover, PDU session multi-step) are a
//! later pass; this commit just makes each individual message visible
//! as a row in the events timeline.
//!
//! The recogniser is on the hot path (every signaling frame goes through
//! here), but the work is constant-time string matching on `msg_name` /
//! `channel`. No allocations beyond the produced `summary` String.

use crate::decoded_ie::IeValue;
use crate::diag_log::{Decoded, DiagLogRecord, DiagSource, Direction};

use super::event::{CellularEvent, EventCategory, EventKind, EventOutcome, Rat};

/// Map a `DiagSource` to the App-visible provenance tag attached to
/// every event ([`CellularEvent::source`]). Synthesised fixtures get
/// `"fixture"` (the App renders an "M" badge for these); real
/// SEQPACKET-sourced records get `"diag"`.
fn source_tag(source: DiagSource) -> &'static str {
    match source {
        DiagSource::Fixture => "fixture",
        DiagSource::DiagRouterSeqpacket => "diag",
    }
}

/// Try to map a record to a single event. Returns `None` when the record
/// doesn't carry a recognised top-level message (e.g. raw / pure metadata
/// / unknown channel).
pub fn recognise(record: &DiagLogRecord) -> Option<CellularEvent> {
    let decoded = record.decoded.as_ref()?;
    let tag = source_tag(record.source);
    let mut ev = match decoded {
        Decoded::LteRrcOta { channel, pdu_hex, ies, .. } => {
            recognise_lte_rrc(record.received_at_ms, channel, pdu_hex, ies)
        }
        Decoded::Nr5gRrcOta { channel, pdu_hex, ies, .. } => {
            recognise_nr_rrc(record.received_at_ms, channel, pdu_hex, ies)
        }
        Decoded::LteEmmPlain { direction, msg_name, ies, .. } => {
            recognise_lte_emm(record.received_at_ms, *direction, msg_name, ies)
        }
        Decoded::LteEsmPlain { direction, msg_name, ies, .. } => {
            recognise_lte_esm(record.received_at_ms, *direction, msg_name, ies)
        }
        Decoded::Nr5gmmPlain { direction, msg_name, ies, .. } => {
            recognise_nr_5gmm(record.received_at_ms, *direction, msg_name, ies)
        }
        Decoded::Nr5gsmPlain { direction, msg_name, ies, .. } => {
            recognise_nr_5gsm(record.received_at_ms, *direction, msg_name, ies)
        }
        Decoded::ImsSip { .. } | Decoded::Raw { .. } => None,
        Decoded::Sms { .. } | Decoded::DtapCc { .. } => None,
    }?;
    ev.source = tag.to_owned();
    Some(ev)
}

// ---- NAS recognisers ------------------------------------------------------

fn recognise_lte_emm(
    ts: i64,
    direction: Direction,
    msg_name: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let kind = lte_emm_kind(msg_name)?;
    let outcome = if msg_name.contains("reject") {
        EventOutcome::Failure
    } else if msg_name.contains("accept") || msg_name.contains("complete") {
        EventOutcome::Success
    } else {
        EventOutcome::InProgress
    };
    let details = build_nas_details(direction, ies);
    let summary = format!("EMM {msg_name}{}", cause_suffix(ies));
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Lte,
        category: EventCategory::Nas,
        outcome,
        kind,
        summary,
        details,
        // Provenance tag is filled in by the top-level dispatcher
        // ([`recognise`]) from the underlying `DiagLogRecord.source`,
        // so individual recognisers don't need to know whether the
        // record came from a fixture or a real diag-router payload.
        source: String::new(),
    })
}

fn recognise_lte_esm(
    ts: i64,
    direction: Direction,
    msg_name: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let kind = lte_esm_kind(msg_name)?;
    let outcome = if msg_name.contains("reject") {
        EventOutcome::Failure
    } else if msg_name.contains("accept") {
        EventOutcome::Success
    } else {
        EventOutcome::InProgress
    };
    let details = build_nas_details(direction, ies);
    let summary = format!("ESM {msg_name}{}", cause_suffix(ies));
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Lte,
        category: EventCategory::Nas,
        outcome,
        kind,
        summary,
        details,
        // Provenance tag is filled in by the top-level dispatcher
        // ([`recognise`]) from the underlying `DiagLogRecord.source`,
        // so individual recognisers don't need to know whether the
        // record came from a fixture or a real diag-router payload.
        source: String::new(),
    })
}

fn recognise_nr_5gmm(
    ts: i64,
    direction: Direction,
    msg_name: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let kind = nr_5gmm_kind(msg_name)?;
    let outcome = if msg_name.contains("reject") {
        EventOutcome::Failure
    } else if msg_name.contains("accept") || msg_name.contains("complete") {
        EventOutcome::Success
    } else {
        EventOutcome::InProgress
    };
    let details = build_nas_details(direction, ies);
    let summary = format!("5GMM {msg_name}{}", cause_suffix(ies));
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Nr5g,
        category: EventCategory::Nas,
        outcome,
        kind,
        summary,
        details,
        // Provenance tag is filled in by the top-level dispatcher
        // ([`recognise`]) from the underlying `DiagLogRecord.source`,
        // so individual recognisers don't need to know whether the
        // record came from a fixture or a real diag-router payload.
        source: String::new(),
    })
}

fn recognise_nr_5gsm(
    ts: i64,
    direction: Direction,
    msg_name: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let kind = nr_5gsm_kind(msg_name)?;
    let outcome = if msg_name.contains("reject") {
        EventOutcome::Failure
    } else if msg_name.contains("accept") {
        EventOutcome::Success
    } else {
        EventOutcome::InProgress
    };
    let details = build_nas_details(direction, ies);
    let summary = format!("5GSM {msg_name}{}", cause_suffix(ies));
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Nr5g,
        category: EventCategory::Nas,
        outcome,
        kind,
        summary,
        details,
        // Provenance tag is filled in by the top-level dispatcher
        // ([`recognise`]) from the underlying `DiagLogRecord.source`,
        // so individual recognisers don't need to know whether the
        // record came from a fixture or a real diag-router payload.
        source: String::new(),
    })
}

// ---- RRC recognisers ------------------------------------------------------

fn recognise_lte_rrc(
    ts: i64,
    channel: &str,
    pdu_hex: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let (kind, summary, outcome) = lte_rrc_kind_and_summary(channel, ies);
    let mut details = serde_json::Map::new();
    details.insert("channel".into(), serde_json::Value::String(channel.into()));
    details.insert("pdu_hex".into(), serde_json::Value::String(pdu_hex.into()));
    if kind == EventKind::LteRrcConnectionReconfiguration && lte_reconfiguration_is_handover(ies) {
        details.insert("handover".into(), serde_json::Value::Bool(true));
    }
    if !ies.is_empty() {
        details.insert(
            "ies".into(),
            serde_json::to_value(ies).unwrap_or(serde_json::Value::Null),
        );
    }
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Lte,
        category: EventCategory::Rrc,
        outcome,
        kind,
        summary,
        details: serde_json::Value::Object(details),
        // See note in recognise_lte_emm — filled in by dispatcher.
        source: String::new(),
    })
}

fn recognise_nr_rrc(
    ts: i64,
    channel: &str,
    pdu_hex: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> Option<CellularEvent> {
    let (kind, summary, outcome) = nr_rrc_kind_and_summary(channel, ies);
    let mut details = serde_json::Map::new();
    details.insert("channel".into(), serde_json::Value::String(channel.into()));
    details.insert("pdu_hex".into(), serde_json::Value::String(pdu_hex.into()));
    if kind == EventKind::NrRrcReconfiguration && nr_reconfiguration_is_handover(ies) {
        details.insert("handover".into(), serde_json::Value::Bool(true));
    }
    if !ies.is_empty() {
        details.insert(
            "ies".into(),
            serde_json::to_value(ies).unwrap_or(serde_json::Value::Null),
        );
    }
    Some(CellularEvent {
        timestamp_ms: ts,
        rat: Rat::Nr5g,
        category: EventCategory::Rrc,
        outcome,
        kind,
        summary,
        details: serde_json::Value::Object(details),
        // See note in recognise_lte_emm — filled in by dispatcher.
        source: String::new(),
    })
}

// ---- NAS msg-name → EventKind tables --------------------------------------

fn lte_emm_kind(name: &str) -> Option<EventKind> {
    Some(match name.to_ascii_lowercase().as_str() {
        "attach request" => EventKind::LteAttachRequest,
        "attach accept" => EventKind::LteAttachAccept,
        "attach reject" => EventKind::LteAttachReject,
        "attach complete" => EventKind::LteAttachComplete,
        "detach request" => EventKind::LteDetachRequest,
        "detach accept" => EventKind::LteDetachAccept,
        "service request" | "extended service request" => EventKind::LteServiceRequest,
        "service reject" => EventKind::LteServiceReject,
        "tracking area update request" => EventKind::LteTrackingAreaUpdateRequest,
        "tracking area update accept" => EventKind::LteTrackingAreaUpdateAccept,
        "tracking area update reject" => EventKind::LteTrackingAreaUpdateReject,
        "authentication request" => EventKind::LteAuthenticationRequest,
        "authentication response" => EventKind::LteAuthenticationResponse,
        "authentication failure" => EventKind::LteAuthenticationFailure,
        "security mode command" => EventKind::LteSecurityModeCommand,
        "security mode complete" => EventKind::LteSecurityModeComplete,
        "security mode reject" => EventKind::LteSecurityModeReject,
        "emm information" => EventKind::LteEmmInformation,
        _ => EventKind::OtherNas,
    })
}

fn lte_esm_kind(name: &str) -> Option<EventKind> {
    Some(match name.to_ascii_lowercase().as_str() {
        "pdn connectivity request" => EventKind::LtePdnConnectivityRequest,
        "pdn connectivity reject" => EventKind::LtePdnConnectivityReject,
        "activate default eps bearer context request"
        | "activate default bearer request" => EventKind::LteActivateDefaultBearerRequest,
        "activate default eps bearer context accept"
        | "activate default bearer accept" => EventKind::LteActivateDefaultBearerAccept,
        "activate dedicated eps bearer context request"
        | "activate dedicated bearer request" => EventKind::LteActivateDedicatedBearerRequest,
        "activate dedicated eps bearer context accept"
        | "activate dedicated bearer accept" => EventKind::LteActivateDedicatedBearerAccept,
        "esm information request" => EventKind::LteEsmInformationRequest,
        "esm information response" => EventKind::LteEsmInformationResponse,
        _ => EventKind::OtherNas,
    })
}

fn nr_5gmm_kind(name: &str) -> Option<EventKind> {
    Some(match name.to_ascii_lowercase().as_str() {
        "registration request" => EventKind::Nr5gRegistrationRequest,
        "registration accept" => EventKind::Nr5gRegistrationAccept,
        "registration reject" => EventKind::Nr5gRegistrationReject,
        "registration complete" => EventKind::Nr5gRegistrationComplete,
        "deregistration request (ue originating)"
        | "deregistration request (ue terminated)"
        | "deregistration request" => EventKind::Nr5gDeregistrationRequest,
        "deregistration accept (ue originating)"
        | "deregistration accept (ue terminated)"
        | "deregistration accept" => EventKind::Nr5gDeregistrationAccept,
        "service request" => EventKind::Nr5gServiceRequest,
        "service reject" => EventKind::Nr5gServiceReject,
        "authentication request" => EventKind::Nr5gAuthenticationRequest,
        "authentication response" => EventKind::Nr5gAuthenticationResponse,
        "authentication failure" => EventKind::Nr5gAuthenticationFailure,
        "security mode command" => EventKind::Nr5gSecurityModeCommand,
        "security mode complete" => EventKind::Nr5gSecurityModeComplete,
        "identity request" => EventKind::Nr5gIdentityRequest,
        "identity response" => EventKind::Nr5gIdentityResponse,
        "configuration update command" => EventKind::Nr5gConfigurationUpdateCommand,
        "configuration update complete" => EventKind::Nr5gConfigurationUpdateComplete,
        _ => EventKind::OtherNas,
    })
}

fn nr_5gsm_kind(name: &str) -> Option<EventKind> {
    Some(match name.to_ascii_lowercase().as_str() {
        "pdu session establishment request" => EventKind::Nr5gPduSessionEstablishRequest,
        "pdu session establishment accept" => EventKind::Nr5gPduSessionEstablishAccept,
        "pdu session establishment reject" => EventKind::Nr5gPduSessionEstablishReject,
        "pdu session modification request" => EventKind::Nr5gPduSessionModificationRequest,
        "pdu session release request" => EventKind::Nr5gPduSessionReleaseRequest,
        "pdu session release accept" => EventKind::Nr5gPduSessionReleaseAccept,
        _ => EventKind::OtherNas,
    })
}

// ---- RRC recognisers — outer CHOICE (from rasn pass) + channel hints ------

fn lte_rrc_kind_and_summary(
    channel: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> (EventKind, String, EventOutcome) {
    // rasn outer-CHOICE decoder emits one IE per PDU with the
    // selector name (e.g. "rrcConnectionReconfiguration").
    let outer = rrc_outer_choice_name(ies);
    let kind = match outer.as_deref() {
        Some("rrcConnectionRequest") => EventKind::LteRrcConnectionRequest,
        Some("rrcConnectionSetup") => EventKind::LteRrcConnectionSetup,
        Some("rrcConnectionSetupComplete") => EventKind::LteRrcConnectionSetupComplete,
        Some("rrcConnectionReconfiguration")
        | Some("rrcConnectionReconfigurationComplete") => {
            EventKind::LteRrcConnectionReconfiguration
        }
        Some("rrcConnectionRelease") => EventKind::LteRrcConnectionRelease,
        Some("securityModeCommand") | Some("securityModeComplete") => {
            EventKind::LteRrcSecurityModeCommand
        }
        Some("ueCapabilityEnquiry") | Some("ueCapabilityInformation") => {
            EventKind::LteRrcUeCapabilityEnquiry
        }
        Some("measurementReport") => EventKind::LteRrcMeasurementReport,
        Some("paging") => EventKind::LteRrcPaging,
        Some(_) if channel.starts_with("BCCH") => EventKind::LteRrcSystemInformation,
        _ => EventKind::OtherRrc,
    };
    let summary = match outer.as_deref() {
        Some(n) => format!("RRC {n} ({channel})"),
        None => format!("RRC {channel}"),
    };
    let outcome = match kind {
        EventKind::LteRrcConnectionRelease => EventOutcome::Success,
        _ => EventOutcome::InProgress,
    };
    (kind, summary, outcome)
}

fn nr_rrc_kind_and_summary(
    channel: &str,
    ies: &[crate::decoded_ie::DecodedIe],
) -> (EventKind, String, EventOutcome) {
    let outer = rrc_outer_choice_name(ies);
    let kind = match outer.as_deref() {
        Some("rrcSetup") => EventKind::NrRrcSetup,
        Some("rrcSetupComplete") => EventKind::NrRrcSetupComplete,
        Some("rrcReconfiguration") => EventKind::NrRrcReconfiguration,
        Some("rrcReconfigurationComplete") => EventKind::NrRrcReconfigurationComplete,
        Some("rrcRelease") => EventKind::NrRrcRelease,
        Some("securityModeCommand") | Some("securityModeComplete") => {
            EventKind::NrRrcSecurityModeCommand
        }
        Some("ueCapabilityEnquiry") | Some("ueCapabilityInformation") => {
            EventKind::NrRrcUeCapabilityEnquiry
        }
        Some("measurementReport") => EventKind::NrRrcMeasurementReport,
        Some("paging") => EventKind::NrRrcPaging,
        Some(_) if channel.starts_with("BCCH") => EventKind::NrRrcSystemInformation,
        _ => EventKind::OtherRrc,
    };
    let summary = match outer.as_deref() {
        Some(n) => format!("NR RRC {n} ({channel})"),
        None => format!("NR RRC {channel}"),
    };
    let outcome = match kind {
        EventKind::NrRrcRelease => EventOutcome::Success,
        _ => EventOutcome::InProgress,
    };
    (kind, summary, outcome)
}

// ---- helpers -------------------------------------------------------------

fn rrc_outer_choice_name(ies: &[crate::decoded_ie::DecodedIe]) -> Option<String> {
    // rasn spike emits one Named IE whose `name` field is the CHOICE
    // selector. Grab it if present.
    ies.iter()
        .find_map(|ie| match &ie.value {
            IeValue::Named { name, .. } => Some(name.clone()),
            _ => None,
        })
        .or_else(|| hampi_message_name(ies))
}

/// Message name from a full Hampi IE tree. The walker renders
/// `X-Message ::= SEQUENCE { message CHOICE { c1 CHOICE { … } } }` as
/// root → `message` → `C1` → `<Variant>`, with the variant in Hampi's
/// PascalCase (`RrcConnectionReconfiguration`). Lower-casing the first
/// letter gives the ASN.1 name the kind tables match on.
fn hampi_message_name(ies: &[crate::decoded_ie::DecodedIe]) -> Option<String> {
    let root = ies.first()?;
    let message = ie_children(root)?.iter().find(|ie| ie.name == "message")?;
    let c1 = ie_children(message)?.first().filter(|ie| ie.name == "C1")?;
    let variant = &ie_children(c1)?.first()?.name;
    let mut chars = variant.chars();
    let first = chars.next()?;
    Some(first.to_ascii_lowercase().to_string() + chars.as_str())
}

fn ie_children(ie: &crate::decoded_ie::DecodedIe) -> Option<&[crate::decoded_ie::DecodedIe]> {
    match &ie.value {
        IeValue::List { entries } => Some(entries.as_slice()),
        _ => None,
    }
}

/// Depth-first search for IEs named `name` anywhere under `ies`.
fn find_ies<'a>(
    ies: &'a [crate::decoded_ie::DecodedIe],
    name: &str,
    out: &mut Vec<&'a crate::decoded_ie::DecodedIe>,
) {
    for ie in ies {
        if ie.name == name {
            out.push(ie);
        }
        if let Some(children) = ie_children(ie) {
            find_ies(children, name, out);
        }
    }
}

/// LTE RRCConnectionReconfiguration is a handover when it carries
/// `mobilityControlInfo`. Hampi serialises an absent OPTIONAL as `null`,
/// which the walker still emits as an `Unknown` IE — only a present
/// (non-`Unknown`) value counts.
fn lte_reconfiguration_is_handover(ies: &[crate::decoded_ie::DecodedIe]) -> bool {
    let mut found = Vec::new();
    find_ies(ies, "mobility_control_info", &mut found);
    found.iter().any(|ie| !matches!(ie.value, IeValue::Unknown))
}

/// NR RRCReconfiguration is a handover (PCell, or PSCell for NR-DC) when
/// the CellGroupConfig inside `masterCellGroup` / `secondaryCellGroup`
/// carries `reconfigurationWithSync`. Those are OCTET STRING containers
/// the walker renders as a list of byte IEs, so reassemble and decode them.
fn nr_reconfiguration_is_handover(ies: &[crate::decoded_ie::DecodedIe]) -> bool {
    let mut found = Vec::new();
    find_ies(ies, "master_cell_group", &mut found);
    find_ies(ies, "secondary_cell_group", &mut found);
    found.iter().any(|ie| {
        octet_string_bytes(ie).map_or(false, |bytes| {
            crate::diag_rrc::asn1::nr_cell_group_has_reconfiguration_with_sync(&bytes)
        })
    })
}

/// Bytes of an OCTET STRING IE (a `List` of `U8` entries), or None when
/// the IE has any other shape.
fn octet_string_bytes(ie: &crate::decoded_ie::DecodedIe) -> Option<Vec<u8>> {
    ie_children(ie)?
        .iter()
        .map(|e| match e.value {
            IeValue::U8 { value } => Some(value),
            _ => None,
        })
        .collect()
}

fn build_nas_details(
    direction: Direction,
    ies: &[crate::decoded_ie::DecodedIe],
) -> serde_json::Value {
    let mut m = serde_json::Map::new();
    m.insert(
        "direction".into(),
        serde_json::Value::String(format!("{direction:?}").to_lowercase()),
    );
    if !ies.is_empty() {
        m.insert("ies".into(), serde_json::to_value(ies).unwrap_or(serde_json::Value::Null));
    }
    serde_json::Value::Object(m)
}

/// If any IE is a `Cause` Named value, append " (#<code> <name>)" to
/// the summary so the events row is self-explanatory.
fn cause_suffix(ies: &[crate::decoded_ie::DecodedIe]) -> String {
    ies.iter().find_map(|ie| {
        if !ie.name.to_ascii_lowercase().contains("cause") {
            return None;
        }
        match &ie.value {
            IeValue::Named { code, name } => Some(format!(" (#{code} {name})")),
            _ => None,
        }
    }).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::decoded_ie::{DecodedIe, IeValue};
    use crate::diag_log::{DiagSource, Direction};

    fn mk_record(decoded: Decoded) -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0,
            log_code_name: "".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_000_000,
            payload: vec![],
            decoded: Some(decoded),
        }
    }

    fn cause_ie(code: u32, name: &str) -> DecodedIe {
        DecodedIe {
            iei: Some(0x57),
            name: "EMM cause".into(),
            value: IeValue::Named { code, name: name.into() },
            raw_hex: "0F".into(),
        }
    }

    #[test]
    fn lte_attach_reject_has_failure_outcome() {
        let ev = recognise(&mk_record(Decoded::LteEmmPlain {
            direction: Direction::Downlink,
            msg_type: 0x44,
            msg_name: "Attach reject".into(),
            ie_bytes_hex: "".into(),
            ies: vec![cause_ie(15, "No suitable cells in tracking area")],
        })).unwrap();
        assert_eq!(ev.kind, EventKind::LteAttachReject);
        assert_eq!(ev.outcome, EventOutcome::Failure);
        assert!(ev.summary.contains("#15"), "summary={}", ev.summary);
    }

    #[test]
    fn nr_registration_accept_has_success_outcome() {
        let ev = recognise(&mk_record(Decoded::Nr5gmmPlain {
            direction: Direction::Downlink,
            msg_type: 0x42,
            msg_name: "Registration accept".into(),
            ie_bytes_hex: "".into(),
            ies: vec![],
        })).unwrap();
        assert_eq!(ev.kind, EventKind::Nr5gRegistrationAccept);
        assert_eq!(ev.outcome, EventOutcome::Success);
        assert_eq!(ev.rat, Rat::Nr5g);
        assert_eq!(ev.category, EventCategory::Nas);
    }

    #[test]
    fn unrecognised_nas_falls_back_to_other_nas() {
        let ev = recognise(&mk_record(Decoded::LteEmmPlain {
            direction: Direction::Uplink,
            msg_type: 0x99,
            msg_name: "Some new message".into(),
            ie_bytes_hex: "".into(),
            ies: vec![],
        })).unwrap();
        assert_eq!(ev.kind, EventKind::OtherNas);
    }

    #[test]
    fn lte_rrc_reconfig_uses_choice_name() {
        let ev = recognise(&mk_record(Decoded::LteRrcOta {
            channel: "DL_DCCH".into(),
            earfcn: 1850,
            pci: 211,
            sfn: 100,
            rrc_rel_maj: 15,
            rrc_rel_min: 2,
            pdu_hex: "20 1A".into(),
            ies: vec![DecodedIe {
                iei: None,
                name: "DL-DCCH-Message c1".into(),
                value: IeValue::Named {
                    code: 0,
                    name: "rrcConnectionReconfiguration".into(),
                },
                raw_hex: "20 1A".into(),
            }],
            encrypted: false,
        })).unwrap();
        assert_eq!(ev.kind, EventKind::LteRrcConnectionReconfiguration);
        assert_eq!(ev.rat, Rat::Lte);
        assert!(ev.summary.contains("rrcConnectionReconfiguration"));
    }

    fn ie(name: &str, value: IeValue) -> DecodedIe {
        DecodedIe { iei: None, name: name.into(), value, raw_hex: String::new() }
    }

    /// Shape of a Hampi-walked LTE DL-DCCH RRCConnectionReconfiguration:
    /// root → message → C1 → RrcConnectionReconfiguration → … → r8 IEs,
    /// with `mobility_control_info` either present or `null` (Unknown).
    fn lte_reconfig_tree(mobility: IeValue) -> Vec<DecodedIe> {
        let r8 = ie("RrcConnectionReconfiguration_r8", IeValue::List {
            entries: vec![
                ie("meas_config", IeValue::Unknown),
                ie("mobility_control_info", mobility),
            ],
        });
        let msg = ie("RrcConnectionReconfiguration", IeValue::List {
            entries: vec![
                ie("rrc_transaction_identifier", IeValue::U8 { value: 1 }),
                ie("critical_extensions", IeValue::List {
                    entries: vec![ie("C1", IeValue::List { entries: vec![r8] })],
                }),
            ],
        });
        vec![ie("LTE DL-DCCH-Message", IeValue::List {
            entries: vec![ie("message", IeValue::List {
                entries: vec![ie("C1", IeValue::List { entries: vec![msg] })],
            })],
        })]
    }

    fn lte_dl_dcch(ies: Vec<DecodedIe>) -> CellularEvent {
        recognise(&mk_record(Decoded::LteRrcOta {
            channel: "DL_DCCH".into(),
            earfcn: 1850,
            pci: 211,
            sfn: 100,
            rrc_rel_maj: 15,
            rrc_rel_min: 2,
            pdu_hex: "".into(),
            ies,
            encrypted: false,
        })).unwrap()
    }

    #[test]
    fn lte_rrc_kind_from_hampi_tree() {
        let ev = lte_dl_dcch(lte_reconfig_tree(IeValue::Unknown));
        assert_eq!(ev.kind, EventKind::LteRrcConnectionReconfiguration);
        assert!(ev.summary.contains("rrcConnectionReconfiguration"), "summary={}", ev.summary);
    }

    #[test]
    fn lte_reconfig_with_mobility_control_info_is_handover() {
        let mobility = IeValue::List {
            entries: vec![ie("target_phys_cell_id", IeValue::U16 { value: 301 })],
        };
        let ev = lte_dl_dcch(lte_reconfig_tree(mobility));
        assert_eq!(ev.details.get("handover"), Some(&serde_json::Value::Bool(true)));
    }

    #[test]
    fn lte_reconfig_with_null_mobility_control_info_is_not_handover() {
        let ev = lte_dl_dcch(lte_reconfig_tree(IeValue::Unknown));
        assert!(ev.details.get("handover").is_none());
    }

    #[test]
    fn nr_rrc_kind_from_real_hampi_decode() {
        // Minimal NR DL-DCCH rrcReconfiguration that hampi fully decodes
        // (see asn1::tests::nr_full_hampi_decode_emits_tree_for_minimal_reconfig).
        let ies = crate::diag_rrc::asn1::nr_dl_dcch_to_ies(&[0x00, 0x00]);
        let ev = recognise(&mk_record(Decoded::Nr5gRrcOta {
            channel: "DL_DCCH".into(),
            nr_arfcn: 627264,
            pci: 776,
            sfn: 0,
            nr_cell_id: 0,
            rrc_rel_maj: 15,
            rrc_rel_min: 2,
            pdu_hex: "00 00".into(),
            ies,
            encrypted: false,
        })).unwrap();
        assert_eq!(ev.kind, EventKind::NrRrcReconfiguration);
        // No masterCellGroup → no reconfigurationWithSync → not a handover.
        assert!(ev.details.get("handover").is_none());
    }

    #[test]
    fn nr_cell_group_bytes_reassembled_from_octet_string_ie() {
        let cg = ie("master_cell_group", IeValue::List {
            entries: vec![
                ie("[0]", IeValue::U8 { value: 0xAB }),
                ie("[1]", IeValue::U8 { value: 0x01 }),
            ],
        });
        assert_eq!(octet_string_bytes(&cg), Some(vec![0xAB, 0x01]));
        assert_eq!(octet_string_bytes(&ie("master_cell_group", IeValue::Unknown)), None);
        // Garbage that isn't a CellGroupConfig never counts as a handover.
        assert!(!nr_reconfiguration_is_handover(&[cg]));
    }

    #[test]
    fn raw_decoded_skipped() {
        let ev = recognise(&mk_record(Decoded::Raw {
            description: "0xB8C9 LTE PUCCH".into(),
        }));
        assert!(ev.is_none());
    }
}
