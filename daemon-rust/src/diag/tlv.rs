//! Type-Length-Value (TLV) stream codec for QMI service messages.
//!
//! Every QMI request / response / indication body is a sequence of TLVs:
//!
//! ```text
//!   +----+----------+--------------------+
//!   | id |   len    |       value        |
//!   | u8 |  u16 LE  |     len bytes      |
//!   +----+----------+--------------------+
//! ```
//!
//! IDs in `0x01..=0x0F` are mandatory request/response slots (e.g. id
//! `0x02` is the conventional `RESULT_TLV` carrying `(result_code,
//! error_code)`). IDs `0x10` and up are optional output slots whose
//! presence depends on the modem firmware version and current state.
//!
//! This module is host-portable: pure parsing, no I/O. Tests live at the
//! bottom and run on `cargo test --lib` on macOS / Linux.

use std::error::Error;
use std::fmt;

/// QMI standard `RESULT_TLV` id.
pub const TLV_RESULT: u8 = 0x02;

/// Parsed view of a single TLV.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Tlv<'a> {
    pub id: u8,
    pub value: &'a [u8],
}

/// Streaming iterator over a TLV body. Stops on the first parse error
/// (truncated len/value); callers can interrogate `done()` to tell apart
/// "natural end of buffer" from "malformed input".
pub struct TlvIter<'a> {
    buf: &'a [u8],
    pos: usize,
    error: Option<TlvError>,
}

impl<'a> TlvIter<'a> {
    pub fn new(buf: &'a [u8]) -> Self {
        Self {
            buf,
            pos: 0,
            error: None,
        }
    }

    /// Was the stream consumed without errors? `true` after the iterator
    /// has yielded `None` and no malformed TLV was encountered.
    pub fn done(&self) -> bool {
        self.error.is_none() && self.pos == self.buf.len()
    }

    /// The error that stopped iteration, if any.
    pub fn error(&self) -> Option<&TlvError> {
        self.error.as_ref()
    }
}

impl<'a> Iterator for TlvIter<'a> {
    type Item = Tlv<'a>;

    fn next(&mut self) -> Option<Self::Item> {
        if self.error.is_some() {
            return None;
        }
        if self.pos >= self.buf.len() {
            return None;
        }
        if self.pos + 3 > self.buf.len() {
            self.error = Some(TlvError::Truncated);
            return None;
        }
        let id = self.buf[self.pos];
        let len =
            u16::from_le_bytes([self.buf[self.pos + 1], self.buf[self.pos + 2]]) as usize;
        let val_start = self.pos + 3;
        let val_end = val_start + len;
        if val_end > self.buf.len() {
            self.error = Some(TlvError::Truncated);
            return None;
        }
        self.pos = val_end;
        Some(Tlv {
            id,
            value: &self.buf[val_start..val_end],
        })
    }
}

/// Find the value of a TLV by id, or `None` if absent / malformed.
pub fn find<'a>(body: &'a [u8], id: u8) -> Option<&'a [u8]> {
    TlvIter::new(body).find(|t| t.id == id).map(|t| t.value)
}

/// QMI standard `RESULT_TLV` decoded form.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QmiResult {
    /// `0` on success, `1` on failure (then check `error_code`).
    pub result_code: u16,
    /// Vendor-defined; only meaningful when `result_code == 1`.
    pub error_code: u16,
}

impl QmiResult {
    /// Did the modem accept the request?
    pub fn is_ok(self) -> bool {
        self.result_code == 0
    }
}

/// Look up the standard `RESULT_TLV` (id=0x02) in a response body.
pub fn read_result(body: &[u8]) -> Option<QmiResult> {
    let v = find(body, TLV_RESULT)?;
    if v.len() < 4 {
        return None;
    }
    Some(QmiResult {
        result_code: u16::from_le_bytes([v[0], v[1]]),
        error_code: u16::from_le_bytes([v[2], v[3]]),
    })
}

// ── Field accessors over a `&[u8]` slice ───────────────────────────────

/// Byte-by-byte cursor for parsing fixed-layout TLV values.
pub struct ValueReader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> ValueReader<'a> {
    pub fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    pub fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    pub fn u8(&mut self) -> Result<u8, TlvError> {
        if self.pos >= self.buf.len() {
            return Err(TlvError::Truncated);
        }
        let v = self.buf[self.pos];
        self.pos += 1;
        Ok(v)
    }

    pub fn i8(&mut self) -> Result<i8, TlvError> {
        Ok(self.u8()? as i8)
    }

    pub fn u16_le(&mut self) -> Result<u16, TlvError> {
        if self.pos + 2 > self.buf.len() {
            return Err(TlvError::Truncated);
        }
        let v = u16::from_le_bytes([self.buf[self.pos], self.buf[self.pos + 1]]);
        self.pos += 2;
        Ok(v)
    }

    pub fn i16_le(&mut self) -> Result<i16, TlvError> {
        Ok(self.u16_le()? as i16)
    }

    pub fn u32_le(&mut self) -> Result<u32, TlvError> {
        if self.pos + 4 > self.buf.len() {
            return Err(TlvError::Truncated);
        }
        let v = u32::from_le_bytes([
            self.buf[self.pos],
            self.buf[self.pos + 1],
            self.buf[self.pos + 2],
            self.buf[self.pos + 3],
        ]);
        self.pos += 4;
        Ok(v)
    }

    pub fn i32_le(&mut self) -> Result<i32, TlvError> {
        Ok(self.u32_le()? as i32)
    }

    pub fn u64_le(&mut self) -> Result<u64, TlvError> {
        if self.pos + 8 > self.buf.len() {
            return Err(TlvError::Truncated);
        }
        let mut bytes = [0u8; 8];
        bytes.copy_from_slice(&self.buf[self.pos..self.pos + 8]);
        self.pos += 8;
        Ok(u64::from_le_bytes(bytes))
    }

    pub fn bytes(&mut self, n: usize) -> Result<&'a [u8], TlvError> {
        if self.pos + n > self.buf.len() {
            return Err(TlvError::Truncated);
        }
        let s = &self.buf[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }

    /// QMI strings are typically `len(u8) + len bytes` (ASCII, *not*
    /// NUL-terminated). DMS uses this for `imei`, `model`, etc.
    pub fn pascal_str_u8(&mut self) -> Result<&'a [u8], TlvError> {
        let len = self.u8()? as usize;
        self.bytes(len)
    }

    /// Variant with u16 length prefix (some QMI fields use this, e.g.
    /// LTE neighbor cell list count).
    pub fn pascal_str_u16(&mut self) -> Result<&'a [u8], TlvError> {
        let len = self.u16_le()? as usize;
        self.bytes(len)
    }
}

