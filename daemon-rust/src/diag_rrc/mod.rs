//! RRC OTA log packet metadata extraction.
//!
//! Phase 3.2 staged delivery:
//!   - Stage A (this file): parse the **subpacket header** of RRC OTA log
//!     packets (channel type / PCI / EARFCN-NR ARFCN / SFN / direction /
//!     raw PDU bytes). No ASN.1 expansion — we hand the PDU off to a
//!     downstream decoder.
//!   - Stage B (later): ASN.1 PER decode of the PDU into an IE tree
//!     (vlm/asn1c FFI for LTE TS 36.331, hampi-rs for NR TS 38.331).
//!
//! Log codes handled here:
//!   - 0xB0C0  LTE RRC OTA           (TS 36.331)
//!   - 0xB821  NR5G RRC OTA          (TS 38.331)
//!
//! Subpacket header layouts are **versioned per Qualcomm chipset generation**
//! (the `rrc_rel_maj` / `rrc_rel_min` fields gate the rest of the struct).
//! We support a handful of common versions to start; unknown versions
//! return `Err(ParseError::UnknownVersion)`.
//!
//! Reference parsers (cross-checked):
//!   - SCAT  `scat/parsers/qualcomm/diaglterrcotaevent.py`
//!   - QCSuper `qcsuper/sources/qualcomm_diag_parser.py`

pub mod asn1;
pub mod handlers;
pub mod lte;
pub mod nr;
pub mod reassembly;

pub use handlers::{LteRrcOtaHandler, Nr5gRrcOtaHandler};
pub use lte::{
    parse_lte_rrc_ota, LtePduChannel, LteRrcOta, ParseError as LteParseError,
};
pub use nr::{
    parse_nr5g_rrc_ota, Nr5gPduChannel, Nr5gRrcOta, ParseError as Nr5gParseError,
};
