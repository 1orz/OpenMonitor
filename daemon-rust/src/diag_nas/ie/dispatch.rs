//! Top-level dispatch: turn a list of `Ie { iei, bytes }` extracted by the
//! NAS message parser into a vector of `DecodedIe` for the UI / IPC layer.
//!
//! The dispatch is deliberately *under-fitted*: an IEI is mapped to a
//! single decoder that works for the common case. Real NAS allows the same
//! IEI to mean different things in different messages; when that becomes a
//! problem we'll add per-message-type tables. For Phase 3.3 Stage B the
//! pragmatic choice is "decode what we can, hex-dump the rest, never crash".
//!
//! Each entry below maps `(context, iei)` to:
//!   - a spec-canonical IE name (rendered in the UI header)
//!   - an optional decoder fn returning `Option<DecodedIe>` (None when the
//!     raw bytes don't match the expected shape — caller falls back to
//!     `DecodedIe::unknown`).

use super::super::common::Ie;
use super::{
    auth, bearer, capability, cause, identity, nssai, pco, plmn, qos, timer, DecodedIe, IeValue,
    MessageContext,
};

/// Decode a list of raw IEs. Always returns the same number of `DecodedIe`s
/// as input. Errors are absorbed into `IeValue::Unknown` so the caller
/// never has to deal with partial results.
pub fn decode_ies(ctx: MessageContext, ies: &[Ie]) -> Vec<DecodedIe> {
    ies.iter().map(|ie| decode_ie(ctx, ie)).collect()
}

fn decode_ie(ctx: MessageContext, ie: &Ie) -> DecodedIe {
    let (name, decoded) = describe(ctx, ie);
    decoded.unwrap_or_else(|| DecodedIe::unknown(ie.iei, &ie.bytes, name))
}

