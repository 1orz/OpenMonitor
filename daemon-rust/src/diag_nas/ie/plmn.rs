//! PLMN identifier decoding. PLMN IDs are encoded as 3 BCD bytes:
//!
//! ```text
//!   byte 0:   MCC digit 2 (high) | MCC digit 1 (low)
//!   byte 1:   MNC digit 3 (high) | MCC digit 3 (low)
//!   byte 2:   MNC digit 2 (high) | MNC digit 1 (low)
//! ```
//!
//! MNC digit 3 is `0xF` when the MNC is 2-digit.
//!
//! Reference: TS 24.008 §10.5.1.3.

use super::{DecodedIe, IeValue};

/// Decode 3 BCD bytes into (MCC, MNC) as decimal strings. MNC may be 2 or
/// 3 digits depending on whether `MNC digit 3 == 0xF` in the encoded form.
pub fn decode_plmn_bcd(bytes: &[u8]) -> Option<(String, String)> {
    if bytes.len() < 3 {
        return None;
    }
    let b0 = bytes[0];
    let b1 = bytes[1];
    let b2 = bytes[2];

    let mcc_d1 = b0 & 0x0F;
    let mcc_d2 = (b0 >> 4) & 0x0F;
    let mcc_d3 = b1 & 0x0F;
    let mnc_d3 = (b1 >> 4) & 0x0F;
    let mnc_d1 = b2 & 0x0F;
    let mnc_d2 = (b2 >> 4) & 0x0F;

    // Each digit must be 0..=9 except mnc_d3 which may be 0xF (2-digit MNC).
    let valid =
        mcc_d1 <= 9 && mcc_d2 <= 9 && mcc_d3 <= 9 && mnc_d1 <= 9 && mnc_d2 <= 9 &&
        (mnc_d3 <= 9 || mnc_d3 == 0xF);
    if !valid {
        return None;
    }
    let mcc = format!("{mcc_d1}{mcc_d2}{mcc_d3}");
    let mnc = if mnc_d3 == 0xF {
        format!("{mnc_d1}{mnc_d2}")
    } else {
        format!("{mnc_d1}{mnc_d2}{mnc_d3}")
    };
    Some((mcc, mnc))
}

/// TS 24.301 §9.9.3.32 — Tracking area identity = 3-byte PLMN + 2-byte TAC.
pub fn decode_lte_tai(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 5 {
        return None;
    }
    let (mcc, mnc) = decode_plmn_bcd(&bytes[..3])?;
    let tac = u16::from_be_bytes([bytes[3], bytes[4]]) as u32;
    Some(DecodedIe {
        iei: None,
        name: "Tracking area identity".into(),
        value: IeValue::Tai { mcc, mnc, tac },
        raw_hex: super::hex(&bytes[..5]),
    })
}

/// TS 24.501 §9.11.3.8 — 5GS Tracking area identity = 3-byte PLMN + 3-byte TAC.
pub fn decode_nr_5gs_tai(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.len() < 6 {
        return None;
    }
    let (mcc, mnc) = decode_plmn_bcd(&bytes[..3])?;
    let tac = ((bytes[3] as u32) << 16) | ((bytes[4] as u32) << 8) | (bytes[5] as u32);
    Some(DecodedIe {
        iei: None,
        name: "5GS tracking area identity".into(),
        value: IeValue::Tai { mcc, mnc, tac },
        raw_hex: super::hex(&bytes[..6]),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn three_digit_mnc() {
        // MCC=460 MNC=011 (China Mobile internal-ish — purely a layout test)
        // Encoding: 64 0F 11 (LSB-first nibble per spec)
        let (mcc, mnc) = decode_plmn_bcd(&[0x64, 0x00, 0x11]).unwrap();
        assert_eq!(mcc, "460");
        assert_eq!(mnc, "110"); // 3-digit because mnc_d3 (high nibble of byte 1) = 0
    }

    #[test]
    fn two_digit_mnc_when_padding_f() {
        // MCC=310 MNC=410 (T-Mobile US) — full PLMN bytes 13 00 14 (3-digit)
        // For a 2-digit MNC like "01": MCC=234 (UK) MNC=10 → 32 F4 01
        let (mcc, mnc) = decode_plmn_bcd(&[0x32, 0xF4, 0x01]).unwrap();
        assert_eq!(mcc, "234");
        assert_eq!(mnc, "10");
    }

    #[test]
    fn lte_tai_round_trip() {
        let bytes = [0x32, 0xF4, 0x01, 0x12, 0x34]; // MCC=234, MNC=10, TAC=0x1234
        let ie = decode_lte_tai(&bytes).unwrap();
        match ie.value {
            IeValue::Tai { mcc, mnc, tac } => {
                assert_eq!(mcc, "234");
                assert_eq!(mnc, "10");
                assert_eq!(tac, 0x1234);
            }
            other => panic!("expected Tai, got {other:?}"),
        }
    }

    #[test]
    fn nr_tai_24bit_tac() {
        let bytes = [0x32, 0xF4, 0x01, 0xAB, 0xCD, 0xEF];
        let ie = decode_nr_5gs_tai(&bytes).unwrap();
        match ie.value {
            IeValue::Tai { tac, .. } => assert_eq!(tac, 0xABCDEF),
            other => panic!("expected Tai, got {other:?}"),
        }
    }

    #[test]
    fn invalid_bcd_returns_none() {
        assert!(decode_plmn_bcd(&[0xAB, 0xCD, 0xEF]).is_none()); // A>9 invalid
    }
}
