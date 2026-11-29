//! `LogHandler` adapters for NAS log codes:
//! - 0xB0EC / 0xB0ED  — LTE EMM plain OTA in/out (TS 24.301)
//! - 0xB0E5 / 0xB0E6  — LTE ESM plain OTA in/out
//! - 0xB97F / 0xB980  — 5GMM plain OTA in/out (TS 24.501)
//! - 0xB981 / 0xB982  — 5GSM plain OTA in/out
//!
//! Subpacket layout (verified empirically against OnePlus 8 Elite X80
//! captures + SCAT v1 / MobileInsight):
//!
//! ```text
//!   1 byte:  nas_version (1 in current firmware; gates rest)
//!   1 byte:  nas_rel_maj
//!   1 byte:  nas_rel_min
//!   1 byte:  rrc_rel_ext (sometimes zero / reserved)
//!   ...NAS PDU starts at offset 4
//! ```
//!
//! There is NO direction byte inside the subpacket — direction is encoded
//! in the *log code itself* (the "_IN" / "_OUT" suffix). Earlier this
//! parser assumed a 5-byte header with a direction byte at offset 4; on
//! X80 firmware payload[4] is actually the EPD byte of the NAS PDU, which
//! made the parser read EPD=7 as the direction and then fail with
//! `UnknownProtocolDiscriminator(8)` on the next byte.

use crate::diag_log::{hex, Decoded, Direction, LogHandler, LogPacket};
use crate::diag_sms::{parse_cp_message, CpMessage};

use super::common::{pull_tlv, Ie};
use super::ie::{dispatch::decode_ies, MessageContext};
use super::{
    lte_emm::parse_lte_emm,
    lte_esm::parse_lte_esm,
    nr_5gmm::parse_5gmm,
    nr_5gsm::parse_5gsm,
};

const SUBPACKET_HEADER_LEN: usize = 4;

/// Direction is encoded in the log code, not inside the subpacket.
fn nas_dir_from_log_code(log_code: u16) -> Direction {
    match log_code {
        // LTE EMM / ESM
        0xB0EC | 0xB0E5 => Direction::Downlink, // *_OTA_IN
        0xB0ED | 0xB0E6 => Direction::Uplink,   // *_OTA_OUT
        // 5GMM / 5GSM
        0xB97F | 0xB981 => Direction::Downlink, // *_OTA_IN
        0xB980 | 0xB982 => Direction::Uplink,   // *_OTA_OUT
        _ => Direction::Unknown,
    }
}

/// Greedy TLV scan of the raw NAS IE block.
///
/// NAS messages mix mandatory (no-IEI, fixed-position) and optional (TLV)
/// IEs. A full parser would need per-message-type tables to find the start
/// of the TLV region; for Phase 3.3 Stage B we go for a pragmatic scan
/// instead — try to pull TLVs from each offset; on parse error advance one
/// byte and try again. False positives are mitigated by the IEI table in
/// `ie::dispatch` (any IEI not in the table renders as `Unknown` and is
/// effectively hex-passthrough). This catches the high-value optional IEs
/// (cause, GUTI, TAI, APN, S-NSSAI) without manually coding every message
/// shape.
fn extract_tlv_ies(buf: &[u8]) -> Vec<Ie> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < buf.len() {
        match pull_tlv(buf, i) {
            Ok((ie, next)) if next > i + 2 => {
                i = next;
                out.push(ie);
            }
            _ => {
                i += 1;
            }
        }
    }
    out
}

fn strip_subpacket_header(payload: &[u8], log_code: u16) -> Option<(&[u8], Direction)> {
    if payload.len() < SUBPACKET_HEADER_LEN {
        return None;
    }
    Some((&payload[SUBPACKET_HEADER_LEN..], nas_dir_from_log_code(log_code)))
}

/// Heuristic detector for the Mi 12 Pro X65 "5GMM stats snapshot" packets
/// that share log codes 0xB97F / 0xB980 with the real plain NAS PDUs.
///
/// Characteristics observed in real captures:
///  - Total payload ≥ ~500 bytes (real plain NAS is < 200B)
///  - Starts with the X65 vendor wrapper `02 00 02 00` (LE 0x00020002)
///  - No 0x7E EPD byte anywhere in the first 64 bytes after the 4-byte
///    subpacket header (real NAS frames have 0x7E at offset 0 or inside
///    the permissive scan window).
fn looks_like_5gmm_stats(full_payload: &[u8], nas_bytes: &[u8]) -> bool {
    if full_payload.len() < 500 {
        return false;
    }
    let vendor_wrap = full_payload.starts_with(&[0x02, 0x00, 0x02, 0x00]);
    if !vendor_wrap {
        return false;
    }
    // Bounded forward scan: real plain NAS would have 0x7E within the
    // first 64 bytes of the post-strip body. Stats packets don't.
    let scan = nas_bytes.iter().take(64).any(|&b| b == 0x7E);
    !scan
}

