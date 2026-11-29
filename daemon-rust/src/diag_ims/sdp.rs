//! SDP body parser per RFC 8866 (a streamlining of RFC 4566).
//!
//! Scope:
//!   * Session-level lines: `v=`, `o=`, `s=`, `i=`, `u=`, `e=`, `p=`, `c=`,
//!     `b=`, `t=`, `a=` (line-by-line).
//!   * One or more media sections introduced by `m=`. Each media section
//!     captures its own `c=`, `b=`, and `a=` lines, plus the inherited
//!     payload-type list from the `m=` line.
//!   * `a=rtpmap:` and `a=fmtp:` are pre-parsed into structured fields.
//!
//! Unknown attribute keys are kept as opaque `{key, value}` pairs so callers
//! (UI / event engine) can still introspect them.

use serde::{Deserialize, Serialize};

/// Parsed SDP `o=` origin line.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpOrigin {
    pub username: String,
    pub sess_id: String,
    pub sess_version: String,
    pub network_type: String,
    pub addr_type: String,
    pub address: String,
}

/// Parsed SDP `c=` connection line.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpConnection {
    pub network_type: String,
    pub addr_type: String,
    pub address: String,
}

/// Generic SDP `a=key[:value]` attribute. RFC 8866 § 5.13: the value half is
/// optional (flag attributes like `a=sendonly`).
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpAttribute {
    pub key: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub value: Option<String>,
}

/// Parsed `a=rtpmap:<pt> <encoding>/<clock>[/<encoding-params>]`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpRtpmap {
    pub payload_type: u8,
    pub encoding: String,
    pub clock_rate: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub encoding_params: Option<String>,
}

/// Parsed `a=fmtp:<pt> <params…>`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpFmtp {
    pub payload_type: u8,
    pub parameters: String,
}

/// Parsed SDP media section (`m=…`).
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpMedia {
    pub media: String,           // "audio" / "video" / "message" / …
    pub port: u16,
    pub proto: String,           // "RTP/AVP" / "RTP/SAVP" / "TCP" …
    pub payload_types: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub connection: Option<SdpConnection>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attributes: Vec<SdpAttribute>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub rtpmaps: Vec<SdpRtpmap>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub fmtps: Vec<SdpFmtp>,
}

/// Whole parsed SDP session description.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SdpSession {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub origin: Option<SdpOrigin>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timing: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub connection: Option<SdpConnection>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attributes: Vec<SdpAttribute>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub media: Vec<SdpMedia>,
}

impl SdpSession {
    /// Best-effort short codec summary: one entry per media section,
    /// "<media>:<codec1>,<codec2>". Used for the SIP summary line.
    pub fn codec_summary(&self) -> String {
        self.media
            .iter()
            .map(|m| {
                let codecs: Vec<&str> = if !m.rtpmaps.is_empty() {
                    m.rtpmaps.iter().map(|r| r.encoding.as_str()).collect()
                } else {
                    m.payload_types.iter().map(String::as_str).collect()
                };
                if codecs.is_empty() {
                    m.media.clone()
                } else {
                    format!("{}:{}", m.media, codecs.join(","))
                }
            })
            .collect::<Vec<_>>()
            .join(" ")
    }
}

/// Parse the SDP body. Returns `None` only when the body is empty after
/// trimming. Unknown lines are silently ignored.
pub fn parse(body: &str) -> Option<SdpSession> {
    let trimmed = body.trim_matches(|c: char| c.is_whitespace() || c == '\0');
    if trimmed.is_empty() {
        return None;
    }

    let mut s = SdpSession::default();
    let mut current_media: Option<SdpMedia> = None;

    for raw_line in trimmed.split('\n') {
        let line = raw_line.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }
        let bytes = line.as_bytes();
        if bytes.len() < 2 || bytes[1] != b'=' {
            // SDP lines are `<type>=<value>`. Anything else: skip.
            continue;
        }
        let ty = bytes[0];
        let value = &line[2..];

        match ty {
            b'm' => {
                // Flush previous media section before starting a new one.
                if let Some(m) = current_media.take() {
                    s.media.push(m);
                }
                current_media = Some(parse_media_line(value));
            }
            b'c' => {
                let conn = parse_connection(value);
                match current_media.as_mut() {
                    Some(m) => m.connection = Some(conn),
                    None => s.connection = Some(conn),
                }
            }
            b'a' => {
                let attr = parse_attribute(value);
                match current_media.as_mut() {
                    Some(m) => apply_media_attribute(m, attr),
                    None => s.attributes.push(attr),
                }
            }
            b'v' if current_media.is_none() => s.version = Some(value.to_string()),
            b'o' if current_media.is_none() => s.origin = Some(parse_origin(value)),
            b's' if current_media.is_none() => s.session_name = Some(value.to_string()),
            b't' if current_media.is_none() => s.timing = Some(value.to_string()),
            _ => {
                // i=, u=, e=, p=, b=, k=, r=, z=, etc. — ignored on purpose.
            }
        }
    }

    if let Some(m) = current_media.take() {
        s.media.push(m);
    }

    if s.version.is_none() && s.origin.is_none() && s.media.is_empty() && s.attributes.is_empty() {
        return None;
    }
    Some(s)
}

