//! Authentication-related IEs:
//! - NAS Key Set Identifier (KSI / KSIasme / ngKSI)            TS 24.301 §9.9.3.21 / TS 24.501 §9.11.3.32
//! - Authentication parameter RAND                              TS 24.301 §9.9.3.3  / TS 24.501 §9.11.3.16
//! - Authentication parameter AUTN                              TS 24.301 §9.9.3.2  / TS 24.501 §9.11.3.15
//! - Authentication response parameter RES (LTE)                TS 24.301 §9.9.3.4
//! - ABBA (Authentication Binding Bits)                         TS 24.501 §9.11.3.10
//! - EAP message (EAP-AKA' carrier for 5G primary auth)         TS 24.501 §9.11.2.2 (RFC 3748 envelope)
//!
//! The shape is "type-3 fixed-length value" except for RES (4–16) / ABBA
//! (variable) / EAP (variable). RAND/AUTN are always 16 bytes; we don't
//! truncate them but we don't print them either — they're security
//! material and we keep the raw bytes in `raw_hex` only.

use super::{hex, DecodedIe, IeValue};

/// NAS Key Set Identifier: 4-bit value occupying the low nibble of a
/// single byte. Bits 3..1 are the KSI value 0..7, bit 0 is the TSC
/// (Type-of-Security-Context) flag. The high nibble holds the IEI for
/// type-1 IEs (half-octet); when the IE is type-3 the IEI was already
/// consumed and the byte contains only the value.
pub fn decode_ksi(bytes: &[u8], name: &str) -> Option<DecodedIe> {
    let b = *bytes.first()?;
    let ksi = b & 0x07;
    let tsc = (b >> 3) & 0x01;
    let label = match ksi {
        7 => "no key available".to_string(),
        v => format!("KSI {v}"),
    };
    let mut entries = Vec::with_capacity(2);
    entries.push(DecodedIe {
        iei: None,
        name: "Value".into(),
        value: IeValue::Named { code: ksi as u32, name: label },
        raw_hex: format!("{ksi:X}"),
    });
    entries.push(DecodedIe {
        iei: None,
        name: "TSC".into(),
        value: IeValue::Named {
            code: tsc as u32,
            name: if tsc == 0 { "native" } else { "mapped" }.into(),
        },
        raw_hex: format!("{tsc:X}"),
    });
    Some(DecodedIe {
        iei: None,
        name: name.to_string(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// Fixed-length opaque security material (RAND / AUTN). The first byte of
/// AUTN/RAND IE is sometimes preceded by an IEI; the dispatcher strips
/// that, so this helper expects the raw 16-byte value.
pub fn decode_fixed_blob(bytes: &[u8], expected_len: usize, name: &str) -> Option<DecodedIe> {
    if bytes.len() < expected_len {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: name.to_string(),
        value: IeValue::Text { value: format!("{} bytes", bytes.len()) },
        raw_hex: hex(&bytes[..expected_len]),
    })
}

/// LTE Authentication response parameter RES — 4..16 bytes opaque.
pub fn decode_res(bytes: &[u8]) -> Option<DecodedIe> {
    if !(4..=16).contains(&bytes.len()) {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: "Authentication response (RES)".into(),
        value: IeValue::Text { value: format!("{} bytes", bytes.len()) },
        raw_hex: hex(bytes),
    })
}

/// 5GMM ABBA — first byte is length-of-contents, rest is the binding
/// string. The IE wrapper already gave us the contents minus the IEI;
/// ABBA itself is TLV so the dispatcher's bytes are post-length.
pub fn decode_abba(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    Some(DecodedIe {
        iei: None,
        name: "ABBA".into(),
        value: IeValue::Text { value: format!("{} bytes", bytes.len()) },
        raw_hex: hex(bytes),
    })
}

/// EAP message envelope — RFC 3748:
///   byte 0: code (1=Request, 2=Response, 3=Success, 4=Failure)
///   byte 1: identifier
///   bytes 2..4: length (big-endian, total EAP packet length)
///   byte 4 (when length >= 5): type (when code is Request/Response)
pub fn decode_eap(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 4 {
        return None;
    }
    let code = bytes[0];
    let id = bytes[1];
    let len = u16::from_be_bytes([bytes[2], bytes[3]]);
    let code_name = match code {
        1 => "Request",
        2 => "Response",
        3 => "Success",
        4 => "Failure",
        _ => "Unknown",
    };
    let mut entries = Vec::with_capacity(4);
    entries.push(DecodedIe {
        iei: None,
        name: "Code".into(),
        value: IeValue::Named { code: code as u32, name: code_name.into() },
        raw_hex: format!("{code:02X}"),
    });
    entries.push(DecodedIe {
        iei: None,
        name: "Identifier".into(),
        value: IeValue::U8 { value: id },
        raw_hex: format!("{id:02X}"),
    });
    entries.push(DecodedIe {
        iei: None,
        name: "Length".into(),
        value: IeValue::U16 { value: len },
        raw_hex: format!("{:02X} {:02X}", bytes[2], bytes[3]),
    });
    if (code == 1 || code == 2) && bytes.len() >= 5 {
        let ty = bytes[4];
        let ty_name = match ty {
            1 => "Identity",
            3 => "Nak",
            4 => "MD5-Challenge",
            13 => "EAP-TLS",
            18 => "EAP-SIM",
            23 => "EAP-AKA",
            50 => "EAP-AKA'",
            _ => "other",
        };
        entries.push(DecodedIe {
            iei: None,
            name: "Type".into(),
            value: IeValue::Named { code: ty as u32, name: ty_name.into() },
            raw_hex: format!("{ty:02X}"),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "EAP message".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ksi_value_and_tsc() {
        // KSI=3, TSC=mapped (bit3=1 → 0x0B = 0000 1011)
        let ie = decode_ksi(&[0x0B], "ngKSI").unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                assert_eq!(entries.len(), 2);
                match &entries[0].value {
                    IeValue::Named { code: 3, .. } => (),
                    v => panic!("KSI: {v:?}"),
                }
                match &entries[1].value {
                    IeValue::Named { code: 1, name } => assert!(name.contains("mapped")),
                    v => panic!("TSC: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn rand_16_bytes() {
        let raw: [u8; 16] = [0xDE; 16];
        let ie = decode_fixed_blob(&raw, 16, "RAND").unwrap();
        assert!(ie.raw_hex.starts_with("DE DE"));
    }

    #[test]
    fn eap_request_aka_prime() {
        let buf = [0x01, 0x05, 0x00, 0x14, 0x32, 0x01, 0x00, 0x00];
        let ie = decode_eap(&buf).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                match &entries[0].value {
                    IeValue::Named { code: 1, name } => assert_eq!(name, "Request"),
                    v => panic!("code: {v:?}"),
                }
                match &entries[3].value {
                    IeValue::Named { code: 50, name } => assert_eq!(name, "EAP-AKA'"),
                    v => panic!("type: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn res_length_bounds() {
        assert!(decode_res(&[1, 2, 3]).is_none());
        assert!(decode_res(&[1; 4]).is_some());
        assert!(decode_res(&[1; 16]).is_some());
        assert!(decode_res(&[1; 17]).is_none());
    }
}