fn truncated_raw(label: &str, n: usize) -> Decoded {
    Decoded::Raw {
        description: format!("{label} truncated payload={n} bytes"),
    }
}

fn parse_err_raw(label: &str, dir: Direction, e: impl core::fmt::Debug) -> Decoded {
    Decoded::Raw {
        description: format!("{label} {dir:?} parse_err={e:?}"),
    }
}

pub struct LteNasEmmPlainHandler;

impl LogHandler for LteNasEmmPlainHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let (nas_bytes, direction) = match strip_subpacket_header(pkt.payload, pkt.log_code) {
            Some(x) => x,
            None => return truncated_raw("LTE_EMM_PLAIN", pkt.payload.len()),
        };
        match parse_lte_emm(nas_bytes) {
            Ok(m) => {
                let raw_ies = extract_tlv_ies(&m.ie_block);
                // DL/UL NAS Transport (0x62 / 0x63 per TS 24.301 §9.8.1)
                // carries a NAS message container IE 0x7B holding CP-DATA
                // / DTAP-CC. Try the nested decode before falling back to
                // the plain EMM row. Note: 0x68 is a 5GMM msg_type — not
                // LTE EMM — and was a copy/paste typo here previously.
                let is_transport = matches!(m.msg_type as u8, 0x62 | 0x63);
                if is_transport {
                    if let Some(container) = find_nas_container(&raw_ies) {
                        if let Some(d) = try_decode_sms(&container, direction) {
                            return d;
                        }
                        if let Some(d) = try_decode_dtap_cc(&container, direction) {
                            return d;
                        }
                    }
                }
                let ies = decode_ies(MessageContext::LteEmm, &raw_ies);
                Decoded::LteEmmPlain {
                    direction,
                    msg_type: m.msg_type as u8,
                    msg_name: m.msg_type.name().to_string(),
                    ie_bytes_hex: hex(&m.ie_block),
                    ies,
                }
            }
            Err(e) => parse_err_raw("LTE_EMM_PLAIN", direction, e),
        }
    }
}

/// Return the bytes of the LTE EMM NAS message container IE (IEI 0x7B,
/// TS 24.301 §9.9.3.22). Encoded as TLV-E (2-byte length), but our greedy
/// scan promotes it as TLV — strip the leading 2-byte length field if it
/// matches the rest of the buffer.
fn find_nas_container(ies: &[Ie]) -> Option<Vec<u8>> {
    let ie = ies.iter().find(|i| i.iei == 0x7B)?;
    let b = &ie.bytes;
    // TLV-E embedded inside a TLV scan: first 2 bytes = container length.
    if b.len() >= 2 {
        let advertised = ((b[0] as usize) << 8) | (b[1] as usize);
        if advertised + 2 == b.len() {
            return Some(b[2..].to_vec());
        }
    }
    Some(b.clone())
}

/// Try to decode `container` as an SMS CP/RP/TPDU stack. Returns the
/// `Decoded::Sms` variant on success, `None` otherwise.
fn try_decode_sms(container: &[u8], direction: Direction) -> Option<Decoded> {
    let cp = parse_cp_message(container)?;
    sms_from_cp(&cp, container, direction)
}

