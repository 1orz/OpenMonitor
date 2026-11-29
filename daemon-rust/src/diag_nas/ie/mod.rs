//! Per-IE decoders for NAS messages. Takes a raw `Ie { iei, bytes }`
//! produced by the NAS message parser and turns it into a `DecodedIe`
//! tree the UI / IPC can render.
//!
//! The `DecodedIe` / `IeValue` types live at the crate root in
//! `crate::decoded_ie` so `diag_log::record::Decoded` can embed a
//! `Vec<DecodedIe>` without a circular dependency.
//!
//! Coverage is pragmatic — the goal is to make the high-value IEs
//! (cause codes, mobile identities, TAI, APN/DNN, S-NSSAI, PDN address)
//! human-readable. Unknown IEIs become `IeValue::Unknown` so the UI
//! still shows the raw hex.
//!
//! References:
//! - TS 24.301 §9.9 — LTE EMM/ESM IE tables
//! - TS 24.501 §9.11 — 5GMM/5GSM IE tables
//! - TS 24.008 §10.5 — shared GSM/UMTS legacy IEs

pub use crate::decoded_ie::{hex, DecodedIe, IeValue};

pub mod auth;
pub mod bearer;
pub mod capability;
pub mod cause;
pub mod dispatch;
pub mod identity;
pub mod nssai;
pub mod pco;
pub mod plmn;
pub mod qos;
pub mod timer;

/// Which NAS protocol the IE belongs to. Drives the dispatch table when
/// an IEI is reused across protocols with different semantics.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MessageContext {
    LteEmm,
    LteEsm,
    Nr5gmm,
    Nr5gsm,
}
