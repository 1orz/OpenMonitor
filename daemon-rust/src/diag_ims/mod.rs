//! IMS / VoLTE SIP extraction from Qualcomm DIAG log payloads.
//!
//! Qualcomm's IMS log wrappers vary between modem branches, but the SIP
//! message body itself is usually plain ASCII. This decoder deliberately
//! avoids depending on the wrapper layout: it scans for a SIP request or
//! response start line and extracts a printable text span from there.
//!
//! The raw ASCII text is also fed through a tiny RFC 3261 header parser
//! ([`sip`]) and, when the body advertises `application/sdp`, an RFC 8866
//! SDP parser ([`sdp`]). The structured headers + SDP tree are surfaced on
//! `Decoded::ImsSip` so the UI / event engine can drill into individual
//! fields without reparsing.

pub mod sdp;
pub mod sip;

use crate::diag_log::{Decoded, Direction, LogHandler, LogPacket};
use serde::{Deserialize, Serialize};
pub use sdp::{
    SdpAttribute, SdpConnection, SdpFmtp, SdpMedia, SdpOrigin, SdpRtpmap, SdpSession,
};
pub use sip::SipHeader;

/// Qualcomm IMS Log Packet header — the structured fields shown in the
/// signaling detail panel.
///
/// Wire layout, worked out from real OnePlus 8 Elite call captures (10
/// distinct messages — INVITE/PRACK/ACK/BYE/MESSAGE + responses —
/// all agreed on the offsets below):
///
/// ```text
///   byte 0       : version             u8
///   byte 1       : direction           u8   (0 = Rx/DL, 1 = Tx/UL)
///   byte 2       : sdp_presence        u8   (0/1)
///   byte 3       : sip_call_id_length  u8
///   bytes 4..6   : sip_message_length  u16-LE   (true on-wire bytes)
///   bytes 6..8   : sip_message_logged  u16-LE   (= length + 1 for null)
///   bytes 8..10  : message_id_enum     u16-LE   (2=INVITE 3=PRACK
///                                                5=ACK 6=BYE 11=MESSAGE …)
///   bytes 10..12 : response_status     u16-LE   (0 for request,
///                                                100/183/200/4xx/5xx for response)
///   bytes 12..16 : cm_call_id          u32-LE   (groups multi-leg calls)
///   bytes 16..   : sip_call_id         C-string of `sip_call_id_length`
///                                      bytes + trailing NUL
///   then       SIP message body (the bytes parse_ims_sip already extracts)
/// ```
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImsLogHeader {
    pub version: u8,
    pub sdp_presence: bool,
    pub sip_call_id_length: u8,
    pub sip_message_length: u16,
    pub sip_message_logged_bytes: u16,
    pub message_id: u16,
    pub message_id_name: Option<String>,
    pub response_status_code: u16,
    pub cm_call_id: u32,
    pub sip_call_id: Option<String>,
}

const IMS_HEADER_FIXED_LEN: usize = 16;

/// Parse the 16-byte fixed prefix + the variable-length SIP Call ID
/// from a raw IMS log payload. Returns None when the buffer is too
/// short or fails sanity checks — the caller falls back to raw display.
pub fn parse_ims_log_header(payload: &[u8]) -> Option<ImsLogHeader> {
    if payload.len() < IMS_HEADER_FIXED_LEN {
        return None;
    }
    let version = payload[0];
    let direction_byte = payload[1];
    let sdp_presence = payload[2] != 0;
    let sip_call_id_length = payload[3];
    let sip_message_length = u16::from_le_bytes([payload[4], payload[5]]);
    let sip_message_logged_bytes = u16::from_le_bytes([payload[6], payload[7]]);
    let message_id = u16::from_le_bytes([payload[8], payload[9]]);
    let response_status_code = u16::from_le_bytes([payload[10], payload[11]]);
    let cm_call_id = u32::from_le_bytes([payload[12], payload[13], payload[14], payload[15]]);

    // Sanity: direction must be 0/1, version 1 (only one observed so far).
    if direction_byte > 1 || version == 0 {
        return None;
    }

    let id_end = IMS_HEADER_FIXED_LEN + sip_call_id_length as usize;
    let sip_call_id = if id_end <= payload.len() && sip_call_id_length > 0 {
        // The Call ID is ASCII + null-terminated; drop the null when present.
        let raw = &payload[IMS_HEADER_FIXED_LEN..id_end];
        std::str::from_utf8(raw).ok().map(|s| s.trim_end_matches('\0').to_string())
    } else {
        None
    };

    Some(ImsLogHeader {
        version,
        sdp_presence,
        sip_call_id_length,
        sip_message_length,
        sip_message_logged_bytes,
        message_id,
        message_id_name: message_id_name(message_id).map(String::from),
        response_status_code,
        cm_call_id,
        sip_call_id,
    })
}

