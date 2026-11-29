//! Qualcomm DIAG log packet parsing + log_code dispatch.
//!
//! After the DCI USER_SPACE_DATA unwrap + HDLC de-frame (see `diag_dci`
//! and `diag_hdlc`), we have a raw DIAG log packet:
//!
//! ```text
//! offset  size  field
//!   0      1    cmd_code        — 0x10 for LOG_F (the only one we handle in v1)
//!   1      1    pad             — 0x00
//!   2      2    outer_len LE    — length of this entire log packet body
//!   4      2    inner_len LE    — length of the inner payload (typically == outer_len)
//!   6      2    log_code LE     — Qualcomm DIAG log code (e.g. 0xB0C0, 0xB821)
//!   8      8    qclock_ts LE    — 56-bit qclock timestamp in low 56 bits, 8-bit qclock_offset in high
//!  16     ..    payload         — log-code specific binary content (often subpacket-versioned)
//! ```
//!
//! Reference:
//! - SCAT (`fgsect/scat`), QCSuper (`P1sec/QCSuper`), MobileInsight
//!
//! Total fixed header = 16 bytes.

pub mod codes;
pub mod packet;
pub mod record;
pub mod router;

pub use codes::{log_code_name, LogCode};
pub use packet::{LogPacket, ParseError};
pub use record::{hex, Decoded, DiagLogRecord, DiagSource, Direction, Rat};
pub use router::{DefaultHandler, LogHandler, LogRouter, RouterError};
