//! Protocol Configuration Options (PCO) and Extended PCO (EPCO):
//! - PCO   TS 24.008 §10.5.6.3
//! - EPCO  TS 24.008 §10.5.6.3A (superset, 2-byte container IDs)
//!
//! Wire format:
//!   byte 0:        extension bit (1) + spare + configuration protocol
//!                  (low 3 bits: 0=PPP, 1=others)
//!   then sequence of containers, each:
//!     bytes 0..1:  container ID (big-endian 16-bit; PCO uses only the
//!                  low byte's value with the high byte = 0)
//!     byte 2:      content length
//!     <length>:    container contents
//!
//! We surface known containers as named entries with a short value
//! string and pass unknown ones through as raw hex.

use super::{hex, DecodedIe, IeValue};

fn container_name(id: u16) -> &'static str {
    match id {
        0x0001 => "P-CSCF IPv6 address",
        0x0002 => "IM CN subsystem signaling flag",
        0x0003 => "DNS server IPv6 address",
        0x0005 => "MS support of Network Requested Bearer Control",
        0x0007 => "DSMIPv6 Home Agent address",
        0x0008 => "DSMIPv6 Home Network Prefix",
        0x0009 => "DSMIPv6 IPv4 Home Agent address",
        0x000A => "IP address allocation via NAS signalling",
        0x000B => "IPv4 address allocation via DHCPv4",
        0x000C => "P-CSCF IPv4 address",
        0x000D => "Primary DNS IPv4 server",
        0x000E => "MSISDN",
        0x000F => "IFOM Support",
        0x0010 => "IPv4 Link MTU",
        0x0011 => "MS support of Local addr in TFT indicator",
        0x0012 => "P-CSCF Re-selection support",
        0x0013 => "NBIFOM mode",
        0x0014 => "Non-IP Link MTU",
        0x0015 => "APN rate control support",
        0x0016 => "3GPP PS Data Off UE status",
        0x0017 => "Reliable Data Service request",
        0x0018 => "Additional APN rate control for exception data support",
        0x0019 => "PDU session ID",
        0x001B => "S-NSSAI",
        0x001C => "QoS rules with the length two octets",
        0x001D => "Session-AMBR with the length two octets",
        0x001E => "PDU session address lifetime",
        0x001F => "QoS flow descriptions with the length two octets",
        0x0020 => "Always-on PDU session indication",
        0x0023 => "Service-level-AA container",
        0x0024 => "DNS server IPv4 address request",
        0x0025 => "DNS server IPv6 address request",
        0xC001 => "PAP",
        0xC021 => "LCP",
        0xC023 => "PAP (auth)",
        0xC223 => "CHAP",
        0x8021 => "IPCP",
        _ => "operator-specific / reserved",
    }
}

/// Best-effort textual rendering of a container payload by ID. Falls
/// back to byte count for the long / opaque ones.
fn render_payload(id: u16, body: &[u8]) -> String {
    match id {
        0x000C | 0x000D => {
            if body.len() == 4 {
                format!("{}.{}.{}.{}", body[0], body[1], body[2], body[3])
            } else {
                format!("{} bytes", body.len())
            }
        }
        0x0001 | 0x0003 => {
            if body.len() == 16 {
                format!(
                    "{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:\
                     {:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}",
                    body[0], body[1], body[2], body[3], body[4], body[5], body[6], body[7],
                    body[8], body[9], body[10], body[11], body[12], body[13], body[14], body[15]
                )
            } else {
                format!("{} bytes", body.len())
            }
        }
        0x0010 => {
            // IPv4 Link MTU: 2-byte unsigned MTU.
            if body.len() == 2 {
                format!("MTU {} bytes", u16::from_be_bytes([body[0], body[1]]))
            } else {
                format!("{} bytes", body.len())
            }
        }
        0x0002 => "IM CN subsystem signaling flag present".into(),
        _ => format!("{} bytes", body.len()),
    }
}

/// Shared decoder for PCO + EPCO. `extended_ids` controls whether the
/// container IDs are treated as 16-bit (true) or 8-bit padded into a
/// 16-bit word (false; PCO behaviour).
fn decode_pco_inner(bytes: &[u8], extended_ids: bool, name: &str) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let head = bytes[0];
    let cfg = head & 0x07;
    let mut entries = vec![DecodedIe {
        iei: None,
        name: "Configuration protocol".into(),
        value: IeValue::Named {
            code: cfg as u32,
            name: if cfg == 0 { "PPP with IP PDP".into() } else { format!("reserved ({cfg})") },
        },
        raw_hex: format!("{head:02X}"),
    }];
    let mut i = 1;
    while i + 3 <= bytes.len() {
        let id = if extended_ids {
            u16::from_be_bytes([bytes[i], bytes[i + 1]])
        } else {
            u16::from_be_bytes([bytes[i], bytes[i + 1]])
        };
        let len = bytes[i + 2] as usize;
        if i + 3 + len > bytes.len() {
            break;
        }
        let body = &bytes[i + 3..i + 3 + len];
        entries.push(DecodedIe {
            iei: None,
            name: container_name(id).into(),
            value: IeValue::Text { value: format!("id 0x{id:04X}: {}", render_payload(id, body)) },
            raw_hex: hex(&bytes[i..i + 3 + len]),
        });
        i += 3 + len;
    }
    if i < bytes.len() {
        entries.push(DecodedIe {
            iei: None,
            name: "Trailing bytes".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - i) },
            raw_hex: hex(&bytes[i..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: name.to_string(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

pub fn decode_pco(bytes: &[u8]) -> Option<DecodedIe> {
    decode_pco_inner(bytes, false, "Protocol Configuration Options")
}

pub fn decode_epco(bytes: &[u8]) -> Option<DecodedIe> {
    decode_pco_inner(bytes, true, "Extended Protocol Configuration Options")
}

#[cfg(test)]
mod tests {
    use super::*;

    /// PCO with two containers: P-CSCF IPv4 address (0x000C) +
    /// Primary DNS IPv4 server (0x000D).
    #[test]
    fn pco_pcscf_and_dns() {
        let buf = [
            // header: configuration protocol 0
            0x80,
            // container 1: 0x000C, len 4, 10.0.0.1
            0x00, 0x0C, 0x04, 10, 0, 0, 1,
            // container 2: 0x000D, len 4, 8.8.8.8
            0x00, 0x0D, 0x04, 8, 8, 8, 8,
        ];
        let ie = decode_pco(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                // [0] = configuration protocol, [1] = P-CSCF, [2] = primary DNS
                let pcscf = entries.iter().find(|e| e.name == "P-CSCF IPv4 address").unwrap();
                match &pcscf.value {
                    IeValue::Text { value } => assert!(value.contains("10.0.0.1"), "{value}"),
                    v => panic!("P-CSCF: {v:?}"),
                }
                let dns = entries.iter().find(|e| e.name == "Primary DNS IPv4 server").unwrap();
                match &dns.value {
                    IeValue::Text { value } => assert!(value.contains("8.8.8.8"), "{value}"),
                    v => panic!("DNS: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn pco_link_mtu() {
        // Container 0x0010 length 2, MTU 1500
        let buf = [0x80, 0x00, 0x10, 0x02, 0x05, 0xDC];
        let ie = decode_pco(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                let mtu = entries.iter().find(|e| e.name == "IPv4 Link MTU").unwrap();
                match &mtu.value {
                    IeValue::Text { value } => assert!(value.contains("1500"), "{value}"),
                    v => panic!("MTU: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }
}
