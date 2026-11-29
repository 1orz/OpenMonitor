//! Capability IEs:
//! - UE network capability (LTE)           TS 24.301 §9.9.3.34
//! - MS network capability                 TS 24.008 §10.5.5.12
//! - 5GMM capability                       TS 24.501 §9.11.3.1
//! - UE security capability (5G)           TS 24.501 §9.11.3.54
//!
//! All four IEs encode their features as bitmaps. We render the first
//! few bytes as named lists so the UI can show "EEA0/EEA1/EEA2 supported,
//! EEA3 not supported". The wire format leaves the trailing bytes
//! optional, so we degrade gracefully when the IE is shorter than
//! expected.

use super::{hex, DecodedIe, IeValue};

fn flag(name: &str, set: bool) -> DecodedIe {
    DecodedIe {
        iei: None,
        name: name.into(),
        value: IeValue::Named {
            code: set as u32,
            name: if set { "supported" } else { "not supported" }.into(),
        },
        raw_hex: String::new(),
    }
}

fn bit(byte: u8, position: u8) -> bool {
    ((byte >> position) & 0x01) != 0
}

/// TS 24.301 §9.9.3.34 UE Network Capability. Byte layout:
///   0: EEA bitmap   (bit 7 = EEA0, bit 6 = 128-EEA1, ...)
///   1: EIA bitmap
///   2..: UEA / UMTS keys, R10+ feature bits — variable length.
pub fn decode_ue_network_capability(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let mut entries = Vec::new();
    let eea = bytes[0];
    for i in 0..8 {
        entries.push(flag(&format!("EEA{i}"), bit(eea, 7 - i)));
    }
    if bytes.len() >= 2 {
        let eia = bytes[1];
        for i in 0..8 {
            entries.push(flag(&format!("EIA{i}"), bit(eia, 7 - i)));
        }
    }
    if bytes.len() >= 3 {
        let b2 = bytes[2];
        for i in 0..8 {
            entries.push(flag(&format!("UEA{i}"), bit(b2, 7 - i)));
        }
    }
    if bytes.len() >= 4 {
        let b3 = bytes[3];
        // bit 7 = UCS2 not preferred, bit 6..0 = UIA1..UIA7
        entries.push(flag("UCS2", bit(b3, 7)));
        for i in 1..=7 {
            entries.push(flag(&format!("UIA{i}"), bit(b3, 7 - i)));
        }
    }
    // R10+ feature bits — surface them as raw hex (too many to enumerate).
    if bytes.len() >= 5 {
        entries.push(DecodedIe {
            iei: None,
            name: "Extended capabilities".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - 4) },
            raw_hex: hex(&bytes[4..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "UE network capability".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// TS 24.008 §10.5.5.12 MS Network Capability — minimum 3 bytes; we
/// surface only the most actionable flags from byte 0/1 and otherwise
/// pass the rest through as a hex run.
pub fn decode_ms_network_capability(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let b0 = bytes[0];
    let mut entries = Vec::new();
    entries.push(flag("GEA1", bit(b0, 7)));
    entries.push(flag("SM caps over dedicated channels", bit(b0, 6)));
    entries.push(flag("SM caps over GPRS channels", bit(b0, 5)));
    entries.push(flag("UCS2", bit(b0, 4)));
    // bits 3..2 = SS Screening Indicator (2 bits)
    let ss = (b0 >> 2) & 0x03;
    entries.push(DecodedIe {
        iei: None,
        name: "SS screening".into(),
        value: IeValue::U8 { value: ss },
        raw_hex: String::new(),
    });
    entries.push(flag("SoLSA", bit(b0, 1)));
    entries.push(flag("Revision level", bit(b0, 0)));
    if bytes.len() >= 2 {
        let b1 = bytes[1];
        // GEA2..GEA7 across bytes 1..2; just expose the byte for now.
        for i in 0..8 {
            let n = i + 2;
            if (1..=7).contains(&n) {
                entries.push(flag(&format!("GEA{n}"), bit(b1, 7 - i)));
            }
        }
    }
    if bytes.len() >= 3 {
        entries.push(DecodedIe {
            iei: None,
            name: "Extended capabilities".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - 2) },
            raw_hex: hex(&bytes[2..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "MS network capability".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// TS 24.501 §9.11.3.1 5GMM Capability. Byte 0 carries the boolean
/// flags: SGC, 5G-IPHC-CP-CIoT, N3 data, 5G-CP-CIoT, RestrictEC, LPP,
/// HOAttach, S1Mode.
pub fn decode_5gmm_capability(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let b0 = bytes[0];
    let mut entries = vec![
        flag("SGC", bit(b0, 7)),
        flag("5G-IPHC-CP-CIoT", bit(b0, 6)),
        flag("N3 data", bit(b0, 5)),
        flag("5G-CP-CIoT", bit(b0, 4)),
        flag("RestrictEC", bit(b0, 3)),
        flag("LPP", bit(b0, 2)),
        flag("HO Attach", bit(b0, 1)),
        flag("S1 Mode", bit(b0, 0)),
    ];
    if bytes.len() >= 2 {
        let b1 = bytes[1];
        // Common bit-1 R16 capabilities surface
        entries.push(flag("RACS", bit(b1, 7)));
        entries.push(flag("NSSAA", bit(b1, 6)));
        entries.push(flag("5G-LCS", bit(b1, 5)));
        entries.push(flag("V2X CNPC5", bit(b1, 4)));
        entries.push(flag("V2X CEPC5", bit(b1, 3)));
        entries.push(flag("V2X", bit(b1, 2)));
        entries.push(flag("5G-EHC-CP-CIoT", bit(b1, 1)));
        entries.push(flag("Multiple UP", bit(b1, 0)));
    }
    if bytes.len() >= 3 {
        entries.push(DecodedIe {
            iei: None,
            name: "Extended capabilities".into(),
            value: IeValue::Text { value: format!("{} bytes", bytes.len() - 2) },
            raw_hex: hex(&bytes[2..]),
        });
    }
    Some(DecodedIe {
        iei: None,
        name: "5GMM capability".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

/// TS 24.501 §9.11.3.54 UE Security Capability. Two 8-bit fields:
///   byte 0: 5G-EA bitmap (NEA0 .. NEA7)
///   byte 1: 5G-IA bitmap (NIA0 .. NIA7)
/// Bytes 2..3 carry EUTRA EEA/EIA (when UE includes them). 4..5 carry
/// GPRS bitmap from earlier release.
pub fn decode_ue_security_capability(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 2 {
        return None;
    }
    let mut entries = Vec::new();
    let ea = bytes[0];
    let ia = bytes[1];
    for i in 0..8 {
        entries.push(flag(&format!("NEA{i}"), bit(ea, 7 - i)));
    }
    for i in 0..8 {
        entries.push(flag(&format!("NIA{i}"), bit(ia, 7 - i)));
    }
    if bytes.len() >= 4 {
        let eea = bytes[2];
        let eia = bytes[3];
        for i in 0..8 {
            entries.push(flag(&format!("EEA{i}"), bit(eea, 7 - i)));
        }
        for i in 0..8 {
            entries.push(flag(&format!("EIA{i}"), bit(eia, 7 - i)));
        }
    }
    Some(DecodedIe {
        iei: None,
        name: "UE security capability".into(),
        value: IeValue::List { entries },
        raw_hex: hex(bytes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// "All EEAs/EIAs except 0 supported" pattern.
    #[test]
    fn ue_network_capability_typical() {
        // EEA: 0111_1000 = EEA1+EEA2+EEA3 supported, EEA0+EEA4..7 not.
        // EIA: 0111_0000 = EIA1+EIA2+EIA3 supported.
        let ie = decode_ue_network_capability(&[0x78, 0x70]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                // entries[0] = EEA0 not supported, [1] = EEA1 supported, ...
                match &entries[0].value {
                    IeValue::Named { code: 0, .. } => (),
                    v => panic!("EEA0: {v:?}"),
                }
                match &entries[1].value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("EEA1: {v:?}"),
                }
                match &entries[8].value {
                    // EIA0
                    IeValue::Named { code: 0, .. } => (),
                    v => panic!("EIA0: {v:?}"),
                }
                match &entries[9].value {
                    // EIA1
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("EIA1: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn five_gmm_cap_s1_mode_supported() {
        let ie = decode_5gmm_capability(&[0x01]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                let s1 = entries.iter().find(|e| e.name == "S1 Mode").unwrap();
                match &s1.value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("S1 Mode: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }

    #[test]
    fn ue_security_cap_5g() {
        // NEA0+NEA1 supported, NEA2..7 not. NIA1+NIA2 supported.
        let ie = decode_ue_security_capability(&[0xC0, 0x60]).unwrap();
        match &ie.value {
            IeValue::List { entries } => {
                // entries[0..8] are NEA0..NEA7
                match &entries[0].value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("NEA0: {v:?}"),
                }
                match &entries[2].value {
                    IeValue::Named { code: 0, .. } => (),
                    v => panic!("NEA2: {v:?}"),
                }
                // entries[8..16] are NIA0..NIA7
                match &entries[9].value {
                    IeValue::Named { code: 1, .. } => (),
                    v => panic!("NIA1: {v:?}"),
                }
            }
            v => panic!("expected List, got {v:?}"),
        }
    }
}
