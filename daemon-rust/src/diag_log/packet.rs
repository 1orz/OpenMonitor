//! Raw DIAG log packet header parser.

/// Errors parsing a log packet header.
#[derive(Debug, PartialEq, Eq)]
pub enum ParseError {
    /// Less than 16 bytes — header truncated.
    TooShort(usize),
    /// `cmd_code` != 0x10 (LOG_F). We don't currently handle other DIAG
    /// command families (DIAG_LOG_CONFIG_F, DIAG_EVENT_REPORT_F, etc.) at
    /// this layer — caller should route those upstream.
    NotLogF(u8),
}

/// Parsed DIAG log packet — header + payload borrow.
#[derive(Debug)]
pub struct LogPacket<'a> {
    pub cmd_code: u8,
    pub outer_len: u16,
    pub inner_len: u16,
    pub log_code: u16,
    /// 64-bit field at offset 8. The low 56 bits are the qclock count
    /// (~52.4 µs ticks since modem boot) and the top 8 bits are an offset
    /// reserved for sub-microsecond fractional time. Most callers just
    /// want the raw value — interpret further if needed.
    pub qclock_raw: u64,
    /// Payload after the 16-byte header, bounded by the declared log item
    /// length (`inner_len` counts the 12-byte log header + payload). Any
    /// trailing bytes in `buf` (padding, a batched next packet) are
    /// excluded. Sliced from `buf`.
    pub payload: &'a [u8],
}

impl<'a> LogPacket<'a> {
    pub const HEADER_LEN: usize = 16;

    /// Parse the 16-byte DIAG log packet header. `buf` is the data section
    /// returned by `diag_hdlc::deframe` (so without CRC or HDLC flag).
    pub fn parse(buf: &'a [u8]) -> Result<Self, ParseError> {
        if buf.len() < Self::HEADER_LEN {
            return Err(ParseError::TooShort(buf.len()));
        }
        let cmd_code = buf[0];
        if cmd_code != 0x10 {
            return Err(ParseError::NotLogF(cmd_code));
        }
        // buf[1] is pad — ignored
        let outer_len = u16::from_le_bytes([buf[2], buf[3]]);
        let inner_len = u16::from_le_bytes([buf[4], buf[5]]);
        let log_code = u16::from_le_bytes([buf[6], buf[7]]);
        let qclock_raw = u64::from_le_bytes(buf[8..16].try_into().unwrap());
        // 4-byte cmd/pad/outer_len prefix + log item (`inner_len` bytes).
        // Clamped: a short buffer keeps what it has, a bogus tiny length
        // yields an empty payload rather than a panic.
        let end = (4 + inner_len as usize).clamp(Self::HEADER_LEN, buf.len());
        Ok(LogPacket {
            cmd_code,
            outer_len,
            inner_len,
            log_code,
            qclock_raw,
            payload: &buf[Self::HEADER_LEN..end],
        })
    }

    /// Bytes this packet occupies in the source buffer (header + payload)
    /// — the offset of the next packet when several are batched together.
    pub fn wire_len(&self) -> usize {
        Self::HEADER_LEN + self.payload.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_worked_example() {
        // LTE_PUCCH_TX_REPORT frame captured on device.
        // After HDLC de-frame:
        //   10 00 24 00 24 00 c9 b8
        //   52 ab 20 3f 61 61 10 01
        //   00 00 02 00 36 ad 7c ca 00 00 00 fc 0c 00 fe 04 10 00 fe 04 10 00
        let buf: &[u8] = &[
            0x10, 0x00, 0x24, 0x00, 0x24, 0x00, 0xc9, 0xb8, 0x52, 0xab, 0x20, 0x3f, 0x61, 0x61,
            0x10, 0x01, 0x00, 0x00, 0x02, 0x00, 0x36, 0xad, 0x7c, 0xca, 0x00, 0x00, 0x00, 0xfc,
            0x0c, 0x00, 0xfe, 0x04, 0x10, 0x00, 0xfe, 0x04, 0x10, 0x00,
        ];
        let pkt = LogPacket::parse(buf).expect("parse");
        assert_eq!(pkt.cmd_code, 0x10);
        assert_eq!(pkt.outer_len, 0x24);
        assert_eq!(pkt.inner_len, 0x24);
        assert_eq!(pkt.log_code, 0xB8C9); // LTE_PUCCH_TX_REPORT
        assert_eq!(pkt.qclock_raw, 0x01106161_3f20ab52);
        assert_eq!(pkt.payload.len(), buf.len() - 16);
    }

    #[test]
    fn payload_bounded_by_declared_length() {
        // inner_len = 12 + 2 payload bytes; 3 trailing bytes must be cut.
        let mut buf = vec![0x10, 0x00, 0x0E, 0x00, 0x0E, 0x00, 0xC0, 0xB0];
        buf.extend_from_slice(&[0u8; 8]);
        buf.extend_from_slice(&[0xAA, 0xBB, 0xDE, 0xAD, 0x00]);
        let pkt = LogPacket::parse(&buf).expect("parse");
        assert_eq!(pkt.payload, &[0xAA, 0xBB]);
        assert_eq!(pkt.wire_len(), 18);
    }

    #[test]
    fn too_short() {
        let buf = [0x10u8, 0x00, 0x05];
        match LogPacket::parse(&buf) {
            Err(ParseError::TooShort(3)) => (),
            other => panic!("expected TooShort(3), got {other:?}"),
        }
    }

    #[test]
    fn rejects_non_log_f() {
        let mut buf = [0u8; 16];
        buf[0] = 0x73; // LOG_CONFIG_F (subscribe)
        match LogPacket::parse(&buf) {
            Err(ParseError::NotLogF(0x73)) => (),
            other => panic!("expected NotLogF(0x73), got {other:?}"),
        }
    }
}