fn parse_origin(value: &str) -> SdpOrigin {
    // RFC 8866 § 5.2: <username> <sess-id> <sess-version> <nettype> <addrtype> <unicast-address>
    let mut parts = value.split_whitespace();
    SdpOrigin {
        username: parts.next().unwrap_or("").to_string(),
        sess_id: parts.next().unwrap_or("").to_string(),
        sess_version: parts.next().unwrap_or("").to_string(),
        network_type: parts.next().unwrap_or("").to_string(),
        addr_type: parts.next().unwrap_or("").to_string(),
        address: parts.next().unwrap_or("").to_string(),
    }
}

fn parse_connection(value: &str) -> SdpConnection {
    // RFC 8866 § 5.7: <nettype> <addrtype> <connection-address>
    let mut parts = value.split_whitespace();
    SdpConnection {
        network_type: parts.next().unwrap_or("").to_string(),
        addr_type: parts.next().unwrap_or("").to_string(),
        address: parts.next().unwrap_or("").to_string(),
    }
}

fn parse_media_line(value: &str) -> SdpMedia {
    // RFC 8866 § 5.14: m=<media> <port> <proto> <fmt> …
    let mut parts = value.split_whitespace();
    let media = parts.next().unwrap_or("").to_string();
    // Port can be "<port>/<n>" — keep just the leading integer.
    let port_str = parts.next().unwrap_or("0");
    let port = port_str
        .split('/')
        .next()
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(0);
    let proto = parts.next().unwrap_or("").to_string();
    let payload_types: Vec<String> = parts.map(str::to_string).collect();
    SdpMedia {
        media,
        port,
        proto,
        payload_types,
        ..SdpMedia::default()
    }
}

fn parse_attribute(value: &str) -> SdpAttribute {
    match value.find(':') {
        Some(idx) => SdpAttribute {
            key: value[..idx].trim().to_string(),
            value: Some(value[idx + 1..].trim().to_string()),
        },
        None => SdpAttribute {
            key: value.trim().to_string(),
            value: None,
        },
    }
}

fn apply_media_attribute(m: &mut SdpMedia, attr: SdpAttribute) {
    match attr.key.as_str() {
        "rtpmap" => {
            if let Some(rtpmap) = attr.value.as_deref().and_then(parse_rtpmap) {
                m.rtpmaps.push(rtpmap);
                return;
            }
        }
        "fmtp" => {
            if let Some(fmtp) = attr.value.as_deref().and_then(parse_fmtp) {
                m.fmtps.push(fmtp);
                return;
            }
        }
        _ => {}
    }
    m.attributes.push(attr);
}

fn parse_rtpmap(value: &str) -> Option<SdpRtpmap> {
    // rtpmap:<pt> <encoding-name>/<clock-rate>[/<encoding-params>]
    let mut parts = value.splitn(2, char::is_whitespace);
    let pt = parts.next()?.trim().parse::<u8>().ok()?;
    let spec = parts.next()?.trim();
    let mut spec_parts = spec.split('/');
    let encoding = spec_parts.next()?.trim().to_string();
    let clock_rate = spec_parts.next()?.trim().parse::<u32>().ok()?;
    let encoding_params = spec_parts
        .next()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    Some(SdpRtpmap {
        payload_type: pt,
        encoding,
        clock_rate,
        encoding_params,
    })
}

fn parse_fmtp(value: &str) -> Option<SdpFmtp> {
    // fmtp:<pt> <opaque parameters>
    let mut parts = value.splitn(2, char::is_whitespace);
    let pt = parts.next()?.trim().parse::<u8>().ok()?;
    let params = parts.next().unwrap_or("").trim().to_string();
    Some(SdpFmtp {
        payload_type: pt,
        parameters: params,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_audio_video_with_rtpmap() {
        let body = concat!(
            "v=0\n",
            "o=- 1 1 IN IP4 10.0.0.1\n",
            "s=-\n",
            "c=IN IP4 10.0.0.1\n",
            "t=0 0\n",
            "m=audio 49170 RTP/AVP 8 96\n",
            "a=rtpmap:8 PCMA/8000\n",
            "a=rtpmap:96 AMR-WB/16000/1\n",
            "a=fmtp:96 octet-align=1\n",
            "a=sendrecv\n",
            "m=video 51372 RTP/AVP 99\n",
            "a=rtpmap:99 H264/90000\n",
        );
        let s = parse(body).unwrap();
        assert_eq!(s.version.as_deref(), Some("0"));
        assert_eq!(s.media.len(), 2);
        let audio = &s.media[0];
        assert_eq!(audio.media, "audio");
        assert_eq!(audio.port, 49170);
        assert_eq!(audio.payload_types, vec!["8", "96"]);
        assert_eq!(audio.rtpmaps.len(), 2);
        assert_eq!(audio.rtpmaps[1].encoding_params.as_deref(), Some("1"));
        assert_eq!(audio.fmtps.len(), 1);
        assert!(audio.attributes.iter().any(|a| a.key == "sendrecv"));
        assert_eq!(s.media[1].rtpmaps[0].encoding, "H264");
    }

    #[test]
    fn codec_summary_groups_per_media() {
        let body = "v=0\nm=audio 0 RTP/AVP 8\na=rtpmap:8 PCMA/8000\nm=video 0 RTP/AVP 99\na=rtpmap:99 H264/90000\n";
        let s = parse(body).unwrap();
        assert_eq!(s.codec_summary(), "audio:PCMA video:H264");
    }

    #[test]
    fn empty_body_returns_none() {
        assert!(parse("").is_none());
        assert!(parse("\r\n\r\n").is_none());
    }
}
