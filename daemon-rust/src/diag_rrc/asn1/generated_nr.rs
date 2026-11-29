//! Hampi-generated NR RRC types (TS 38.331 Rel-16 g50).
//!
//! Sourced from `daemon-rust/asn1/nr_38331.asn` via `build.rs`. Mirrors the
//! LTE counterpart at `generated_lte.rs`; both modules expose top-level
//! `*_Message` types with the same channel names but distinct contents.
//!
//! 52K LoC of machine-generated Rust — never edit by hand.

#![allow(
    dead_code,
    unused_imports,
    unreachable_patterns,
    non_camel_case_types,
    non_snake_case,
    clippy::all,
)]

include!(concat!(env!("OUT_DIR"), "/nr_rrc.rs"));