fn describe(ctx: MessageContext, ie: &Ie) -> (&'static str, Option<DecodedIe>) {
    use MessageContext::*;
    match (ctx, ie.iei) {
        // ---- LTE EMM ---------------------------------------------------
        (LteEmm, 0x57) | (LteEmm, 0x53) => (
            "EMM cause",
            byte_named(ie, "EMM cause", cause::lte_emm_cause_name),
        ),
        (LteEmm, 0x23) | (LteEmm, 0x50) => (
            "EPS mobile identity",
            identity::decode_lte_mobile_identity(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        (LteEmm, 0x52) => (
            "Tracking area identity",
            plmn::decode_lte_tai(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        (LteEmm, 0x54) => (
            "Tracking area identity list",
            decode_lte_tai_list(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // UE network capability — TS 24.301 §9.9.3.34 (Attach / TAU Request).
        (LteEmm, 0x31) => (
            "UE network capability",
            capability::decode_ue_network_capability(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // MS network capability — TS 24.008 §10.5.5.12 (carried in some EMM msgs).
        (LteEmm, 0x32) => (
            "MS network capability",
            capability::decode_ms_network_capability(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // Authentication parameter AUTN — TS 24.301 §9.9.3.2.
        (LteEmm, 0x20) => (
            "Authentication AUTN",
            auth::decode_fixed_blob(&ie.bytes, 16, "AUTN").map(|d| with_iei(d, ie.iei)),
        ),
        // Authentication parameter RAND — TS 24.301 §9.9.3.3.
        (LteEmm, 0x21) => (
            "Authentication RAND",
            auth::decode_fixed_blob(&ie.bytes, 16, "RAND").map(|d| with_iei(d, ie.iei)),
        ),
        // NAS Authentication response (RES). Type-3, length 4..16.
        (LteEmm, 0x73) => (
            "Authentication response (RES)",
            auth::decode_res(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // KSIasme — half-octet, IEI in high nibble; standalone TLV uses 0xA0.
        (LteEmm, 0xA0) | (LteEmm, 0xB0) => (
            "NAS Key Set Identifier",
            auth::decode_ksi(&ie.bytes, "KSIasme").map(|d| with_iei(d, ie.iei)),
        ),
        // EPS bearer context status — 2-byte bitmap.
        (LteEmm, 0x5C) => (
            "EPS bearer context status",
            bearer::decode_eps_bearer_context_status(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // GPRS timer values — T3346 / T3402 / T3412.
        (LteEmm, 0x55) => (
            "GPRS timer",
            timer::decode_timer_ie(&ie.bytes, "GPRS timer").map(|d| with_iei(d, ie.iei)),
        ),
        // Location area identification — 5 bytes (PLMN BCD + LAC).
        (LteEmm, 0x13) => (
            "Location area identification",
            decode_lai(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),

        // ---- LTE ESM ---------------------------------------------------
        (LteEsm, 0x58) => (
            "ESM cause",
            byte_named(ie, "ESM cause", cause::lte_esm_cause_name),
        ),
        (LteEsm, 0x28) | (LteEsm, 0x49) => ("APN", decode_apn(ie)),
        (LteEsm, 0x5D) => ("PDN address", decode_pdn_address(ie)),
        // EPS QoS — TS 24.301 §9.9.4.3. IEI 0x5B (TLV) when present in
        // PDN Connectivity / Activate Default EPS Bearer Context Request.
        (LteEsm, 0x5B) => (
            "EPS QoS",
            qos::decode_eps_qos(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // APN-AMBR — TS 24.301 §9.9.4.2 (IEI 0x5E or as 0x5C in some
        // Activate Default EPS Bearer Context Request layouts; we map
        // both to APN-AMBR here. 0x5C remains EPS bearer status under
        // LteEmm, so the LteEsm arm is collision-free).
        (LteEsm, 0x5E) => (
            "APN-AMBR",
            qos::decode_apn_ambr(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // PCO — TS 24.008 §10.5.6.3. IEI 0x27 in EMM/ESM messages.
        (LteEsm, 0x27) => (
            "Protocol Configuration Options",
            pco::decode_pco(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // Extended PCO — TS 24.008 §10.5.6.3A. IEI 0x7B in EMM/ESM.
        (LteEsm, 0x7B) => (
            "Extended Protocol Configuration Options",
            pco::decode_epco(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // Traffic Flow Template — TS 24.008 §10.5.6.12. IEI 0x36.
        (LteEsm, 0x36) => (
            "Traffic Flow Template",
            bearer::decode_tft(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),

        // ---- 5GMM ------------------------------------------------------
        (Nr5gmm, 0x58) => (
            "5GMM cause",
            byte_named(ie, "5GMM cause", cause::nr_5gmm_cause_name),
        ),
        (Nr5gmm, 0x77) => (
            "5GS mobile identity",
            identity::decode_nr_mobile_identity(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        (Nr5gmm, 0x54) => (
            "5GS tracking area identity",
            plmn::decode_nr_5gs_tai(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        (Nr5gmm, 0x15) | (Nr5gmm, 0x11) | (Nr5gmm, 0x31) => {
            ("Allowed NSSAI", decode_nssai_list(ie))
        }
        // 5GMM capability — TS 24.501 §9.11.3.1. IEI 0x10 (TLV).
        (Nr5gmm, 0x10) => (
            "5GMM capability",
            capability::decode_5gmm_capability(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // UE security capability — TS 24.501 §9.11.3.54. IEI 0x2E.
        (Nr5gmm, 0x2E) => (
            "UE security capability",
            capability::decode_ue_security_capability(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // Authentication parameter RAND (5GMM) — TS 24.501 §9.11.3.16.
        // IEI 0x21 in Authentication Request. (Note: 5GMM uses different
        // IEI layout from LTE; both contexts have their own arm.)
        (Nr5gmm, 0x21) => (
            "Authentication RAND",
            auth::decode_fixed_blob(&ie.bytes, 16, "Authentication RAND").map(|d| with_iei(d, ie.iei)),
        ),
        // Authentication parameter AUTN (5GMM) — TS 24.501 §9.11.3.15.
        (Nr5gmm, 0x20) => (
            "Authentication AUTN",
            auth::decode_fixed_blob(&ie.bytes, 16, "Authentication AUTN").map(|d| with_iei(d, ie.iei)),
        ),
        // EAP message — TS 24.501 §9.11.2.2 (RFC 3748 envelope). IEI 0x78 (TLV-E).
        (Nr5gmm, 0x78) => (
            "EAP message",
            auth::decode_eap(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // ABBA — TS 24.501 §9.11.3.10. IEI 0x38 (TLV).
        (Nr5gmm, 0x38) => (
            "ABBA",
            auth::decode_abba(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // Allowed PDU session status — TS 24.501 §9.11.3.13. IEI 0x25 (TLV).
        (Nr5gmm, 0x25) => (
            "Allowed PDU session status",
            bearer::decode_pdu_session_status(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // PDU session status — IEI 0x50.
        (Nr5gmm, 0x50) => (
            "PDU session status",
            bearer::decode_pdu_session_status(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // ngKSI — half-octet, IEI in high nibble; standalone use IEI 0xC0.
        (Nr5gmm, 0xC0) => (
            "ngKSI",
            auth::decode_ksi(&ie.bytes, "ngKSI").map(|d| with_iei(d, ie.iei)),
        ),

        // ---- 5GSM ------------------------------------------------------
        (Nr5gsm, 0x59) => (
            "5GSM cause",
            byte_named(ie, "5GSM cause", cause::nr_5gsm_cause_name),
        ),
        (Nr5gsm, 0x25) => ("DNN", decode_apn(ie)),
        (Nr5gsm, 0x22) | (Nr5gsm, 0x29) => (
            "S-NSSAI",
            nssai::decode_s_nssai(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // 5GSM QoS rules — TS 24.501 §9.11.4.13. IEI 0x7A (TLV-E).
        (Nr5gsm, 0x7A) => (
            "QoS rules",
            qos::decode_qos_rules(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // QoS flow descriptions — TS 24.501 §9.11.4.12. IEI 0x79 (TLV-E).
        (Nr5gsm, 0x79) => (
            "QoS flow descriptions",
            qos::decode_qos_flow_descriptions(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // 5GSM network feature support — TS 24.501 §9.11.4.18. IEI 0x17 (TLV).
        (Nr5gsm, 0x17) => (
            "5GSM network feature support",
            byte_named(ie, "5GSM network feature support", |b| {
                // bit 0 = MH6-PDU support
                if b & 0x01 != 0 { "MH6-PDU supported" } else { "no flags" }
            }),
        ),
        // Extended PCO inside 5GSM — TS 24.501 §9.11.4.6. IEI 0x7B.
        (Nr5gsm, 0x7B) => (
            "Extended Protocol Configuration Options",
            pco::decode_epco(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),
        // 5GSM session-AMBR — TS 24.501 §9.11.4.14. IEI 0x2A.
        (Nr5gsm, 0x2A) => (
            "Session-AMBR",
            qos::decode_apn_ambr(&ie.bytes).map(|d| with_iei(d, ie.iei)),
        ),

        // ---- Fallthrough ----------------------------------------------
        _ => ("Unknown IE", None),
    }
}

fn with_iei(mut d: DecodedIe, iei: u8) -> DecodedIe {
    d.iei = Some(iei);
    d
}

fn byte_named(ie: &Ie, name: &str, lookup: fn(u8) -> &'static str) -> Option<DecodedIe> {
    let code = *ie.bytes.first()?;
    Some(DecodedIe {
        iei: Some(ie.iei),
        name: name.to_string(),
        value: IeValue::Named { code: code as u32, name: lookup(code).to_string() },
        raw_hex: super::hex(&ie.bytes),
    })
}

/// APN / DNN are length-prefixed labels per TS 23.003 §9.1: each label is
/// `len-byte` (0..63) followed by `len` ASCII bytes. A label of length 0
/// terminates the string. We render the labels joined by dots.
fn decode_apn(ie: &Ie) -> Option<DecodedIe> {
    let mut out = String::new();
    let mut i = 0;
    while i < ie.bytes.len() {
        let len = ie.bytes[i] as usize;
        if len == 0 || len > 63 {
            break;
        }
        if i + 1 + len > ie.bytes.len() {
            return None;
        }
        if !out.is_empty() {
            out.push('.');
        }
        // ASCII only; non-ASCII rejects.
        let chunk = &ie.bytes[i + 1..i + 1 + len];
        if !chunk.iter().all(|c| c.is_ascii() && !c.is_ascii_control()) {
            return None;
        }
        out.push_str(std::str::from_utf8(chunk).ok()?);
        i += 1 + len;
    }
    if out.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: Some(ie.iei),
        name: "APN / DNN".into(),
        value: IeValue::Text { value: out },
        raw_hex: super::hex(&ie.bytes),
    })
}

/// PDN address (TS 24.301 §9.9.4.9): first byte's low 3 bits give the type:
/// 1 = IPv4 (4 bytes follow), 2 = IPv6 (8-byte interface identifier),
/// 3 = IPv4v6 (8-byte II + 4-byte v4).
fn decode_pdn_address(ie: &Ie) -> Option<DecodedIe> {
    if ie.bytes.is_empty() {
        return None;
    }
    let ty = ie.bytes[0] & 0x07;
    let rest = &ie.bytes[1..];
    let txt = match ty {
        1 if rest.len() >= 4 => format!(
            "IPv4 {}.{}.{}.{}",
            rest[0], rest[1], rest[2], rest[3]
        ),
        2 if rest.len() >= 8 => format!(
            "IPv6 ::{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}",
            rest[0], rest[1], rest[2], rest[3], rest[4], rest[5], rest[6], rest[7]
        ),
        3 if rest.len() >= 12 => format!(
            "IPv4v6 {}.{}.{}.{} ::{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}",
            rest[8], rest[9], rest[10], rest[11],
            rest[0], rest[1], rest[2], rest[3], rest[4], rest[5], rest[6], rest[7]
        ),
        _ => return None,
    };
    Some(DecodedIe {
        iei: Some(ie.iei),
        name: "PDN address".into(),
        value: IeValue::Text { value: txt },
        raw_hex: super::hex(&ie.bytes),
    })
}

/// Location Area Identification — TS 24.008 §10.5.1.3. 5 bytes:
///   bytes 0..3: PLMN BCD
///   bytes 3..5: LAC (16-bit big-endian)
fn decode_lai(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 5 {
        return None;
    }
    let plmn = plmn::decode_plmn_bcd(&bytes[..3])?;
    let lac = u16::from_be_bytes([bytes[3], bytes[4]]) as u32;
    Some(DecodedIe {
        iei: None,
        name: "Location area identification".into(),
        value: IeValue::Tai { mcc: plmn.0, mnc: plmn.1, tac: lac },
        raw_hex: super::hex(bytes),
    })
}

/// Concatenated S-NSSAI list: 1-byte length prefix per slice.
fn decode_nssai_list(ie: &Ie) -> Option<DecodedIe> {
    let mut entries = Vec::new();
    let mut i = 0;
    while i < ie.bytes.len() {
        let len = ie.bytes[i] as usize;
        if len == 0 || i + 1 + len > ie.bytes.len() {
            break;
        }
        if let Some(e) = nssai::decode_s_nssai(&ie.bytes[i + 1..i + 1 + len]) {
            entries.push(e);
        }
        i += 1 + len;
    }
    if entries.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: Some(ie.iei),
        name: "Allowed NSSAI".into(),
        value: IeValue::List { entries },
        raw_hex: super::hex(&ie.bytes),
    })
}

/// TS 24.301 §9.9.3.33 — TAI list. Layout types 0/1/2; we handle type 0 +
/// type 1 (most common).
fn decode_lte_tai_list(bytes: &[u8]) -> Option<DecodedIe> {
    let mut entries = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        if i + 6 > bytes.len() {
            break;
        }
        let head = bytes[i];
        let n = ((head & 0x1F) as usize) + 1;
        let list_type = (head >> 5) & 0x03;
        i += 1;
        match list_type {
            0 => {
                // type 0: shared PLMN, varying TACs.
                if i + 3 + n * 2 > bytes.len() {
                    break;
                }
                let plmn = plmn::decode_plmn_bcd(&bytes[i..i + 3])?;
                i += 3;
                for _ in 0..n {
                    let tac = u16::from_be_bytes([bytes[i], bytes[i + 1]]) as u32;
                    entries.push(DecodedIe {
                        iei: None,
                        name: "TAI".into(),
                        value: IeValue::Tai {
                            mcc: plmn.0.clone(),
                            mnc: plmn.1.clone(),
                            tac,
                        },
                        raw_hex: super::hex(&bytes[i..i + 2]),
                    });
                    i += 2;
                }
            }
            1 => {
                // type 1: shared PLMN, shared TAC. Just one entry.
                if i + 5 > bytes.len() {
                    break;
                }
                let plmn = plmn::decode_plmn_bcd(&bytes[i..i + 3])?;
                let tac = u16::from_be_bytes([bytes[i + 3], bytes[i + 4]]) as u32;
                entries.push(DecodedIe {
                    iei: None,
                    name: "TAI".into(),
                    value: IeValue::Tai { mcc: plmn.0, mnc: plmn.1, tac },
                    raw_hex: super::hex(&bytes[i..i + 5]),
                });
                i += 5;
            }
            _ => {
                // type 2 (full per-TAI PLMN+TAC) — best-effort: 5 bytes per TAI.
                for _ in 0..n {
                    if i + 5 > bytes.len() {
                        break;
                    }
                    if let Some(ie) = plmn::decode_lte_tai(&bytes[i..i + 5]) {
                        entries.push(ie);
                    }
                    i += 5;
                }
            }
        }
    }
    if entries.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: "Tracking area identity list".into(),
        value: IeValue::List { entries },
        raw_hex: super::hex(bytes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_nas::common::Ie;

    fn ie(iei: u8, bytes: &[u8]) -> Ie {
        Ie { iei, bytes: bytes.to_vec() }
    }

    #[test]
    fn emm_cause_decoded() {
        let v = decode_ies(MessageContext::LteEmm, &[ie(0x57, &[15])]);
        assert_eq!(v.len(), 1);
        match &v[0].value {
            IeValue::Named { code: 15, name } => {
                assert!(name.contains("No suitable cells"));
            }
            other => panic!("expected Named, got {other:?}"),
        }
    }

    #[test]
    fn esm_apn() {
        // APN "internet" — label "internet" length 8
        let mut bytes = vec![8u8];
        bytes.extend_from_slice(b"internet");
        let v = decode_ies(MessageContext::LteEsm, &[ie(0x28, &bytes)]);
        match &v[0].value {
            IeValue::Text { value } => assert_eq!(value, "internet"),
            other => panic!("expected Text, got {other:?}"),
        }
    }

    #[test]
    fn esm_pdn_ipv4() {
        let v = decode_ies(MessageContext::LteEsm, &[ie(0x5D, &[0x01, 10, 0, 0, 1])]);
        match &v[0].value {
            IeValue::Text { value } => assert!(value.contains("IPv4 10.0.0.1"), "got {value}"),
            other => panic!("expected Text, got {other:?}"),
        }
    }

    #[test]
    fn nr_5gsm_cause_redirect() {
        let v = decode_ies(MessageContext::Nr5gsm, &[ie(0x59, &[27])]);
        match &v[0].value {
            IeValue::Named { code: 27, name } => {
                assert!(name.contains("DNN"));
            }
            other => panic!("expected Named, got {other:?}"),
        }
    }

    #[test]
    fn unknown_iei_is_preserved_as_hex() {
        let v = decode_ies(MessageContext::LteEmm, &[ie(0xFE, &[0xAA, 0xBB])]);
        assert_eq!(v.len(), 1);
        assert_eq!(v[0].iei, Some(0xFE));
        assert!(matches!(v[0].value, IeValue::Unknown));
        assert_eq!(v[0].raw_hex, "AA BB");
    }

    /// UE network capability TS 24.301 §9.9.3.34. EEA mask 0x70 sets
    /// EEA1/EEA2/EEA3, EIA mask 0x70 sets EIA1/EIA2/EIA3.
    #[test]
    fn ue_network_capability_via_dispatch() {
        let v = decode_ies(
            MessageContext::LteEmm,
            &[ie(0x31, &[0x70, 0x70])],
        );
        assert_eq!(v[0].name, "UE network capability");
        assert_eq!(v[0].iei, Some(0x31));
        match &v[0].value {
            IeValue::List { entries } => {
                // EEA1 = entry[1] should be supported.
                match &entries[1].value {
                    IeValue::Named { code: 1, .. } => (),
                    other => panic!("EEA1: {other:?}"),
                }
            }
            other => panic!("expected List, got {other:?}"),
        }
    }

    /// PCO with P-CSCF IPv4 + Primary DNS IPv4 — both human-readable.
    #[test]
    fn pco_via_dispatch() {
        let bytes = [
            0x80, // configuration protocol
            0x00, 0x0C, 0x04, 10, 0, 0, 1,
            0x00, 0x0D, 0x04, 8, 8, 8, 8,
        ];
        let v = decode_ies(MessageContext::LteEsm, &[ie(0x27, &bytes)]);
        assert_eq!(v[0].name, "Protocol Configuration Options");
        match &v[0].value {
            IeValue::List { entries } => {
                let pcscf = entries
                    .iter()
                    .find(|e| e.name == "P-CSCF IPv4 address")
                    .expect("P-CSCF container missing");
                match &pcscf.value {
                    IeValue::Text { value } => assert!(value.contains("10.0.0.1"), "{value}"),
                    v => panic!("P-CSCF: {v:?}"),
                }
                let dns = entries
                    .iter()
                    .find(|e| e.name == "Primary DNS IPv4 server")
                    .expect("DNS container missing");
                match &dns.value {
                    IeValue::Text { value } => assert!(value.contains("8.8.8.8"), "{value}"),
                    v => panic!("DNS: {v:?}"),
                }
            }
            other => panic!("expected List, got {other:?}"),
        }
    }

    /// EPS QoS QCI 9 (Default best-effort).
    #[test]
    fn eps_qos_qci9_via_dispatch() {
        let v = decode_ies(
            MessageContext::LteEsm,
            &[ie(0x5B, &[0x09, 0x00, 0x00, 0x00, 0x00])],
        );
        assert_eq!(v[0].name, "EPS QoS");
        match &v[0].value {
            IeValue::List { entries } => {
                let qci = &entries[0];
                assert_eq!(qci.name, "QCI");
                match &qci.value {
                    IeValue::Named { code: 9, name } => {
                        assert!(name.contains("Default"), "qci name: {name}")
                    }
                    other => panic!("QCI: {other:?}"),
                }
            }
            other => panic!("expected List, got {other:?}"),
        }
    }

    /// 5GMM authentication RAND + AUTN round-trip via dispatch.
    #[test]
    fn five_gmm_rand_autn_round_trip() {
        let rand_bytes: [u8; 16] = [
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xAA, 0xBB, 0xCC, 0xDD, 0xEE,
            0xFF, 0x00,
        ];
        let autn_bytes: [u8; 16] = [
            0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF, 0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
            0x88, 0x99,
        ];
        let v = decode_ies(
            MessageContext::Nr5gmm,
            &[ie(0x21, &rand_bytes), ie(0x20, &autn_bytes)],
        );
        assert_eq!(v[0].name, "Authentication RAND");
        assert_eq!(v[1].name, "Authentication AUTN");
        // Both surface 16 hex pairs.
        assert_eq!(v[0].raw_hex.split_whitespace().count(), 16);
        assert_eq!(v[1].raw_hex.split_whitespace().count(), 16);
    }

    /// 5GSM QoS rules with two packet filters in a single rule.
    #[test]
    fn five_gsm_qos_rules_two_filters() {
        // rule_id=1, len=14, op_byte=(1<<5)|2 filters,
        // filter1 dir=uplink id=1 len=3, filter2 dir=downlink id=2 len=3,
        // precedence + QFI.
        // Body length = 13 (op + 2*filter5 + precedence + qfi), so rule_len = 0x0D.
        let bytes = [
            0x01, 0x00, 0x0D, 0x22, 0x21, 0x03, 0x11, 0x22, 0x33, 0x12, 0x03, 0x44, 0x55, 0x66,
            0xFE, 0x06,
        ];
        let v = decode_ies(MessageContext::Nr5gsm, &[ie(0x7A, &bytes)]);
        assert_eq!(v[0].name, "QoS rules");
        match &v[0].value {
            IeValue::List { entries } => {
                assert_eq!(entries.len(), 1);
                let rule = &entries[0];
                match &rule.value {
                    IeValue::List { entries: rule_entries } => {
                        let filters: Vec<_> = rule_entries
                            .iter()
                            .filter(|e| e.name == "Packet filter")
                            .collect();
                        assert_eq!(filters.len(), 2);
                    }
                    other => panic!("rule: {other:?}"),
                }
            }
            other => panic!("expected List, got {other:?}"),
        }
    }
}
