//! S-NSSAI (Slice / Service Type) decoding. TS 24.501 §9.11.2.8.
//!
//! A single S-NSSAI is 1, 2, 4, 5, or 8 bytes:
//!
//! ```text
//!   1 byte:   SST
//!   2 bytes:  SST + length-of-this-S-NSSAI (rare in practice)
//!   4 bytes:  SST + SD (24-bit)
//!   5 bytes:  SST + SD + mapped-HPLMN SST
//!   8 bytes:  SST + SD + mapped-HPLMN SST + mapped-HPLMN SD
//! ```
//!
//! Standardized SST values (TS 23.501 §5.15.2.2):
//! - 1 = eMBB
//! - 2 = URLLC
//! - 3 = MIoT
//! - 4 = V2X
//! - 5 = HMTC (high-performance machine-type communications)
//! - 6 = HDLLC
//! - 7 = MIoT-HC
//! - 8 = SNPN
//! - others = operator-specific

use super::{DecodedIe, IeValue};

pub fn decode_s_nssai(bytes: &[u8]) -> Option<DecodedIe> {
    if bytes.is_empty() {
        return None;
    }
    let raw = super::hex(bytes);
    let sst = bytes[0];
    let sd = match bytes.len() {
        4 | 5 | 8 => Some(((bytes[1] as u32) << 16) | ((bytes[2] as u32) << 8) | (bytes[3] as u32)),
        _ => None,
    };
    Some(DecodedIe {
        iei: None,
        name: "S-NSSAI".into(),
        value: IeValue::SNssai { sst, sd },
        raw_hex: raw,
    })
}

/// Standardised SST → human-readable name. Returns the spec name for
/// SST 1..8, "operator" for everything else.
pub fn sst_name(sst: u8) -> &'static str {
    match sst {
        1 => "eMBB",
        2 => "URLLC",
        3 => "MIoT",
        4 => "V2X",
        5 => "HMTC",
        6 => "HDLLC",
        7 => "MIoT-HC",
        8 => "SNPN",
        _ => "operator-specific",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sst_only() {
        let ie = decode_s_nssai(&[0x01]).unwrap();
        match ie.value {
            IeValue::SNssai { sst: 1, sd: None } => (),
            v => panic!("expected SST=1, got {v:?}"),
        }
    }

    #[test]
    fn sst_plus_sd() {
        let ie = decode_s_nssai(&[0x02, 0xAB, 0xCD, 0xEF]).unwrap();
        match ie.value {
            IeValue::SNssai { sst: 2, sd: Some(0xABCDEF) } => (),
            v => panic!("expected SST=2 SD=0xABCDEF, got {v:?}"),
        }
    }

    #[test]
    fn sst_name_table() {
        assert_eq!(sst_name(1), "eMBB");
        assert_eq!(sst_name(2), "URLLC");
        assert_eq!(sst_name(99), "operator-specific");
    }
}