// ── Build helpers ──────────────────────────────────────────────────────

/// Append a TLV `(id, value)` pair to `out`, returning the new buffer.
/// Caller is responsible for not exceeding `u16::MAX` value bytes.
pub fn append(out: &mut Vec<u8>, id: u8, value: &[u8]) {
    debug_assert!(value.len() <= u16::MAX as usize);
    out.push(id);
    out.extend_from_slice(&(value.len() as u16).to_le_bytes());
    out.extend_from_slice(value);
}

// ── Errors ──────────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TlvError {
    Truncated,
}

impl fmt::Display for TlvError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Truncated => f.write_str("tlv truncated"),
        }
    }
}

impl Error for TlvError {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn iter_yields_each_tlv_in_order() {
        // Two TLVs: 0x02 (result, len=4, success) and 0x10 (signal, len=2).
        let body = [
            0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x10, 0x02, 0x00, 0xAA, 0xBB,
        ];
        let v: Vec<_> = TlvIter::new(&body).collect();
        assert_eq!(v.len(), 2);
        assert_eq!(v[0].id, 0x02);
        assert_eq!(v[0].value, [0, 0, 0, 0]);
        assert_eq!(v[1].id, 0x10);
        assert_eq!(v[1].value, [0xAA, 0xBB]);
    }

    #[test]
    fn iter_marks_done_on_clean_finish() {
        let body = [0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        let mut it = TlvIter::new(&body);
        let _ = it.next();
        assert!(it.next().is_none());
        assert!(it.done());
        assert!(it.error().is_none());
    }

    #[test]
    fn iter_flags_truncated_value() {
        // declared length 8 but only 4 bytes available
        let body = [0x10, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00];
        let mut it = TlvIter::new(&body);
        assert!(it.next().is_none());
        assert!(!it.done());
        assert_eq!(it.error(), Some(&TlvError::Truncated));
    }

    #[test]
    fn find_returns_value_or_none() {
        let body = [
            0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x10, 0x02, 0x00, 0xAA, 0xBB,
        ];
        assert_eq!(find(&body, 0x02), Some(&[0, 0, 0, 0][..]));
        assert_eq!(find(&body, 0x10), Some(&[0xAA, 0xBB][..]));
        assert_eq!(find(&body, 0x99), None);
    }

    #[test]
    fn read_result_decodes_success() {
        // From the on-device 8 Elite probe: result_code=0, error_code=0.
        let body = [0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        let r = read_result(&body).unwrap();
        assert!(r.is_ok());
        assert_eq!(r.result_code, 0);
        assert_eq!(r.error_code, 0);
    }

    #[test]
    fn read_result_decodes_error() {
        // result_code=1, error_code=0x33 (QMI_ERR_INVALID_CLIENT_ID e.g.)
        let body = [0x02, 0x04, 0x00, 0x01, 0x00, 0x33, 0x00];
        let r = read_result(&body).unwrap();
        assert!(!r.is_ok());
        assert_eq!(r.error_code, 0x33);
    }

    #[test]
    fn value_reader_walks_mixed_widths() {
        let buf = [0x12u8, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xDE];
        let mut r = ValueReader::new(&buf);
        assert_eq!(r.u8().unwrap(), 0x12);
        assert_eq!(r.u16_le().unwrap(), 0x5634);
        assert_eq!(r.i16_le().unwrap(), 0x9A78u16 as i16);
        assert_eq!(r.bytes(2).unwrap(), [0xBC, 0xDE]);
        assert_eq!(r.remaining(), 0);
    }

    #[test]
    fn append_round_trips() {
        let mut buf = Vec::new();
        append(&mut buf, 0x10, &[0xAA, 0xBB]);
        append(&mut buf, 0x11, &[]);
        let collected: Vec<_> = TlvIter::new(&buf).collect();
        assert_eq!(collected.len(), 2);
        assert_eq!(collected[0].id, 0x10);
        assert_eq!(collected[0].value, [0xAA, 0xBB]);
        assert_eq!(collected[1].id, 0x11);
        assert_eq!(collected[1].value.len(), 0);
    }
}
