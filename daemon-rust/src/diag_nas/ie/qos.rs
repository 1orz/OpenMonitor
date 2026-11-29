//! QoS-related IEs:
//! - EPS QoS              TS 24.301 §9.9.4.3   (LTE)
//! - APN-AMBR             TS 24.301 §9.9.4.2
//! - 5GSM QoS rules       TS 24.501 §9.11.4.13
//! - QoS flow descriptions TS 24.501 §9.11.4.12
//!
//! Bitrate fields use the legacy GSM/UMTS mantissa encoding: a single
//! byte coding 1–255 kbps directly, with extension bytes pushing the
//! value into Mbps/Gbps ranges. We surface the QCI / 5QI and bitrate
//! ranges as text rather than expand the legacy table.

use super::{hex, DecodedIe, IeValue};

/// EPS QoS — 1 or 5 or 9 bytes:
///   byte 0:                QCI (1..255)
///   bytes 1..4 optional:   MBR-UL, MBR-DL, GBR-UL, GBR-DL (1 byte each)
///   bytes 5..8 optional:   extended MBR-UL/DL, GBR-UL/DL
///   bytes 9..12 optional:  MBR-UL/DL, GBR-UL/DL with the 0..65535kbps coding
///
/// We only decode the QCI + the four byte-coded bitrates; extended
/// bytes get passed through as hex so that bandwidth-heavy QCI 9 PDP
/// contexts still show useful information.
pub fn decode_eps_qos(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let qci = bytes[0];
    let mut entries = vec![DecodedIe {
        iei: None,
        name: "QCI".into(),
        value: IeValue::Named { code: qci as u32, name: qci_name(qci).into() },
        raw_hex: format!("{qci:02X}"),
    }];
    if bytes.len() >= 5 {
        for (i, name) in ["MBR UL", "MBR DL", "GBR UL", "GBR DL"].iter().enumerate() {
            entries.push(DecodedIe {
                iei: None,
                name: (*name).into(),
                value: IeValue::U8 { value: bytes[1 + i] },
                raw_hex: format!("{:02X}", bytes[1 + i]),
            });
        }
    }
    if bytes.len() > 5 {
        entries.push(DecodedIe {
            iei: None,
            name: "Extended bitrates".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - 5) },
            raw_hex: hex(&bytes[5..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "EPS QoS".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// Best-effort label for the standardized QCI values. Caller renders the
/// numeric code alongside this string.
pub fn qci_name(qci: u8) -> &'static str {
    match qci {
        1 => "Conversational voice",
        2 => "Conversational video",
        3 => "Real-time gaming",
        4 => "Non-conv. video buffered",
        5 => "IMS signalling",
        6 | 7 | 8 | 9 => "Default best-effort",
        65 => "Mission-critical user plane PTT voice",
        66 => "Non-mission-critical PTT voice",
        67 => "Mission-critical video",
        69 => "Mission-critical signalling",
        70 => "Mission-critical data",
        75 => "V2X messages",
        79 => "V2X messages (delay-tolerant)",
        _ => "operator-specific / reserved",
    }
}

/// APN-AMBR — 2 or 4 or 8 bytes carrying UL/DL bitrate octets per
/// TS 24.301 §9.9.4.2. We expose the raw coded values; UI decides
/// whether to translate to kbps/Mbps.
pub fn decode_apn_ambr(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 2 {
        return None;
    }
    let mut entries = vec![
        DecodedIe {
            iei: None,
            name: "AMBR DL (legacy)".into(),
            value: IeValue::U8 { value: bytes[0] },
            raw_hex: format!("{:02X}", bytes[0]),
        },
        DecodedIe {
            iei: None,
            name: "AMBR UL (legacy)".into(),
            value: IeValue::U8 { value: bytes[1] },
            raw_hex: format!("{:02X}", bytes[1]),
        },
    ];
    if bytes.len() >= 4 {
        entries.push(DecodedIe {
            iei: None,
            name: "AMBR DL (ext)".into(),
            value: IeValue::U8 { value: bytes[2] },
            raw_hex: format!("{:02X}", bytes[2]),
        });
        entries.push(DecodedIe {
            iei: None,
            name: "AMBR UL (ext)".into(),
            value: IeValue::U8 { value: bytes[3] },
            raw_hex: format!("{:02X}", bytes[3]),
        });
    }
    if bytes.len() >= 6 {
        entries.push(DecodedIe {
            iei: None,
            name: "AMBR DL (ext-2)".into(),
            value: IeValue::U8 { value: bytes[4] },
            raw_hex: format!("{:02X}", bytes[4]),
        });
        entries.push(DecodedIe {
            iei: None,
            name: "AMBR UL (ext-2)".into(),
            value: IeValue::U8 { value: bytes[5] },
            raw_hex: format!("{:02X}", bytes[5]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "APN-AMBR".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// TS 24.501 §9.11.4.13 QoS Rules — a length-prefixed list of rules.
/// Each rule:
///   1 byte:   QoS Rule Identifier (1..255)
///   2 bytes:  rule length (big-endian)
///   1 byte:   high 3 bits = rule operation code, low 5 = number of packet filters
///   N bytes:  packet filter list (skipped over with self-described length)
///   1 byte:   QoS rule precedence
///   1 byte:   high bit + QFI in low 6 bits
///
/// Rule operation code (3-bit):
///   1 = create
///   2 = delete
///   3 = modify-and-replace
///   4 = modify-and-add
///   5 = modify-and-delete
///   6 = modify-and-replace (no filters)
pub fn decode_qos_rules(bytes: &[u8]) -> Option<DecodedIe> {
    let mut rules = Vec::new();
    let mut i = 0;
    while i + 4 <= bytes.len() {
        let rule_id = bytes[i];
        let rule_len = u16::from_be_bytes([bytes[i + 1], bytes[i + 2]]) as usize;
        if rule_id == 0 || i + 3 + rule_len > bytes.len() {
            break;
        }
        let body = &bytes[i + 3..i + 3 + rule_len];
        let op_byte = body[0];
        let op = (op_byte >> 5) & 0x07;
        let num_filters = op_byte & 0x1F;
        let op_name = match op {
            1 => "create",
            2 => "delete",
            3 => "modify-replace",
            4 => "modify-add",
            5 => "modify-delete",
            6 => "modify-replace (no filters)",
            _ => "reserved",
        };
        let mut rule_entries = vec![
            DecodedIe {
                iei: None,
                name: "Rule ID".into(),
                value: IeValue::U8 { value: rule_id },
                raw_hex: format!("{rule_id:02X}"),
            },
            DecodedIe {
                iei: None,
                name: "Operation".into(),
                value: IeValue::Named { code: op as u32, name: op_name.into() },
                raw_hex: format!("{op_byte:02X}"),
            },
            DecodedIe {
                iei: None,
                name: "Packet filter count".into(),
                value: IeValue::U8 { value: num_filters },
                raw_hex: String::new(),
            },
        ];
        // Skip packet filter list. Each filter when present:
        //   byte 0: direction (high 2) + filter id (low 4)
        //   byte 1: filter length
        //   <length> bytes of components
        let mut j = 1;
        for _ in 0..num_filters {
            if j + 2 > body.len() {
                break;
            }
            let dir = (body[j] >> 4) & 0x03;
            let filter_id = body[j] & 0x0F;
            let flen = body[j + 1] as usize;
            if j + 2 + flen > body.len() {
                break;
            }
            rule_entries.push(DecodedIe {
                iei: None,
                name: "Packet filter".into(),
                value: IeValue::Text {
                    value: format!(
                        "id {} dir {} ({} bytes)",
                        filter_id,
                        match dir {
                            1 => "downlink",
                            2 => "uplink",
                            3 => "bidirectional",
                            _ => "pre-Rel-7",
                        },
                        flen
                    ),
                },
                raw_hex: hex(&body[j..j + 2 + flen]),
            });
            j += 2 + flen;
        }
        // After filters: precedence + QFI (when present)
        if j + 1 < body.len() {
            rule_entries.push(DecodedIe {
                iei: None,
                name: "Precedence".into(),
                value: IeValue::U8 { value: body[j] },
                raw_hex: format!("{:02X}", body[j]),
            });
            rule_entries.push(DecodedIe {
                iei: None,
                name: "QFI".into(),
                value: IeValue::U8 { value: body[j + 1] & 0x3F },
                raw_hex: format!("{:02X}", body[j + 1]),
            });
        }
        rules.push(DecodedIe {
            iei: None,
            name: "QoS rule".into(),
            value: IeValue::List { entries: rule_entries },
            raw_hex: hex(&bytes[i..i + 3 + rule_len]),
        });
        i += 3 + rule_len;
    }
    if rules.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: "QoS rules".into(),
        value: IeValue::List { entries: rules },
        raw_hex: hex(bytes),
    })
}

/// TS 24.501 §9.11.4.12 QoS Flow Descriptions. List of:
///   byte 0:   QFI in low 6 bits
///   byte 1:   bit7 = unused, bits 6..4 = operation code (1=create/4=modify/etc),
///             bits 3..0 = number of parameters (extra bytes that follow)
///   N bytes:  per-parameter (id 1byte + len 1byte + value)
pub fn decode_qos_flow_descriptions(bytes: &[u8]) -> Option<DecodedIe> {
    let mut flows = Vec::new();
    let mut i = 0;
    while i + 3 <= bytes.len() {
        let qfi = bytes[i] & 0x3F;
        let b1 = bytes[i + 1];
        let op = (b1 >> 4) & 0x07;
        let n_params = bytes[i + 2] & 0x3F;
        let op_name = match op {
            1 => "create",
            2 => "delete",
            3 => "modify",
            _ => "reserved",
        };
        let mut flow_entries = vec![
            DecodedIe {
                iei: None,
                name: "QFI".into(),
                value: IeValue::U8 { value: qfi },
                raw_hex: format!("{:02X}", bytes[i]),
            },
            DecodedIe {
                iei: None,
                name: "Operation".into(),
                value: IeValue::Named { code: op as u32, name: op_name.into() },
                raw_hex: format!("{b1:02X}"),
            },
            DecodedIe {
                iei: None,
                name: "Parameter count".into(),
                value: IeValue::U8 { value: n_params },
                raw_hex: format!("{:02X}", bytes[i + 2]),
            },
        ];
        let mut j = i + 3;
        for _ in 0..n_params {
            if j + 2 > bytes.len() {
                break;
            }
            let pid = bytes[j];
            let plen = bytes[j + 1] as usize;
            if j + 2 + plen > bytes.len() {
                break;
            }
            let pname = match pid {
                0x01 => "5QI",
                0x02 => "GFBR UL",
                0x03 => "GFBR DL",
                0x04 => "MFBR UL",
                0x05 => "MFBR DL",
                0x06 => "Averaging window",
                0x07 => "EPS bearer identity",
                _ => "vendor-specific",
            };
            flow_entries.push(DecodedIe {
                iei: None,
                name: pname.into(),
                value: IeValue::Text { value: format!("id {pid:02X}, {plen} bytes") },
                raw_hex: hex(&bytes[j..j + 2 + plen]),
            });
            j += 2 + plen;
        }
        flows.push(DecodedIe {
            iei: None,
            name: "QoS flow".into(),
            value: IeValue::List { entries: flow_entries },
            raw_hex: hex(&bytes[i..j]),
        });
        i = j;
    }
    if flows.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: "QoS flow descriptions".into(),
        value: IeValue::List { entries: flows },
        raw_hex: hex(bytes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eps_qos_qci9() {
        let ie = decode_eps_qos(&[0x09, 0x00, 0x00, 0x00, 0x00]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                match &entries[0].value {
                    IeValue::Named { code: 9, name } => assert!(name.contains("Default")),
                    v => panic!("QCI: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn apn_ambr_2bytes() {
        let ie = decode_apn_ambr(&[0xFE, 0xFE]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                assert_eq!(entries.len(), 2);
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    /// QoS rule with two packet filters: rule_id=1, len=18,
    /// op=create + 2 filters, then precedence + QFI.
    #[test]
    fn qos_rules_two_filters() {
        // Filter 1: dir=uplink, id=1, len=3, body 11 22 33
        // Filter 2: dir=downlink, id=2, len=3, body 44 55 66
        // Body = op_byte(1) + 2*filter(5) + precedence(1) + qfi(1) = 13 bytes
        let buf = [
            // rule_id, len_hi, len_lo (rule_len = 13 = 0x0D)
            0x01, 0x00, 0x0D,
            // op_byte: (1<<5) | 2 filters = 0x22
            0x22,
            // filter 1
            0x21, 0x03, 0x11, 0x22, 0x33,
            // filter 2
            0x12, 0x03, 0x44, 0x55, 0x66,
            // precedence + QFI
            0xFE, 0x06,
        ];
        let ie = decode_qos_rules(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                assert_eq!(entries.len(), 1);
                match &entries[0].value {
                    IeValue::List { entries: rule } => {
                        // rule_id, op, count, filter1, filter2, precedence, qfi
                        assert!(rule.len() >= 5);
                        let filter_count = rule
                            .iter()
                            .filter(|e| e.name == "Packet filter")
                            .count();
                        assert_eq!(filter_count, 2);
                        let qfi = rule.iter().find(|e| e.name == "QFI").unwrap();
                        match &qfi.value {
                            IeValue::U8 { value: 6 } => (),
                            v => panic!("QFI: {v:?}"),
                        }
                    }
                    v => panic!("rule entry: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn qos_flow_descriptions_basic() {
        // QFI=5, op=create, 1 param (5QI)
        let buf = [0x05, 0x10, 0x01, 0x01, 0x01, 0x09];
        let ie = decode_qos_flow_descriptions(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                match &entries[0].value {
                    IeValue::List { entries: flow } => {
                        match &flow[0].value {
                            IeValue::U8 { value: 5 } => (),
                            v => panic!("QFI: {v:?}"),
                        }
                    }
                    v => panic!("flow: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }
}
