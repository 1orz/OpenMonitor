//! NAS (Non-Access Stratum) decoder.
//!
//! NAS is NOT ASN.1 — it's a TLV / IEI-based binary encoding defined in:
//! - 3GPP TS 24.007 (general protocol framework)
//! - 3GPP TS 24.301 (LTE EMM/ESM)
//! - 3GPP TS 24.501 (5G 5GMM/5GSM)
//!
//! All NAS messages share a common header:
//!
//! ```text
//! LTE EMM:
//!   1 byte: security_header_type (high nibble) | protocol_discriminator (low nibble = 7 for EMM, 2 for ESM)
//!   1 byte: msg_type
//!   ...IEs (mandatory + optional)
//!
//! 5G NAS:
//!   1 byte: extended_protocol_discriminator (0x7E for 5GMM, 0x2E for 5GSM)
//!   1 byte: security_header_type
//!   1 byte: msg_type
//!   ...IEs
//! ```
//!
//! Security-protected NAS messages have a longer header (MAC + sequence
//! number). We only decode the inner plain-text NAS — the diag log codes
//! `*_PLAIN_OTA_*` (0xB0EC/B0ED for LTE EMM, 0xB97F/B980 for 5GMM) hand
//! us the cleartext.

pub mod common;
pub mod handlers;
pub mod ie;
pub mod lte_emm;
pub mod lte_esm;
pub mod nr_5gmm;
pub mod nr_5gsm;

pub use common::{ProtocolDiscriminator, ParseError, IeError, Ie};
pub use handlers::{
    LteNasEmmPlainHandler, LteNasEsmPlainHandler, Nr5gmmPlainHandler, Nr5gsmPlainHandler,
};
pub use ie::{DecodedIe, IeValue, MessageContext};
pub use lte_emm::{parse_lte_emm, LteEmmMessage, EmmMsgType};
pub use lte_esm::{parse_lte_esm, LteEsmMessage, EsmMsgType};
pub use nr_5gmm::{parse_5gmm, Nr5gmmMessage, Nr5gmmMsgType};
pub use nr_5gsm::{parse_5gsm, Nr5gsmMessage, Nr5gsmMsgType};
