//! Bearer / session status IEs:
//! - EPS bearer context status        TS 24.301 §9.9.2.1
//! - Allowed PDU session status       TS 24.501 §9.11.3.13
//! - TFT (Traffic Flow Template)       TS 24.008 §10.5.6.12 (LTE re-use)
//!
//! Status bitmaps are 2 bytes covering EBIs 0..15 / PSI 0..15. The wire
//! convention is: byte 0 = EBI 7..0 (bit 0 = EBI 0), byte 1 = EBI 15..8.
//! TFT carries its own internal TLV-style packet filter list which we
//! summarise rather than fully expand.

use super::{hex, DecodedIe, IeValue};

fn bit_list(bytes: &[u8; 2], prefix: &str) -> Vec<DecodedIe> {
    let mask = u16::from_le_bytes(*bytes);
    let mut entries = Vec::with_capacity(16);
    for i in 0..16 {
        let set = (mask >> i) & 0x01 != 0;
        entries.push(DecodedIe {
            iei: None,
            name: format!("{prefix}{i}"),
            value: IeValue::Named {
                code: set as u32,
                name: if set { "active" } else { "inactive" }.into(),
            },
            raw_hex: String::new(),
        });
    }
    entries
}

/// EPS bearer context status — 2 bytes, EBI 0..15. Active EBI list is
/// the interesting subset; we still expose all 16 flags so the UI can
/// render the inactive ones if the user wants.
pub fn decode_eps_bearer_context_status(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 2 {
        return None;
    }
    let pair = [bytes[0], bytes[1]];
    let entries = bit_list(&pair, "EBI ");
    Some(DecodedIe {
        iei: None,
        name: "EPS bearer context status".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// Allowed / Active PDU session status — same shape as the EPS bearer
/// bitmap but for 5G PSI 0..15.
pub fn decode_pdu_session_status(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 2 {
        return None;
    }
    let pair = [bytes[0], bytes[1]];
    let entries = bit_list(&pair, "PSI ");
    Some(DecodedIe {
        iei: None,
        name: "PDU session status".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// TS 24.008 §10.5.6.12 Traffic Flow Template:
///   byte 0: high 3 = TFT op code, bit 4 = E-bit, low 4 = num packet filters
///   then N filter blocks, each:
///     byte 0: filter id (low 4) + direction (high 4)
///     byte 1: filter length
///     <len> bytes of components
pub fn decode_tft(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let head = bytes[0];
    let op = (head >> 5) & 0x07;
    let e_bit = (head >> 4) & 0x01;
    let n = (head & 0x0F) as usize;
    let op_name = match op {
        1 => "Create new TFT",
        2 => "Delete existing TFT",
        3 => "Add packet filters",
        4 => "Replace packet filters",
        5 => "Delete packet filters",
        6 => "No TFT operation",
        _ => "reserved",
    };
    let mut entries = vec![
        DecodedIe {
            iei: None,
            name: "Operation".into(),
            value: IeValue::Named { code: op as u32, name: op_name.into() },
            raw_hex: format!("{head:02X}"),
        },
        DecodedIe {
            iei: None,
            name: "E-bit".into(),
            value: IeValue::U8 { value: e_bit },
            raw_hex: String::new(),
        },
        DecodedIe {
            iei: None,
            name: "Filter count".into(),
            value: IeValue::U8 { value: n as u8 },
            raw_hex: String::new(),
        },
    ];
    let mut i = 1;
    for _ in 0..n {
        if i + 2 > bytes.len() {
            break;
        }
        let dir = (bytes[i] >> 4) & 0x03;
        let id = bytes[i] & 0x0F;
        let flen = bytes[i + 1] as usize;
        if i + 2 + flen > bytes.len() {
            break;
        }
        entries.push(DecodedIe {
            iei: None,
            name: "Packet filter".into(),
            value: IeValue::Text {
                value: format!(
                    "id {} dir {} ({} bytes)",
                    id,
                    match dir {
                        1 => "downlink",
                        2 => "uplink",
                        3 => "bidirectional",
                        _ => "pre-Rel-7",
                    },
                    flen
                ),
            },
            raw_hex: hex(&bytes[i..i + 2 + flen]),
        });
        i += 2 + flen;
    }
    if i < bytes.len() {
        entries.push(DecodedIe {
            iei: None,
            name: "Parameters list".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - i) },
            raw_hex: hex(&bytes[i..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "Traffic Flow Template".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eps_bearer_status_ebi_5_active() {
        // Set bit 5 in byte 0: 0x20
        let ie = decode_eps_bearer_context_status(&[0x20, 0x00]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                let ebi5 = &entries[5];
                assert_eq!(ebi5.name, "EBI 5");
                match &ebi5.value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("EBI5: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn pdu_session_status_psi_1() {
        let ie = decode_pdu_session_status(&[0x02, 0x00]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                let psi1 = &entries[1];
                match &psi1.value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("PSI1: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn tft_create_one_filter() {
        // op=1 (create), no E-bit, 1 filter; filter dir=uplink, id=1, len=3
        let buf = [0x21, 0x21, 0x03, 0xAA, 0xBB, 0xCC];
        let ie = decode_tft(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                let op = &entries[0];
                match &op.value {
                    IeValue::Named { code: 1, name } => assert!(name.contains("Create")),
                    v => panic!("op: {v:?}"),
                }
                let filter_count =
                    entries.iter().filter(|e| e.name == "Packet filter").count();
                assert_eq!(filter_count, 1);
            }
            v => panic!("expected List, got {v:?}"),
        }
    }
}
