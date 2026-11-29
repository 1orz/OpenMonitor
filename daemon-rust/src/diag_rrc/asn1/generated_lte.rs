//! Hampi-generated LTE RRC types (TS 36.331 V16.4.0).
//!
//! Sourced from `daemon-rust/asn1/lte_36331.asn` via `build.rs`. The grammar
//! covers every public message defined in 36.331: BCCH-BCH, BCCH-DL-SCH,
//! DL-DCCH, UL-DCCH, DL-CCCH, UL-CCCH, PCCH, MCCH, SC-MCCH and SBCCH-SL-BCH.
//!
//! 73K LoC of machine-generated Rust — never edit by hand, instead bump the
//! `.asn` grammar and re-run the build.

#![allow(
    dead_code,
    unused_imports,
    unreachable_patterns,
    non_camel_case_types,
    non_snake_case,
    clippy::all,
)]

include!(concat!(env!("OUT_DIR"), "/lte_rrc.rs"));