fn sms_from_cp(cp: &CpMessage, raw: &[u8], direction: Direction) -> Option<Decoded> {
    let rp = cp.rp.as_ref()?;
    let tpdu = rp.tpdu.as_ref();
    let pdu_hex = hex(raw);
    // Promote SMSC + remote-address per direction: in MT the SMSC is the
    // RP-OA, in MO it's the RP-DA. The TPDU address is the peer in both
    // directions.
    let smsc = match rp.mti {
        0 => rp.destination.clone(),
        1 => rp.originator.clone(),
        _ => rp.originator.clone().or_else(|| rp.destination.clone()),
    };
    let address = tpdu.and_then(|t| t.address.clone());
    let timestamp = tpdu.and_then(|t| t.timestamp.clone());
    let text = tpdu.and_then(|t| t.text.clone());
    let protocol_id = tpdu.map(|t| t.protocol_id).unwrap_or(0);
    let dcs = tpdu.map(|t| t.dcs).unwrap_or(0);
    let headers_json = serde_json::json!({
        "cp_mti": cp.mti,
        "cp_tio": cp.tio,
        "rp_mti": rp.mti,
        "rp_reference": rp.reference,
        "rp_originator": rp.originator,
        "rp_destination": rp.destination,
        "tpdu_mti": tpdu.map(|t| t.mti),
        "tpdu_mti_name": tpdu.map(|t| t.mti_name()),
        "tpdu_udl": tpdu.map(|t| t.udl),
        "tpdu_udhi": tpdu.map(|t| t.udhi),
        "tpdu_message_reference": tpdu.and_then(|t| t.message_reference),
    })
    .to_string();
    Some(Decoded::Sms {
        direction,
        rp_mti: rp.mti,
        cp_mti: cp.mti,
        smsc,
        address,
        timestamp,
        text,
        pdu_hex,
        protocol_id,
        dcs,
        headers_json,
    })
}

/// Try to decode `container` as a DTAP Call Control message (TS 24.008
/// §9.3). The protocol discriminator is 0x3 (low nibble of byte 0); we
/// also accept 0xB (high nibble of TIO + PD=3). Returns a `Decoded::DtapCc`
/// on success.
fn try_decode_dtap_cc(container: &[u8], direction: Direction) -> Option<Decoded> {
    if container.len() < 2 {
        return None;
    }
    let pd = container[0] & 0x0F;
    if pd != 0x03 {
        return None;
    }
    let tio = (container[0] & 0xF0) >> 4;
    let msg_type = container[1] & 0x3F;
    let name = dtap_cc_name(msg_type);
    Some(Decoded::DtapCc {
        direction,
        msg_type,
        msg_name: name.to_string(),
        tio,
        ie_bytes_hex: hex(&container[2..]),
    })
}

/// TS 24.008 §10.4 Call Control message types.
fn dtap_cc_name(mt: u8) -> &'static str {
    match mt {
        0x01 => "Alerting",
        0x02 => "Call proceeding",
        0x03 => "Progress",
        0x04 => "Establishment confirmed",
        0x05 => "Setup",
        0x07 => "Connect",
        0x08 => "Call confirmed",
        0x0F => "Connect acknowledge",
        0x10 => "User information",
        0x17 => "Modify reject",
        0x1F => "Modify",
        0x25 => "Disconnect",
        0x2A => "Release complete",
        0x2D => "Release",
        0x31 => "Stop DTMF",
        0x32 => "Stop DTMF acknowledge",
        0x34 => "Status enquiry",
        0x35 => "Start DTMF",
        0x36 => "Start DTMF acknowledge",
        0x37 => "Congestion control",
        0x39 => "Facility",
        0x3A => "Status",
        0x3D => "Notify",
        _ => "CC unknown",
    }
}

pub struct LteNasEsmPlainHandler;

impl LogHandler for LteNasEsmPlainHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let (nas_bytes, direction) = match strip_subpacket_header(pkt.payload, pkt.log_code) {
            Some(x) => x,
            None => return truncated_raw("LTE_ESM_PLAIN", pkt.payload.len()),
        };
        match parse_lte_esm(nas_bytes) {
            Ok(m) => {
                let raw_ies = extract_tlv_ies(&m.ie_block);
                let ies = decode_ies(MessageContext::LteEsm, &raw_ies);
                Decoded::LteEsmPlain {
                    direction,
                    pti: m.pti,
                    msg_type: m.msg_type as u8,
                    msg_name: m.msg_type.name().to_string(),
                    ie_bytes_hex: hex(&m.ie_block),
                    ies,
                }
            }
            Err(e) => parse_err_raw("LTE_ESM_PLAIN", direction, e),
        }
    }
}

pub struct Nr5gmmPlainHandler;

