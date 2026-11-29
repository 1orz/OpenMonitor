//! Mobile identity IEs — IMSI, IMEI, IMEISV, GUTI (LTE), 5G-GUTI / SUCI / 5G-S-TMSI / IMEI (5G).
//!
//! Privacy: every decoded identity is **redacted** before being exposed to
//! the UI / IPC. Only the MCC + MNC prefix (first 5–6 digits) and the last
//! 2 digits are kept; everything in between becomes `*`. The raw bytes
//! remain available in `DecodedIe::raw_hex` for power users who explicitly
//! drop privacy mode (not exposed yet — UI gates this behind a setting).
//!
//! References:
//! - TS 24.301 §9.9.3.12  — EPS Mobile Identity (LTE)
//! - TS 24.501 §9.11.3.4 — 5GS Mobile Identity (5G)

use super::{plmn::decode_plmn_bcd, DecodedIe, IeValue};

/// TS 24.301 §9.9.3.12 — EPS Mobile Identity (LTE EMM messages).
///
/// First byte encodes the identity type in the low 3 bits:
/// - 0b001 (1) → IMSI
/// - 0b010 (2) → IMEI
/// - 0b011 (3) → IMEISV (not currently emitted by network)
/// - 0b100 (4) → TMSI / GUTI (TMSI alone is rare; GUTI is the common case)
/// - 0b110 (6) → GUTI
///
/// IMSI/IMEI digits are interleaved BCD (4 bits low/high per byte).
pub fn decode_lte_mobile_identity(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let ty = bytes[0] & 0x07;
    let raw = super::hex(bytes);
    match ty {
        1 => {
            let digits = decode_bcd_imsi(bytes)?;
            Some(DecodedIe {
                iei: None,
                name: "EPS mobile identity".into(),
                value: IeValue::MobileIdentity {
                    identity_kind: "IMSI".into(),
                    redacted: redact_imsi(&digits),
                },
                raw_hex: raw,
            })
        }
        2 | 3 => {
            let digits = decode_bcd_imei(bytes)?;
            let kind = if ty == 2 { "IMEI" } else { "IMEISV" };
            Some(DecodedIe {
                iei: None,
                name: "EPS mobile identity".into(),
                value: IeValue::MobileIdentity {
                    identity_kind: kind.into(),
                    redacted: redact_imei(&digits),
                },
                raw_hex: raw,
            })
        }
        6 => {
            // GUTI = type byte + 3-byte PLMN + 2-byte MMEGroupID + 1-byte MMECode + 4-byte M-TMSI.
            if bytes.len() < 11 {
                return None;
            }
            let plmn = decode_plmn_bcd(&bytes[1..4]).map(|(mcc, mnc)| format!("{mcc}{mnc}"));
            let mtmsi = u32::from_be_bytes([bytes[7], bytes[8], bytes[9], bytes[10]]);
            Some(DecodedIe {
                iei: None,
                name: "EPS mobile identity".into(),
                value: IeValue::MobileIdentity {
                    identity_kind: "GUTI".into(),
                    redacted: format!(
                        "{}/M-TMSI=********{:04X}",
                        plmn.unwrap_or_else(|| "?????".into()),
                        mtmsi & 0xFFFF,
                    ),
                },
                raw_hex: raw,
            })
        }
        _ => None,
    }
}

/// TS 24.501 §9.11.3.4 — 5GS Mobile Identity (5G NAS messages).
///
/// Low 3 bits of byte 0:
/// - 0b000 (0) → No identity
/// - 0b001 (1) → SUCI
/// - 0b010 (2) → 5G-GUTI
/// - 0b011 (3) → IMEI
/// - 0b100 (4) → 5G-S-TMSI
/// - 0b101 (5) → IMEISV
/// - 0b110 (6) → MAC address (non-3GPP)
/// - 0b111 (7) → EUI-64
pub fn decode_nr_mobile_identity(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let ty = bytes[0] & 0x07;
    let raw = super::hex(bytes);
    let kind = match ty {
        0 => "No identity",
        1 => "SUCI",
        2 => "5G-GUTI",
        3 => "IMEI",
        4 => "5G-S-TMSI",
        5 => "IMEISV",
        6 => "MAC address",
        7 => "EUI-64",
        _ => "Reserved",
    };

    let redacted = match ty {
        2 => decode_nr_guti(bytes).unwrap_or_else(|| "?".into()),
        1 => decode_suci(bytes).unwrap_or_else(|| "?".into()),
        3 | 5 => {
            // IMEI / IMEISV — BCD across remaining bytes.
            decode_bcd_imei(&bytes[1..])
                .map(|d| redact_imei(&d))
                .unwrap_or_else(|| "?".into())
        }
        _ => format!("({})", kind),
    };
    Some(DecodedIe {
        iei: None,
        name: "5GS mobile identity".into(),
        value: IeValue::MobileIdentity {
            identity_kind: kind.into(),
            redacted,
        },
        raw_hex: raw,
    })
}

