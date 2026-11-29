//! Full ASN.1 UPER decode of LTE / NR RRC PDUs.
//!
//! Two layers of decoding live here:
//!
//! 1. **Full Hampi decode** (preferred). The build script compiles the
//!    3GPP grammars (`asn1/lte_36331.asn`, `asn1/nr_38331.asn`) into the
//!    `generated_lte` / `generated_nr` submodules. At runtime we call
//!    `MessageType::uper_decode(...)`, then flatten the resulting struct
//!    tree into `Vec<DecodedIe>` via the serde walker in [`ie_tree`].
//!    This is what populates the inner IE tree shown in the UI.
//!
//! 2. **Outer-CHOICE fallback** (legacy). If full decode fails (truncated
//!    fixture / vendor-extension / version mismatch) we still want to give
//!    callers *some* signal, so we run a tiny hand-rolled UPER bit reader
//!    that only extracts the outer DL/UL-DCCH CHOICE selector. This
//!    preserves the Phase 3.2 Stage B contract (handler tests, event
//!    state machine recogniser) which only ever needed the message name.
//!
//! The public API (`lte_dl_dcch_to_ies`, `nr_dl_dcch_to_ies`, plus the new
//! per-channel entries) returns `Vec<DecodedIe>` either way — consumers
//! don't have to care which path produced the IE tree.
//!
//! ## Spec references
//!
//! - 3GPP TS 36.331 — LTE RRC
//! - 3GPP TS 38.331 — NR  RRC
//! - X.691 §22-24    — UPER CHOICE encoding (used by the fallback)

use asn1_codecs::{uper::UperCodec, PerCodecData};

use crate::decoded_ie::{hex, DecodedIe, IeValue};

pub mod generated_lte;
pub mod generated_nr;
mod ie_tree;

pub use ie_tree::message_to_ies;

// ---------------------------------------------------------------------------
// Hampi-backed full-decode entry points
// ---------------------------------------------------------------------------

/// Decode an LTE DL-DCCH-Message PDU and produce the full IE tree.
/// Falls back to outer-CHOICE only on hampi failure.
pub fn lte_dl_dcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::DL_DCCH_Message>(pdu, "LTE DL-DCCH-Message")
        .unwrap_or_else(|| fallback_outer(pdu, LTE_DL_DCCH_C1, 3, "LTE DL-DCCH-Message"))
}

/// Decode an LTE UL-DCCH-Message PDU.
pub fn lte_ul_dcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::UL_DCCH_Message>(pdu, "LTE UL-DCCH-Message")
        .unwrap_or_else(|| hex_only("LTE UL-DCCH-Message", pdu))
}

/// Decode an LTE DL-CCCH-Message PDU.
pub fn lte_dl_ccch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::DL_CCCH_Message>(pdu, "LTE DL-CCCH-Message")
        .unwrap_or_else(|| hex_only("LTE DL-CCCH-Message", pdu))
}

/// Decode an LTE UL-CCCH-Message PDU.
pub fn lte_ul_ccch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::UL_CCCH_Message>(pdu, "LTE UL-CCCH-Message")
        .unwrap_or_else(|| hex_only("LTE UL-CCCH-Message", pdu))
}

/// Decode an LTE BCCH-BCH-Message (MIB) PDU.
pub fn lte_bcch_bch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::BCCH_BCH_Message>(pdu, "LTE BCCH-BCH-Message")
        .unwrap_or_else(|| hex_only("LTE BCCH-BCH-Message", pdu))
}

/// Decode an LTE BCCH-DL-SCH-Message (SIB1, SIB containers) PDU.
pub fn lte_bcch_dl_sch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::BCCH_DL_SCH_Message>(pdu, "LTE BCCH-DL-SCH-Message")
        .unwrap_or_else(|| hex_only("LTE BCCH-DL-SCH-Message", pdu))
}

/// Decode an LTE PCCH-Message (paging) PDU.
pub fn lte_pcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::PCCH_Message>(pdu, "LTE PCCH-Message")
        .unwrap_or_else(|| hex_only("LTE PCCH-Message", pdu))
}

