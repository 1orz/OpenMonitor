//! HDLC framing for Qualcomm DIAG packets.
//!
//! After the DCI USER_SPACE_DATA wrapper (see `diag_dci::wire`),
//! the modem-side DIAG packet is wrapped in an HDLC-like frame:
//!
//! ```text
//! [data bytes] [CRC-16-CCITT (2 LE)] [0x7E flag]
//! ```
//!
//! Within `[data bytes]`, byte stuffing escapes any 0x7E or 0x7D using the
//! standard async-HDLC convention (see ITU-T Q.921 / RFC 1662):
//!
//! - `0x7E` → `0x7D 0x5E`
//! - `0x7D` → `0x7D 0x5D`
//!
//! The CRC is **little-endian, computed BEFORE escaping**, over all
//! pre-escape data bytes. Polynomial: `0x1021` (CRC-CCITT-FALSE init 0xFFFF,
//! refin true, refout true, xorout 0xFFFF — i.e. the variant Qualcomm DIAG
//! uses, matching `_CRC16_X25` in compass).
//!
//! References:
//! - SCAT (`fgsect/scat`), QCSuper (`P1sec/QCSuper`)

pub mod crc16;
pub mod framer;

pub use crc16::crc16_x25;
pub use framer::{deframe, DeframeError};