fn decode_nr_guti(bytes: &[u8]) -> Option<String> {
    // 5G-GUTI: type byte + 3B PLMN + 1B AMF Region + 1B AMF Set high byte +
    //          AMF Set low / AMF Pointer (bit-packed) + 4B 5G-TMSI.
    // Simpler representation: keep PLMN visible, show 5G-TMSI's last 4 hex.
    if bytes.len() < 11 {
        return None;
    }
    let (mcc, mnc) = decode_plmn_bcd(&bytes[1..4])?;
    let tmsi = u32::from_be_bytes([bytes[7], bytes[8], bytes[9], bytes[10]]);
    Some(format!(
        "{}{}/5G-TMSI=********{:04X}",
        mcc,
        mnc,
        tmsi & 0xFFFF,
    ))
}

fn decode_suci(bytes: &[u8]) -> Option<String> {
    // SUCI: type byte + supi_format(half) + supi_protection(half) + identifier.
    // For privacy we ONLY show the protection scheme + PLMN if present.
    if bytes.len() < 4 {
        return None;
    }
    let supi_format = (bytes[1] >> 4) & 0x0F;
    let protection = (bytes[2]) & 0x0F;
    let plmn = decode_plmn_bcd(&bytes[3..])
        .map(|(mcc, mnc)| format!("{mcc}{mnc}"))
        .unwrap_or_else(|| "?".into());
    let fmt_name = match supi_format {
        0 => "IMSI",
        1 => "NAI",
        _ => "?",
    };
    let prot_name = match protection {
        0 => "null-scheme",
        1 => "ECIES-A",
        2 => "ECIES-B",
        _ => "vendor",
    };
    Some(format!("{fmt_name}/{prot_name}/PLMN={plmn}/MSIN=***"))
}

/// Pull IMSI digits from EPS Mobile Identity bytes. First byte's high
/// nibble is digit 1, then each subsequent byte: low nibble = digit n,
/// high nibble = digit n+1.
fn decode_bcd_imsi(bytes: &[u8]) -> Option<String> {
    if bytes.is_empty() {
        return None;
    }
    let mut out = String::new();
    // First digit is in high nibble of byte 0.
    let d1 = (bytes[0] >> 4) & 0x0F;
    if d1 > 9 {
        return None;
    }
    out.push(char::from_digit(d1 as u32, 10)?);
    for &b in &bytes[1..] {
        let lo = b & 0x0F;
        let hi = (b >> 4) & 0x0F;
        if lo <= 9 {
            out.push(char::from_digit(lo as u32, 10)?);
        }
        if hi <= 9 {
            out.push(char::from_digit(hi as u32, 10)?);
        }
        // 0xF as a digit means padding -> stop.
        if hi == 0xF && lo <= 9 {
            break;
        }
    }
    if out.len() < 6 || out.len() > 15 {
        return None;
    }
    Some(out)
}

fn decode_bcd_imei(bytes: &[u8]) -> Option<String> {
    if bytes.is_empty() {
        return None;
    }
    let mut out = String::new();
    let d1 = (bytes[0] >> 4) & 0x0F;
    if d1 > 9 {
        return None;
    }
    out.push(char::from_digit(d1 as u32, 10)?);
    for &b in &bytes[1..] {
        let lo = b & 0x0F;
        let hi = (b >> 4) & 0x0F;
        if lo <= 9 {
            out.push(char::from_digit(lo as u32, 10)?);
        }
        if hi <= 9 {
            out.push(char::from_digit(hi as u32, 10)?);
        }
        if hi == 0xF && lo <= 9 {
            break;
        }
    }
    if out.len() < 14 || out.len() > 16 {
        return None;
    }
    Some(out)
}

/// Redact an IMSI: keep MCC (3) + MNC (2 or 3) prefix + last 2 of MSIN.
fn redact_imsi(s: &str) -> String {
    if s.len() < 7 {
        return "***".into();
    }
    // Best-effort prefix length — without the per-PLMN MNC-length oracle we
    // pick 5 (MCC+2-digit MNC). The exact length doesn't compromise privacy
    // because we always drop the middle MSIN.
    let prefix_len = 5.min(s.len() - 2);
    let suffix_len = 2.min(s.len() - prefix_len);
    let prefix = &s[..prefix_len];
    let suffix = &s[s.len() - suffix_len..];
    let middle_len = s.len() - prefix_len - suffix_len;
    let middle: String = std::iter::repeat('*').take(middle_len).collect();
    format!("{prefix}{middle}{suffix}")
}