/// Decode an LTE MCCH-Message PDU.
pub fn lte_mcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_lte::MCCH_Message>(pdu, "LTE MCCH-Message")
        .unwrap_or_else(|| hex_only("LTE MCCH-Message", pdu))
}

/// Decode an NR DL-DCCH-Message PDU.
pub fn nr_dl_dcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::DL_DCCH_Message>(pdu, "NR DL-DCCH-Message")
        .unwrap_or_else(|| fallback_outer(pdu, NR_DL_DCCH_C1, 4, "NR DL-DCCH-Message"))
}

/// Decode an NR UL-DCCH-Message PDU.
pub fn nr_ul_dcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::UL_DCCH_Message>(pdu, "NR UL-DCCH-Message")
        .unwrap_or_else(|| hex_only("NR UL-DCCH-Message", pdu))
}

/// Decode an NR DL-CCCH-Message PDU.
pub fn nr_dl_ccch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::DL_CCCH_Message>(pdu, "NR DL-CCCH-Message")
        .unwrap_or_else(|| hex_only("NR DL-CCCH-Message", pdu))
}

/// Decode an NR UL-CCCH-Message PDU.
pub fn nr_ul_ccch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::UL_CCCH_Message>(pdu, "NR UL-CCCH-Message")
        .unwrap_or_else(|| hex_only("NR UL-CCCH-Message", pdu))
}

/// Decode an NR UL-CCCH1-Message PDU (Rel-16 extension).
pub fn nr_ul_ccch1_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::UL_CCCH1_Message>(pdu, "NR UL-CCCH1-Message")
        .unwrap_or_else(|| hex_only("NR UL-CCCH1-Message", pdu))
}

/// Decode an NR BCCH-BCH-Message (MIB) PDU.
pub fn nr_bcch_bch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::BCCH_BCH_Message>(pdu, "NR BCCH-BCH-Message")
        .unwrap_or_else(|| hex_only("NR BCCH-BCH-Message", pdu))
}

/// Decode an NR BCCH-DL-SCH-Message (SIB1, SIB containers) PDU.
pub fn nr_bcch_dl_sch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::BCCH_DL_SCH_Message>(pdu, "NR BCCH-DL-SCH-Message")
        .unwrap_or_else(|| hex_only("NR BCCH-DL-SCH-Message", pdu))
}

/// Decode an NR PCCH-Message (paging) PDU.
pub fn nr_pcch_to_ies(pdu: &[u8]) -> Vec<DecodedIe> {
    decode_full::<generated_nr::PCCH_Message>(pdu, "NR PCCH-Message")
        .unwrap_or_else(|| hex_only("NR PCCH-Message", pdu))
}

/// Run hampi UPER decode + walker. Returns `None` on decode failure so
/// callers can fall back.
fn decode_full<T>(pdu: &[u8], parent: &str) -> Option<Vec<DecodedIe>>
where
    T: UperCodec<Output = T> + serde::Serialize,
{
    if pdu.is_empty() {
        return None;
    }
    let mut data = PerCodecData::from_slice_uper(pdu);
    match T::uper_decode(&mut data) {
        Ok(decoded) => Some(message_to_ies(parent, &decoded, pdu)),
        Err(e) => {
            log::trace!("{parent} uper_decode failed: {e:?} (len={})", pdu.len());
            None
        }
    }
}

/// Whether an NR `CellGroupConfig` (the OCTET STRING carried in
/// RRCReconfiguration's `masterCellGroup` / `secondaryCellGroup`) holds a
/// `spCellConfig.reconfigurationWithSync` — i.e. the reconfiguration is a
/// PCell / PSCell handover. The walker leaves those containers as raw
/// bytes, so this decodes them on demand. False on decode failure.
pub fn nr_cell_group_has_reconfiguration_with_sync(cell_group: &[u8]) -> bool {
    if cell_group.is_empty() {
        return false;
    }
    let mut data = PerCodecData::from_slice_uper(cell_group);
    match generated_nr::CellGroupConfig::uper_decode(&mut data) {
        Ok(cfg) => cfg
            .sp_cell_config
            .as_ref()
            .map_or(false, |sp| sp.reconfiguration_with_sync.is_some()),
        Err(e) => {
            log::trace!("CellGroupConfig uper_decode failed: {e:?} (len={})", cell_group.len());
            false
        }
    }
}