impl LogHandler for Nr5gmmPlainHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let (nas_bytes, direction) = match strip_subpacket_header(pkt.payload, pkt.log_code) {
            Some(x) => x,
            None => return truncated_raw("5GMM_PLAIN", pkt.payload.len()),
        };
        // X65 firmware mixes a 5GMM-stats snapshot under this log code —
        // 1.5KB binary blobs starting with the `02 00 02 00` vendor pkt_ver
        // wrapper, with a repeating 32-byte counter template inside. These
        // are *not* plain NAS PDUs (no 0x7E EPD anywhere within scan range)
        // and would flood the signaling list. Identify them upfront and
        // emit a short Raw description the App can either show as a brief
        // "stats" row or filter out entirely.
        if looks_like_5gmm_stats(pkt.payload, nas_bytes) {
            return Decoded::Raw {
                description: format!(
                    "5GMM stats snapshot {dir:?} size={} bytes (X65 vendor wrapper, not plain NAS)",
                    pkt.payload.len(),
                    dir = direction,
                ),
            };
        }
        match parse_5gmm(nas_bytes) {
            Ok(m) => {
                let raw_ies = extract_tlv_ies(&m.ie_block);
                // UL/DL NAS Transport (0x67 / 0x68) Payload Container can
                // carry SMS over NAS (Payload Container Type = 0b1000) —
                // try the nested SMS decode before falling back. TS 24.501
                // §9.11.3.39.
                let is_transport = matches!(m.msg_type as u8, 0x67 | 0x68);
                if is_transport {
                    if let Some(container) = find_5g_payload_container_sms(&m.ie_block, &raw_ies) {
                        if let Some(d) = try_decode_sms(&container, direction) {
                            return d;
                        }
                    }
                }
                let ies = decode_ies(MessageContext::Nr5gmm, &raw_ies);
                // Tag permissive recoveries (X65 vendor-wrapped frames) so the
                // UI knows the EPD offset was inferred rather than at byte 0.
                let msg_name = if m.permissive {
                    format!("{} (permissive)", m.msg_type.name())
                } else {
                    m.msg_type.name().to_string()
                };
                Decoded::Nr5gmmPlain {
                    direction,
                    msg_type: m.msg_type as u8,
                    msg_name,
                    ie_bytes_hex: hex(&m.ie_block),
                    ies,
                }
            }
            Err(e) => parse_err_raw("5GMM_PLAIN", direction, e),
        }
    }
}

/// 5GMM DL/UL NAS Transport Payload Container Type (TS 24.501 §9.11.3.40)
/// is a 4-bit value in the high nibble of byte 0 of the IE block, with
/// the Payload Container IE following (LV-E, IEI 0x7B). Returns the bytes
/// only when Payload Container Type == 0b1000 (SMS over NAS).
fn find_5g_payload_container_sms(ie_block: &[u8], raw_ies: &[Ie]) -> Option<Vec<u8>> {
    // Payload Container Type is a half-octet at the very start of the IE
    // section (mandatory V).
    if ie_block.is_empty() {
        return None;
    }
    let pct = (ie_block[0] >> 4) & 0x0F;
    if pct != 0b1000 {
        return None;
    }
    // The Payload Container IE proper carries IEI 0x7B with a 2-byte
    // length. Same TLV-E disambiguation as LTE.
    let ie = raw_ies.iter().find(|i| i.iei == 0x7B)?;
    let b = &ie.bytes;
    if b.len() >= 2 {
        let advertised = ((b[0] as usize) << 8) | (b[1] as usize);
        if advertised + 2 == b.len() {
            return Some(b[2..].to_vec());
        }
    }
    Some(b.clone())
}

pub struct Nr5gsmPlainHandler;