/// Qualcomm IMS message_id enum. The mapping for 2/3/5/6/11 is verified
/// against real captures (INVITE/PRACK/ACK/BYE/MESSAGE); the others come
/// from SCAT / public references and may need refinement when we see
/// them on the wire.
fn message_id_name(id: u16) -> Option<&'static str> {
    Some(match id {
        0 => "IMS_SIP_REGISTER",
        1 => "IMS_SIP_SUBSCRIBE",
        2 => "IMS_SIP_INVITE",
        3 => "IMS_SIP_PRACK",
        4 => "IMS_SIP_UPDATE",
        5 => "IMS_SIP_ACK",
        6 => "IMS_SIP_BYE",
        7 => "IMS_SIP_CANCEL",
        8 => "IMS_SIP_NOTIFY",
        9 => "IMS_SIP_INFO",
        10 => "IMS_SIP_REFER",
        11 => "IMS_SIP_MESSAGE",
        12 => "IMS_SIP_OPTIONS",
        13 => "IMS_SIP_PUBLISH",
        _ => return None,
    })
}

const SIP_METHODS: &[&str] = &[
    "REGISTER", "INVITE", "SUBSCRIBE", "NOTIFY", "MESSAGE", "OPTIONS", "ACK", "BYE",
    "CANCEL", "UPDATE", "PRACK", "INFO", "REFER", "PUBLISH",
];

pub struct ImsSipHandler;

impl LogHandler for ImsSipHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        match parse_ims_sip(pkt.payload, pkt.log_code) {
            Some(sip) => Decoded::ImsSip {
                direction: sip.direction,
                start_line: sip.start_line,
                method: sip.method,
                status_code: sip.status_code,
                reason: sip.reason,
                summary: sip.summary,
                text: sip.text,
                headers: sip.headers,
                sdp: sip.sdp,
                header_hex: sip.header_hex,
                log_header: parse_ims_log_header(pkt.payload),
            },
            None => Decoded::Raw {
                description: format!(
                    "IMS_SIP no printable SIP text log_code=0x{:04X} payload={} bytes",
                    pkt.log_code,
                    pkt.payload.len()
                ),
            },
        }
    }
}

struct SipDecode {
    direction: Direction,
    start_line: String,
    method: Option<String>,
    status_code: Option<u16>,
    reason: Option<String>,
    summary: String,
    text: String,
    headers: Vec<SipHeader>,
    sdp: Option<SdpSession>,
    /// Raw hex of the bytes preceding the SIP start line — i.e. the
    /// Qualcomm IMS Log Packet header (Version / Direction / Lengths /
    /// Message ID / CM Call ID / SIP Call ID). Surfaced for offline
    /// layout RE; user-visible parsing pending.
    header_hex: String,
}

fn parse_ims_sip(payload: &[u8], log_code: u16) -> Option<SipDecode> {
    let start = find_sip_start(payload)?;
    // Capture everything before the SIP start line — this is the
    // Qualcomm IMS Log Packet header we want to RE.
    let header_hex = payload[..start]
        .iter()
        .map(|b| format!("{:02X}", b))
        .collect::<Vec<_>>()
        .join(" ");
    let text = extract_printable_text(&payload[start..])?;
    let parsed = sip::parse_message(&text)?;
    let start_line = parsed.start_line.trim().to_string();
    let (method, status_code, reason) = parse_start_line(&start_line);
    let headers = parsed.headers.clone();

    // SDP extraction. multipart/related needs us to dig out the SDP part,
    // which we do with a tiny lexical scan rather than a full multipart
    // parser — IMS bodies are tightly templated.
    let sdp = extract_sdp(&headers, parsed.body);

    // CSeq's method tells us *which request* a response is replying to
    // — list rows read `IMS_SIP_<request_method> : <code> <reason>`
    // rather than the less useful `IMS_SIP_RESPONSE->...`. Extract it
    // once here.
    let cseq_method = cseq_method_of(&headers);
    let summary = sip_summary(
        method.as_deref(),
        status_code,
        reason.as_deref(),
        cseq_method.as_deref(),
        sdp.as_ref(),
    );
    // Direction priority:
    //   1. The IMS SIP log packet's own wrapper byte (payload[1] per
    //      SCAT's LOG_IMS_SIP_C layout: 0 = Tx (UL), 1 = Rx (DL)). On
    //      OnePlus 8 Elite (X80 firmware) every SIP frame goes through
    //      log_code 0x156E regardless of direction, so the wrapper is
    //      the only honest source.
    //   2. log_code (legacy modems split 0x1568 UL / 0x156E DL).
    //   3. method / status_code heuristic.
    let direction = wrapper_direction(payload)
        .unwrap_or_else(|| infer_direction(log_code, method.as_deref(), status_code));
    Some(SipDecode {
        direction,
        start_line,
        method,
        status_code,
        reason,
        summary,
        text,
        headers,
        sdp,
        header_hex,
    })
}

