//! GPRS-timer-style IEs used across 3GPP NAS:
//! - T3346 / T3402 / T3412 (LTE EMM)         TS 24.301 §9.9.3.16/16A/16B
//! - T3324 / T3447 (5GMM)                    TS 24.501 §9.11.2.4 / 9.11.2.5
//!
//! Two encodings:
//!   1-byte:   1 unit per byte. High 3 bits = unit, low 5 = value.
//!             units: 0=2s, 1=1min, 2=decihour (6 min), 7=deactivated.
//!   3-byte:   GPRS timer 3 with second-level granularity (rarely seen
//!             in NAS).
//!
//! We model the timer as `Named { code = raw_byte, name = "X seconds" }`
//! so the UI displays both the encoded byte and the resolved duration.

use super::{hex, DecodedIe, IeValue};

/// Decode a single-byte GPRS timer value into a human-readable duration.
pub fn decode_gprs_timer(byte: u8) -> String {
    let unit = (byte >> 5) & 0x07;
    let value = (byte & 0x1F) as u32;
    match unit {
        0 => format!("{} s", value * 2),
        1 => format!("{value} min"),
        2 => format!("{} min", value * 6),
        3 => format!("{} s", value), // GPRS timer 3 uses different table, but for T3412 ext = sec
        4 => format!("{} hours", value),
        5 => format!("{} hours", value * 10),
        6 => format!("{} hours", value * 320),
        7 => "deactivated".into(),
        _ => format!("raw 0x{byte:02X}"),
    }
}

/// Single-octet GPRS timer IE. The dispatcher passes the IE bytes; the
/// first byte is the timer value.
pub fn decode_timer_ie(bytes: &[u8], name: &str) -> Option<DecodedIe> {
    let b = *bytes.first()?;
    let text = decode_gprs_timer(b);
    Some(DecodedIe {
        iei: None,
        name: name.to_string(),
        value: IeValue::Named { code: b as u32, name: text },
        raw_hex: hex(bytes),
    })
}

/// 3-octet GPRS timer (GPRS timer 3): byte 0 = length=1, byte 1 = timer
/// value with the 3-bit unit encoding. NAS uses it for "extended" T3412.
pub fn decode_timer3_ie(bytes: &[u8], name: &str) -> Option<DecodedIe> {
    // Format: TLV — length byte then 1-byte value.
    let raw = hex(bytes);
    let b = match bytes.len() {
        1 => bytes[0],
        2 => bytes[1],
        _ => return None,
    };
    let text = decode_gprs_timer(b);
    Some(DecodedIe {
        iei: None,
        name: name.to_string(),
        value: IeValue::Named { code: b as u32, name: text },
        raw_hex: raw,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gprs_timer_seconds() {
        // unit=0, value=15 -> 30s
        assert_eq!(decode_gprs_timer(0x0F), "30 s");
    }

    #[test]
    fn gprs_timer_minutes() {
        // unit=1, value=10 -> 10 min
        assert_eq!(decode_gprs_timer(0x2A), "10 min");
    }

    #[test]
    fn gprs_timer_decihour() {
        // unit=2, value=2 -> 12 min
        assert_eq!(decode_gprs_timer(0x42), "12 min");
    }

    #[test]
    fn gprs_timer_deactivated() {
        // unit=7
        assert_eq!(decode_gprs_timer(0xE0), "deactivated");
    }

    #[test]
    fn timer_ie_named_includes_raw_code() {
        let ie = decode_timer_ie(&[0x0F], "T3412").unwrap();
        match &ie.value {
            IeValue::Named { code: 0x0F, name } => assert!(name.contains("30")),
            v => panic!("expected Named, got {v:?}"),
        }
    }
}