impl LogHandler for Nr5gsmPlainHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        let (nas_bytes, direction) = match strip_subpacket_header(pkt.payload, pkt.log_code) {
            Some(x) => x,
            None => return truncated_raw("5GSM_PLAIN", pkt.payload.len()),
        };
        match parse_5gsm(nas_bytes) {
            Ok(m) => {
                let raw_ies = extract_tlv_ies(&m.ie_block);
                let ies = decode_ies(MessageContext::Nr5gsm, &raw_ies);
                Decoded::Nr5gsmPlain {
                    direction,
                    pdu_session_id: m.pdu_session_id,
                    pti: m.pti,
                    msg_type: m.msg_type as u8,
                    msg_name: m.msg_type.name().to_string(),
                    ie_bytes_hex: hex(&m.ie_block),
                    ies,
                }
            }
            Err(e) => parse_err_raw("5GSM_PLAIN", direction, e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::{DiagSource, LogPacket, LogRouter};
    use std::sync::Arc;

    /// Build a log packet whose NAS subpacket carries `nas_payload` as the
    /// NAS PDU. The `_direction` parameter is kept for source-level
    /// compatibility with older tests but is ignored: direction is now
    /// derived from `log_code` (the suffix _IN / _OUT in SCAT names).
    fn synth_log_packet(log_code: u16, nas_payload: &[u8], _direction: u8) -> Vec<u8> {
        let mut buf = vec![0x10u8, 0x00];
        buf.extend_from_slice(&[0, 0, 0, 0]);
        buf.extend_from_slice(&log_code.to_le_bytes());
        buf.extend_from_slice(&[0u8; 8]);
        // 4-byte subpacket header (ver, rel_maj, rel_min, ext). NAS PDU
        // immediately follows.
        buf.push(1);
        buf.push(15);
        buf.push(2);
        buf.push(0);
        buf.extend_from_slice(nas_payload);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    #[test]
    fn lte_emm_dl_attach_accept() {
        let nas = [0x07, 0x42, 0xAA];
        let raw = synth_log_packet(0xB0EC, &nas, 0);
        let pkt = LogPacket::parse(&raw).expect("log");
        match LteNasEmmPlainHandler.handle(&pkt) {
            Decoded::LteEmmPlain { direction, msg_type, msg_name, ie_bytes_hex, .. } => {
                assert_eq!(direction, Direction::Downlink);
                assert_eq!(msg_type, 0x42);
                assert!(msg_name.contains("Attach accept"));
                assert_eq!(ie_bytes_hex, "AA");
            }
            other => panic!("expected LteEmmPlain, got {other:?}"),
        }
    }

    #[test]
    fn lte_esm_ul_pdn_connect() {
        // 0xB0E6 is the ESM OUT log code (UE → net), per SCAT naming.
        let nas = [0x02, 0x01, 0xD0];
        let raw = synth_log_packet(0xB0E6, &nas, 1);
        let pkt = LogPacket::parse(&raw).expect("log");
        match LteNasEsmPlainHandler.handle(&pkt) {
            Decoded::LteEsmPlain { direction, pti, msg_name, .. } => {
                assert_eq!(direction, Direction::Uplink);
                assert_eq!(pti, 1);
                assert!(msg_name.contains("PDN connectivity request"));
            }
            other => panic!("expected LteEsmPlain, got {other:?}"),
        }
    }

    #[test]
    fn nr_5gmm_registration_request() {
        // 0xB980 = NR5G_NAS_5GMM_OTA_OUT_MSG (UE → net) — RegistrationRequest
        // is always UL.
        let nas = [0x7E, 0x00, 0x41, 0xDE, 0xAD];
        let raw = synth_log_packet(0xB980, &nas, 1);
        let pkt = LogPacket::parse(&raw).expect("log");
        match Nr5gmmPlainHandler.handle(&pkt) {
            Decoded::Nr5gmmPlain { direction, msg_name, ie_bytes_hex, .. } => {
                assert_eq!(direction, Direction::Uplink);
                assert!(msg_name.contains("Registration request"));
                assert_eq!(ie_bytes_hex, "DE AD");
            }
            other => panic!("expected Nr5gmmPlain, got {other:?}"),
        }
    }

    #[test]
    fn nr_5gsm_pdu_estab_accept() {
        // 0xB981 = NR5G_NAS_5GSM_OTA_IN_MSG (net → UE) — PDU Session
        // Establishment Accept is DL.
        let nas = [0x2E, 0x01, 0x02, 0xC2];
        let raw = synth_log_packet(0xB981, &nas, 0);
        let pkt = LogPacket::parse(&raw).expect("log");
        match Nr5gsmPlainHandler.handle(&pkt) {
            Decoded::Nr5gsmPlain { direction, pdu_session_id, pti, msg_name, .. } => {
                assert_eq!(direction, Direction::Downlink);
                assert_eq!(pdu_session_id, 1);
                assert_eq!(pti, 2);
                assert!(msg_name.contains("PDU session establishment accept"));
            }
            other => panic!("expected Nr5gsmPlain, got {other:?}"),
        }
    }

    #[test]
    fn router_dispatch_nas() {
        let mut router = LogRouter::new().with_default_fallback();
        router.register(0xB0EC, Arc::new(LteNasEmmPlainHandler));
        router.register(0xB97F, Arc::new(Nr5gmmPlainHandler));

        let raw = synth_log_packet(0xB0EC, &[0x07, 0x52], 0);
        let rec = router.dispatch(&raw, DiagSource::Fixture, 0).unwrap();
        match rec.decoded {
            Some(Decoded::LteEmmPlain { msg_name, .. }) => {
                assert!(msg_name.contains("Authentication request"));
            }
            other => panic!("expected LteEmmPlain, got {other:?}"),
        }
    }
}