fn extract_sdp(headers: &[SipHeader], body: &str) -> Option<SdpSession> {
    if body.is_empty() {
        return None;
    }
    let ctype_raw = sip::header_value(headers, "Content-Type")
        .or_else(|| sip::header_value(headers, "c"))?;
    let ctype = sip::content_type_main(ctype_raw).to_ascii_lowercase();
    if ctype == "application/sdp" {
        return sdp::parse(body);
    }
    if ctype.starts_with("multipart/") {
        let boundary = multipart_boundary(ctype_raw)?;
        let sdp_part = find_sdp_part(body, &boundary)?;
        return sdp::parse(sdp_part);
    }
    None
}

fn multipart_boundary(content_type: &str) -> Option<String> {
    for param in content_type.split(';').skip(1) {
        let kv = param.trim();
        let eq = kv.find('=')?;
        let key = kv[..eq].trim();
        if !key.eq_ignore_ascii_case("boundary") {
            continue;
        }
        let mut v = kv[eq + 1..].trim();
        if v.starts_with('"') && v.ends_with('"') && v.len() >= 2 {
            v = &v[1..v.len() - 1];
        }
        if !v.is_empty() {
            return Some(v.to_string());
        }
    }
    None
}

/// Scan a multipart body for a part whose `Content-Type:` is
/// `application/sdp`, returning the part's body (sans part headers).
/// Conservative: works on LF-normalised text, doesn't validate trailing
/// boundary markers.
fn find_sdp_part<'a>(body: &'a str, boundary: &str) -> Option<&'a str> {
    let needle = format!("--{}", boundary);
    let mut cursor = 0usize;
    while let Some(rel) = body[cursor..].find(&needle) {
        let start = cursor + rel + needle.len();
        // After "--boundary", skip optional trailing "--" (end marker) and CRLF.
        let rest = &body[start..];
        if rest.starts_with("--") {
            return None;
        }
        let rest = rest.trim_start_matches('\r').trim_start_matches('\n');

        // Find this part's end (next boundary).
        let end = match rest.find(&needle) {
            Some(e) => e,
            None => rest.len(),
        };
        let part = &rest[..end];

        // Split part headers / part body on the blank line.
        let (part_headers, part_body) = match part.find("\n\n") {
            Some(i) => (&part[..i], &part[i + 2..]),
            None => match part.find("\n\r\n") {
                Some(i) => (&part[..i], &part[i + 3..]),
                None => (part, ""),
            },
        };

        let is_sdp = part_headers
            .split('\n')
            .map(|l| l.trim_end_matches('\r'))
            .filter_map(|l| {
                let colon = l.find(':')?;
                Some((l[..colon].trim(), l[colon + 1..].trim()))
            })
            .any(|(k, v)| {
                k.eq_ignore_ascii_case("Content-Type")
                    && sip::content_type_main(v).eq_ignore_ascii_case("application/sdp")
            });

        if is_sdp {
            return Some(part_body);
        }

        // Advance past this part.
        cursor = start + end;
        if cursor >= body.len() {
            break;
        }
    }
    None
}

fn find_sip_start(payload: &[u8]) -> Option<usize> {
    let mut best: Option<usize> = find_bytes(payload, b"SIP/2.0 ");
    for method in SIP_METHODS {
        let needle = [method.as_bytes(), b" "].concat();
        if let Some(pos) = find_bytes(payload, &needle) {
            best = Some(best.map_or(pos, |old| old.min(pos)));
        }
    }
    best
}