/// Redact an IMEI / IMEISV: keep the 8-digit TAC prefix + last 2 digits.
fn redact_imei(s: &str) -> String {
    if s.len() < 10 {
        return "***".into();
    }
    let prefix = &s[..8];
    let suffix = &s[s.len() - 2..];
    let middle_len = s.len() - 10;
    let middle: String = std::iter::repeat('*').take(middle_len).collect();
    format!("{prefix}{middle}{suffix}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lte_imsi_redacted() {
        // Type=1 (IMSI), 15-digit IMSI "234100123456789":
        //   d1=2 (high nibble byte 0) + 0b001 type
        //   byte 0 = 0x21
        //   then digits: 3,4,1,0,0,1,2,3,4,5,6,7,8,9 packed as low|high
        //   bytes = 0x21, 0x43, 0x01, 0x10, 0x32, 0x54, 0x76, 0x98 — 8 bytes total
        let bytes = [0x21u8, 0x43, 0x01, 0x10, 0x32, 0x54, 0x76, 0x98];
        let ie = decode_lte_mobile_identity(&bytes).unwrap();
        match ie.value {
            IeValue::MobileIdentity { identity_kind, redacted } => {
                assert_eq!(identity_kind, "IMSI");
                // Prefix 5 digits + 2 trailing digits visible.
                assert!(redacted.starts_with("23410"));
                assert!(redacted.ends_with("89"));
                assert!(redacted.contains('*'));
            }
            v => panic!("expected MobileIdentity, got {v:?}"),
        }
    }

    #[test]
    fn lte_imei_redacted() {
        // Type=2 (IMEI), 15-digit "351234567890123":
        //   byte 0 = 0x3<<4 | 0x2 = 0x32  (d1=3, type=2)
            //   remaining: 5,1,2,3,4,5,6,7,8,9,0,1,2,3 → packed low|high
            //   0x15 0x32 0x54 0x76 0x98 0x10 0x32 then a final pad
        let bytes = [0x32u8, 0x15, 0x32, 0x54, 0x76, 0x98, 0x10, 0xF3];
        let ie = decode_lte_mobile_identity(&bytes).unwrap();
        match ie.value {
            IeValue::MobileIdentity { identity_kind, redacted } => {
                assert_eq!(identity_kind, "IMEI");
                assert!(redacted.starts_with("35123456"), "got {redacted}");
                assert!(redacted.contains('*'), "got {redacted}");
            }
            v => panic!("expected MobileIdentity, got {v:?}"),
        }
    }

    #[test]
    fn lte_guti_redacted() {
        // Type=6 GUTI: 11 bytes = type + PLMN(3) + MMEGroupID(2) + MMECode(1) + M-TMSI(4)
        let bytes = [
            0x16, // type=6 + d1 (unused for GUTI)
            0x32, 0xF4, 0x01, // PLMN 234 / 10
            0x00, 0x42, // MMEGroupID
            0x07, // MMECode
            0xDE, 0xAD, 0xBE, 0xEF, // M-TMSI
        ];
        let ie = decode_lte_mobile_identity(&bytes).unwrap();
        match ie.value {
            IeValue::MobileIdentity { identity_kind, redacted } => {
                assert_eq!(identity_kind, "GUTI");
                assert!(redacted.contains("23410"), "got {redacted}");
                assert!(redacted.contains("BEEF"), "got {redacted}");
                assert!(redacted.contains('*'), "got {redacted}");
            }
            v => panic!("expected MobileIdentity, got {v:?}"),
        }
    }

    #[test]
    fn nr_5g_guti() {
        let bytes = [
            0x02, // type=2 (5G-GUTI)
            0x32, 0xF4, 0x01, // PLMN
            0x00, 0x00, 0x00, // AMF region/set/pointer
            0xCA, 0xFE, 0xBA, 0xBE, // 5G-TMSI
        ];
        let ie = decode_nr_mobile_identity(&bytes).unwrap();
        match ie.value {
            IeValue::MobileIdentity { identity_kind, redacted } => {
                assert_eq!(identity_kind, "5G-GUTI");
                assert!(redacted.contains("23410"), "got {redacted}");
                assert!(redacted.contains("BABE"), "got {redacted}");
            }
            v => panic!("expected MobileIdentity, got {v:?}"),
        }
    }

    #[test]
    fn nr_suci_null_scheme() {
        // SUCI: type=1, SUPI fmt IMSI, protection null-scheme, then PLMN.
        let bytes = [0x01, 0x00, 0x00, 0x32, 0xF4, 0x01]; // PLMN 234/10
        let ie = decode_nr_mobile_identity(&bytes).unwrap();
        match ie.value {
            IeValue::MobileIdentity { identity_kind, redacted } => {
                assert_eq!(identity_kind, "SUCI");
                assert!(redacted.contains("PLMN=23410"), "got {redacted}");
                assert!(redacted.contains("null-scheme"), "got {redacted}");
            }
            v => panic!("expected MobileIdentity, got {v:?}"),
        }
    }
}