fn hex_only(parent: &str, pdu: &[u8]) -> Vec<DecodedIe> {
    vec![DecodedIe {
        iei: None,
        name: format!("{parent} (undecoded)"),
        value: IeValue::Unknown,
        raw_hex: hex(pdu),
    }]
}

// ---------------------------------------------------------------------------
// Outer-CHOICE fallback (legacy bit reader, used when hampi rejects a PDU).
//
// Kept verbatim from the Phase 3.2 Stage B spike so existing handler tests
// (which feed minimal `[0x40, 0x00, 0x00]` style PDUs that aren't valid full
// UPER but do carry the outer selector) continue to produce a `Named` IE
// with the right c1_index → message name mapping.
// ---------------------------------------------------------------------------

const LTE_DL_DCCH_C1: &[&str] = &[
    "csfbParametersResponseCDMA2000",
    "dlInformationTransfer",
    "handoverFromEUTRAPreparationRequest",
    "mobilityFromEUTRACommand",
    "rrcConnectionReconfiguration",
    "rrcConnectionRelease",
    "securityModeCommand",
    "ueCapabilityEnquiry",
];

const NR_DL_DCCH_C1: &[&str] = &[
    "rrcReconfiguration",
    "rrcResume",
    "rrcRelease",
    "rrcReestablishment",
    "securityModeCommand",
    "dlInformationTransfer",
    "ueCapabilityEnquiry",
    "counterCheck",
    "mobilityFromNRCommand",
    "dlDedicatedMessageSegment-r16",
    "ueInformationRequest-r16",
    "dlInformationTransferMRDC-r16",
    "loggedMeasurementConfiguration-r16",
];

