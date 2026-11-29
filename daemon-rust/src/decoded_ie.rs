//! Shared types for decoded Information Elements (NAS + RRC).
//!
//! Lives at the crate root (not under `diag_nas` / `diag_log`) so that
//! `diag_log::record::Decoded` can embed a `Vec<DecodedIe>` without
//! creating a circular module dependency with `diag_nas`.
//!
//! The IE decoders themselves (cause tables, mobile-identity decoding,
//! PLMN BCD, S-NSSAI, etc.) live in `diag_nas::ie::*`. The same types
//! will be reused by `diag_rrc` once RRC ASN.1 PDUs get expanded into
//! IE trees in Phase 3.2 Stage B.

use serde::{Deserialize, Serialize};

/// One decoded IE. Always carries the raw bytes hex so the UI can fall
/// back to a hex-dump when the decoder didn't recognise the IE shape.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DecodedIe {
    /// IEI byte for type-3/4/6 IEs (optional, TLV-style). `None` when
    /// the IE was a mandatory fixed-position field with no IEI.
    pub iei: Option<u8>,
    /// Spec name, e.g. "EMM cause" or "5GS mobile identity".
    pub name: String,
    pub value: IeValue,
    /// Raw bytes as space-separated uppercase hex. Always populated.
    pub raw_hex: String,
}

/// Structured value of a decoded IE. Tagged by `kind` so the UI / IPC
/// consumers can pattern-match cleanly.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum IeValue {
    /// No further decode — caller renders `raw_hex`.
    Unknown,
    U8 { value: u8 },
    U16 { value: u16 },
    U32 { value: u32 },
    Text { value: String },
    /// Enumerated cause / type with numeric code + human-readable name.
    Named { code: u32, name: String },
    /// PLMN identifier (MCC + MNC, decoded from 3 BCD bytes).
    Plmn { mcc: String, mnc: String },
    /// Tracking Area Identity = PLMN + TAC (LTE 16-bit, NR 24-bit).
    Tai { mcc: String, mnc: String, tac: u32 },
    /// Mobile identity (IMSI / IMEI / IMEISV / TMSI / GUTI / 5G-GUTI / SUCI).
    /// `redacted` keeps the MCC/MNC prefix + last 2 digits visible; the
    /// middle MSIN / IMEI body is replaced with `*` characters for
    /// privacy. Raw bytes are still in `raw_hex` if a power-user mode
    /// later wants to expose them.
    MobileIdentity {
        identity_kind: String,
        redacted: String,
    },
    /// Slice-specific S-NSSAI: 1-byte SST plus optional 24-bit SD.
    SNssai { sst: u8, sd: Option<u32> },
    /// Tree of nested IEs (e.g. TAI list, allowed NSSAI).
    List { entries: Vec<DecodedIe> },
}

impl DecodedIe {
    /// Construct a placeholder for an unrecognised IE — keeps the IEI +
    /// raw bytes so the UI still shows something useful.
    pub fn unknown(iei: u8, bytes: &[u8], name: impl Into<String>) -> Self {
        Self {
            iei: Some(iei),
            name: name.into(),
            value: IeValue::Unknown,
            raw_hex: hex(bytes),
        }
    }
}

/// Format bytes as space-separated uppercase hex (`"AA BB CC"`).
pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02X}")).collect::<Vec<_>>().join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_tag_kind() {
        let v = IeValue::Named { code: 15, name: "No suitable cells".into() };
        let j = serde_json::to_string(&v).unwrap();
        assert!(j.contains(r#""kind":"named""#), "got {j}");
    }

    #[test]
    fn decoded_ie_round_trip() {
        let ie = DecodedIe {
            iei: Some(0x57),
            name: "EMM cause".into(),
            value: IeValue::Named { code: 11, name: "PLMN not allowed".into() },
            raw_hex: "0B".into(),
        };
        let j = serde_json::to_string(&ie).unwrap();
        let back: DecodedIe = serde_json::from_str(&j).unwrap();
        assert_eq!(back, ie);
    }
}
