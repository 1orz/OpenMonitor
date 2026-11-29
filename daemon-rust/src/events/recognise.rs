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
    ies.iter().find_map(|ie| match &ie.value {
        IeValue::Named { name, .. } => Some(name.clone()),
        _ => None,
    })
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

    #[test]
    fn raw_decoded_skipped() {
        let ev = recognise(&mk_record(Decoded::Raw {
            description: "0xB8C9 LTE PUCCH".into(),
        }));
        assert!(ev.is_none());
    }
}