fn find_bytes(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn extract_printable_text(bytes: &[u8]) -> Option<String> {
    let mut out = Vec::new();
    for &b in bytes {
        match b {
            0x09 | 0x0A | 0x0D => out.push(b),
            0x20..=0x7E => out.push(b),
            0x00 if !out.is_empty() => break,
            _ if out.is_empty() => continue,
            _ => break,
        }
    }
    if out.len() < 8 {
        return None;
    }
    let text = String::from_utf8_lossy(&out)
        .replace("\r\n", "\n")
        .trim_end_matches('\n')
        .to_string();
    if text.is_empty() {
        None
    } else {
        Some(text)
    }
}

fn parse_start_line(line: &str) -> (Option<String>, Option<u16>, Option<String>) {
    if let Some(rest) = line.strip_prefix("SIP/2.0 ") {
        let mut parts = rest.splitn(2, ' ');
        let status = parts.next().and_then(|s| s.parse::<u16>().ok());
        let reason = parts.next().map(str::trim).filter(|s| !s.is_empty()).map(str::to_string);
        return (None, status, reason);
    }
    let method = line
        .split_whitespace()
        .next()
        .filter(|m| SIP_METHODS.contains(m))
        .map(str::to_string);
    (method, None, None)
}

/// Row format:
///   - Request:   `[SIP] IMS_SIP_<METHOD>->Request`
///                (e.g. `[SIP] IMS_SIP_REGISTER->Request`)
///   - Response:  `[SIP] IMS_SIP_<CSEQ_METHOD>-><REASON> <CODE>`
///                (e.g. `[SIP] IMS_SIP_REGISTER->OK 200`,
///                      `[SIP] IMS_SIP_REGISTER->Unauthorized 401`)
///
/// The `[SIP]` sub-protocol tag distinguishes the row from future
/// `[RTP]` / `[XCAP]` rows that also land on the IMS channel.
fn sip_summary(
    method: Option<&str>,
    status_code: Option<u16>,
    reason: Option<&str>,
    cseq_method: Option<&str>,
    sdp: Option<&SdpSession>,
) -> String {
    let base = if let Some(m) = method {
        format!("[SIP] IMS_SIP_{m}->Request")
    } else if let Some(code) = status_code {
        let label = reason.filter(|s| !s.is_empty()).unwrap_or("Response");
        match cseq_method {
            Some(m) => format!("[SIP] IMS_SIP_{m}->{label} {code}"),
            None => format!("[SIP] IMS_SIP_RESPONSE->{label} {code}"),
        }
    } else {
        "[SIP] IMS_SIP_MESSAGE".to_string()
    };
    match sdp {
        Some(s) if !s.media.is_empty() => format!("{base} sdp={}", s.codec_summary()),
        _ => base,
    }
}

/// Extract the request method that a CSeq header references. RFC 3261:
/// `CSeq: <number> <METHOD>`. Returns the method string (always uppercase
/// per spec).
fn cseq_method_of(headers: &[SipHeader]) -> Option<String> {
    let cseq = headers
        .iter()
        .find(|h| h.name.eq_ignore_ascii_case("CSeq") || h.name.eq_ignore_ascii_case("c"))?;
    cseq.value.split_whitespace().nth(1).map(str::to_string)
}

/// Decode the IMS SIP log packet's wrapper direction byte (payload[1]
/// per SCAT's LOG_IMS_SIP_C struct). Returns Some(direction) only when
/// the byte is one of the two documented values — anything else means
/// the wrapper layout is different on this firmware and the caller
/// should fall back to log-code / heuristic inference.
///
/// Polarity: SCAT documentation says `0 = Tx / UL`, `1 = Rx / DL`, but
/// the empirical data from OnePlus 8 Elite (X80 firmware) is the
/// opposite — `0 = Rx / DL`, `1 = Tx / UL`. Verified against a real
/// call's BYE (UE-originated request, User-Agent: OnePlus_PLQ110_...)
/// which came through with byte = 1 and a 200 OK response that came
/// back with byte = 0. We follow the device truth.
fn wrapper_direction(payload: &[u8]) -> Option<Direction> {
    let dir_byte = *payload.get(1)?;
    match dir_byte {
        0 => Some(Direction::Downlink),  // Rx — network → UE
        1 => Some(Direction::Uplink),    // Tx — UE → network
        _ => None,
    }
}

fn infer_direction(log_code: u16, method: Option<&str>, status_code: Option<u16>) -> Direction {
    match log_code {
        0x1568 => Direction::Uplink,
        0x156E => Direction::Downlink,
        _ if method.is_some() => Direction::Uplink,
        _ if status_code.is_some() => Direction::Downlink,
        _ => Direction::Unknown,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::LogPacket;

    fn log_packet(log_code: u16, payload: &[u8]) -> Vec<u8> {
        let mut buf = vec![0x10u8, 0x00, 0, 0, 0, 0];
        buf.extend_from_slice(&log_code.to_le_bytes());
        buf.extend_from_slice(&[0u8; 8]);
        buf.extend_from_slice(payload);
        let n = buf.len() as u16;
        buf[2..4].copy_from_slice(&n.to_le_bytes());
        buf[4..6].copy_from_slice(&n.to_le_bytes());
        buf
    }

    #[test]
    fn extracts_register_request() {
        let raw = log_packet(
            0x1568,
            b"\x01\x02REGISTER sip:ims.mnc001.mcc460.3gppnetwork.org SIP/2.0\r\nVia: x\r\n\r\n\0tail",
        );
        let pkt = LogPacket::parse(&raw).unwrap();
        match ImsSipHandler.handle(&pkt) {
            Decoded::ImsSip { direction, method, summary, text, headers, sdp, .. } => {
                assert_eq!(direction, Direction::Uplink);
                assert_eq!(method.as_deref(), Some("REGISTER"));
                assert_eq!(summary, "[SIP] IMS_SIP_REGISTER->Request");
                assert!(text.contains("Via: x"));
                assert!(headers.iter().any(|h| h.name == "Via" && h.value == "x"));
                assert!(sdp.is_none());
            }
            other => panic!("expected ImsSip, got {other:?}"),
        }
    }

    #[test]
    fn extracts_response_status() {
        let raw = log_packet(0x156E, b"xxxSIP/2.0 401 Unauthorized\r\nCSeq: 1 REGISTER\r\n");
        let pkt = LogPacket::parse(&raw).unwrap();
        match ImsSipHandler.handle(&pkt) {
            Decoded::ImsSip { direction, status_code, reason, summary, headers, .. } => {
                assert_eq!(direction, Direction::Downlink);
                assert_eq!(status_code, Some(401));
                assert_eq!(reason.as_deref(), Some("Unauthorized"));
                // CSeq's method (REGISTER) is now woven into the response
                // summary:
                //   [SIP] IMS_SIP_<CSEQ_METHOD>-><REASON> <CODE>
                assert_eq!(summary, "[SIP] IMS_SIP_REGISTER->Unauthorized 401");
                assert!(headers.iter().any(|h| h.name == "CSeq" && h.value == "1 REGISTER"));
            }
            other => panic!("expected ImsSip, got {other:?}"),
        }
    }

    #[test]
    fn invite_with_multipart_related_sdp_pidf() {
        // multipart/related body: first part is application/sdp,
        // second part is application/pidf+xml (must be ignored by SDP).
        let body = concat!(
            "INVITE sip:bob@example SIP/2.0\r\n",
            "Via: SIP/2.0/UDP 10.0.0.2:5060\r\n",
            "To: <sip:bob@example>\r\n",
            "From: <sip:alice@example>;tag=abc\r\n",
            "Call-ID: 1@10.0.0.2\r\n",
            "CSeq: 1 INVITE\r\n",
            "Contact: <sip:alice@10.0.0.2:5060>\r\n",
            "Content-Type: multipart/related; boundary=\"BNDY\"; type=\"application/sdp\"\r\n",
            "Content-Length: 250\r\n",
            "\r\n",
            "--BNDY\r\n",
            "Content-Type: application/sdp\r\n",
            "\r\n",
            "v=0\r\n",
            "o=- 1 1 IN IP4 10.0.0.2\r\n",
            "s=-\r\n",
            "c=IN IP4 10.0.0.2\r\n",
            "t=0 0\r\n",
            "m=audio 49170 RTP/AVP 8 96\r\n",
            "a=rtpmap:8 PCMA/8000\r\n",
            "a=rtpmap:96 AMR-WB/16000/1\r\n",
            "\r\n",
            "--BNDY\r\n",
            "Content-Type: application/pidf+xml\r\n",
            "\r\n",
            "<presence/>\r\n",
            "--BNDY--\r\n",
        );
        let raw = log_packet(0x1568, body.as_bytes());
        let pkt = LogPacket::parse(&raw).unwrap();
        match ImsSipHandler.handle(&pkt) {
            Decoded::ImsSip { method, sdp, summary, headers, .. } => {
                assert_eq!(method.as_deref(), Some("INVITE"));
                let s = sdp.expect("SDP should be parsed from multipart/related");
                assert_eq!(s.media.len(), 1);
                let audio = &s.media[0];
                assert_eq!(audio.media, "audio");
                let codecs: Vec<&str> =
                    audio.rtpmaps.iter().map(|r| r.encoding.as_str()).collect();
                assert!(codecs.contains(&"PCMA"));
                assert!(codecs.contains(&"AMR-WB"));
                assert!(summary.contains("sdp=audio:"));
                assert!(headers
                    .iter()
                    .any(|h| h.name.eq_ignore_ascii_case("Call-ID")));
            }
            other => panic!("expected ImsSip, got {other:?}"),
        }
    }

    #[test]
    fn ok_200_with_audio_video_sdp() {
        let body = concat!(
            "SIP/2.0 200 OK\r\n",
            "Via: SIP/2.0/UDP 10.0.0.1:5060\r\n",
            "To: <sip:bob@example>;tag=xyz\r\n",
            "From: <sip:alice@example>;tag=abc\r\n",
            "Call-ID: 1@10.0.0.2\r\n",
            "CSeq: 1 INVITE\r\n",
            "Content-Type: application/sdp\r\n",
            "Content-Length: 200\r\n",
            "\r\n",
            "v=0\r\n",
            "o=- 1 1 IN IP4 10.0.0.1\r\n",
            "s=-\r\n",
            "c=IN IP4 10.0.0.1\r\n",
            "t=0 0\r\n",
            "m=audio 49170 RTP/AVP 8\r\n",
            "a=rtpmap:8 PCMA/8000\r\n",
            "m=video 51372 RTP/AVP 99\r\n",
            "a=rtpmap:99 H264/90000\r\n",
            "a=fmtp:99 profile-level-id=42e01f\r\n",
        );
        let raw = log_packet(0x156E, body.as_bytes());
        let pkt = LogPacket::parse(&raw).unwrap();
        match ImsSipHandler.handle(&pkt) {
            Decoded::ImsSip { status_code, sdp, summary, .. } => {
                assert_eq!(status_code, Some(200));
                let s = sdp.expect("SDP body should parse");
                assert_eq!(s.media.len(), 2);
                assert_eq!(s.media[0].media, "audio");
                assert_eq!(s.media[0].rtpmaps[0].encoding, "PCMA");
                assert_eq!(s.media[1].media, "video");
                assert_eq!(s.media[1].rtpmaps[0].encoding, "H264");
                assert_eq!(s.media[1].fmtps.len(), 1);
                assert!(summary.contains("audio:PCMA"));
                assert!(summary.contains("video:H264"));
            }
            other => panic!("expected ImsSip, got {other:?}"),
        }
    }

    #[test]
    fn register_with_authorization_digest_preserves_header() {
        let auth_value = "Digest username=\"alice\", realm=\"ims.example\", nonce=\"abc\", uri=\"sip:ims.example\", response=\"deadbeef\", algorithm=MD5";
        let body = format!(
            "REGISTER sip:ims.example SIP/2.0\r\n\
             Via: SIP/2.0/UDP 10.0.0.2:5060\r\n\
             From: <sip:alice@ims.example>;tag=abc\r\n\
             To: <sip:alice@ims.example>\r\n\
             Call-ID: 9@10.0.0.2\r\n\
             CSeq: 2 REGISTER\r\n\
             Authorization: {auth_value}\r\n\
             Content-Length: 0\r\n\
             \r\n",
        );
        let raw = log_packet(0x1568, body.as_bytes());
        let pkt = LogPacket::parse(&raw).unwrap();
        match ImsSipHandler.handle(&pkt) {
            Decoded::ImsSip { method, headers, sdp, .. } => {
                assert_eq!(method.as_deref(), Some("REGISTER"));
                assert!(sdp.is_none(), "no SDP body for REGISTER");
                let auth = headers
                    .iter()
                    .find(|h| h.name.eq_ignore_ascii_case("Authorization"))
                    .expect("Authorization header preserved");
                assert_eq!(auth.value, auth_value);
            }
            other => panic!("expected ImsSip, got {other:?}"),
        }
    }
}