struct BitReader<'a> {
    buf: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, bit_pos: 0 }
    }

    fn read_bits(&mut self, n: usize) -> Option<u32> {
        if self.bit_pos + n > self.buf.len() * 8 {
            return None;
        }
        let mut val: u32 = 0;
        for _ in 0..n {
            let byte = self.buf[self.bit_pos / 8];
            let bit = (byte >> (7 - (self.bit_pos % 8))) & 1;
            val = (val << 1) | u32::from(bit);
            self.bit_pos += 1;
        }
        Some(val)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DlDcchOuter {
    pub is_extension: bool,
    pub c1_index: Option<u8>,
    pub c1_name: String,
}

pub fn decode_lte_dl_dcch_outer(pdu: &[u8]) -> Option<DlDcchOuter> {
    decode_outer(pdu, LTE_DL_DCCH_C1, 3)
}

pub fn decode_nr_dl_dcch_outer(pdu: &[u8]) -> Option<DlDcchOuter> {
    decode_outer(pdu, NR_DL_DCCH_C1, 4)
}

fn decode_outer(pdu: &[u8], table: &[&str], c1_bits: usize) -> Option<DlDcchOuter> {
    if pdu.is_empty() {
        return None;
    }
    let mut r = BitReader::new(pdu);
    let outer = r.read_bits(1)?;
    if outer == 1 {
        return Some(DlDcchOuter {
            is_extension: true,
            c1_index: None,
            c1_name: "messageClassExtension".to_string(),
        });
    }
    let idx = r.read_bits(c1_bits)? as u8;
    let name = table
        .get(idx as usize)
        .map(|s| (*s).to_string())
        .unwrap_or_else(|| format!("<unknown-c1-{idx}>"));
    Some(DlDcchOuter {
        is_extension: false,
        c1_index: Some(idx),
        c1_name: name,
    })
}

fn fallback_outer(pdu: &[u8], table: &[&str], c1_bits: usize, parent: &str) -> Vec<DecodedIe> {
    match decode_outer(pdu, table, c1_bits) {
        Some(outer) => vec![outer_to_ie(&format!("{parent}.message"), outer, pdu)],
        None => hex_only(parent, pdu),
    }
}

fn outer_to_ie(name: &str, outer: DlDcchOuter, pdu: &[u8]) -> DecodedIe {
    let value = if outer.is_extension {
        IeValue::Named { code: u32::MAX, name: outer.c1_name.clone() }
    } else {
        IeValue::Named {
            code: u32::from(outer.c1_index.unwrap_or(0)),
            name: outer.c1_name.clone(),
        }
    };
    DecodedIe { iei: None, name: name.to_string(), value, raw_hex: hex(pdu) }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Hand-crafted minimal LTE DL-DCCH PDU: outer=c1, c1_idx=4
    /// (`rrcConnectionReconfiguration`). 0x40 = `0_100_xxxx`. Full
    /// hampi UPER decode of this short PDU fails — verify the fallback
    /// still surfaces the outer selector name.
    #[test]
    fn lte_outer_fallback_recovers_message_name() {
        let ies = lte_dl_dcch_to_ies(&[0x40, 0x00, 0x00]);
        assert_eq!(ies.len(), 1);
        match &ies[0].value {
            IeValue::Named { code, name } => {
                assert_eq!(*code, 4);
                assert_eq!(name, "rrcConnectionReconfiguration");
            }
            other => panic!("expected Named (fallback), got {other:?}"),
        }
    }

    /// 0x10 = `0_001_0000` → NR c1 idx 2 (rrcRelease). Likewise short, so
    /// hampi fails and fallback surfaces the name.
    #[test]
    fn nr_outer_fallback_recovers_message_name() {
        let ies = nr_dl_dcch_to_ies(&[0x10]);
        assert_eq!(ies.len(), 1);
        match &ies[0].value {
            IeValue::Named { code, name } => {
                assert_eq!(*code, 2);
                assert_eq!(name, "rrcRelease");
            }
            other => panic!("expected Named (fallback), got {other:?}"),
        }
    }

    /// Minimal NR DL-DCCH `[0x00, 0x00]`: outer=c1, idx=0 = rrcReconfiguration.
    /// Even with only 2 bytes hampi can decode the outer envelope + the
    /// empty default-filled inner sequence, so we expect a full tree (not
    /// the fallback Named).
    #[test]
    fn nr_full_hampi_decode_emits_tree_for_minimal_reconfig() {
        let pdu = [0x00u8, 0x00];
        let ies = nr_dl_dcch_to_ies(&pdu);
        assert_eq!(ies.len(), 1);
        match &ies[0].value {
            IeValue::List { entries } => {
                assert!(!entries.is_empty(), "hampi tree should have children");
                // Walk into List → message → C1 → RrcReconfiguration and
                // confirm hampi resolved the variant name (not just the
                // outer-CHOICE selector).
                let s = format!("{ies:?}");
                assert!(
                    s.contains("RrcReconfiguration"),
                    "expected hampi to surface variant name, got: {s}"
                );
            }
            other => panic!("expected List from hampi, got {other:?}"),
        }
    }

    /// Hampi-bundled SIB1 fixture — exercises BCCH-DL-SCH-Message decode.
    #[test]
    fn lte_bcch_dl_sch_sib1_decode() {
        let pdu = hex_to_bytes("68CC42821989C402240F3F6BC2D03EA18C80840C22611D0E098FD080814B62E0");
        let ies = lte_bcch_dl_sch_to_ies(&pdu);
        assert_eq!(ies.len(), 1);
        match &ies[0].value {
            IeValue::List { entries } => {
                assert!(!entries.is_empty(), "SIB1 IE tree must not be empty");
            }
            other => panic!("expected List, got {other:?}"),
        }
    }

    #[test]
    fn empty_pdu_returns_hex_only() {
        let ies = lte_ul_dcch_to_ies(&[]);
        assert_eq!(ies.len(), 1);
        assert!(matches!(ies[0].value, IeValue::Unknown));
    }

    fn hex_to_bytes(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }
}
