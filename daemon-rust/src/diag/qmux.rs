//! QMUX wire format used by Qualcomm `/dev/socket/qmux_radio/ril_ipc`.
//!
//! Each QMI service message is wrapped in a 6-byte QMUX header followed by a
//! per-service SDU header. The SDU header is 6 bytes for the control service
//! (`QMI_CTL`) — which uses a 1-byte transaction id — and 7 bytes for every
//! other service (2-byte transaction id). After the SDU header come zero or
//! more TLVs whose total length is named in the SDU's trailing `tlv_length`
//! field.
//!
//! Layout (little-endian for all multi-byte integers):
//!
//! ```text
//!   +--------+--------+--------+--------+--------+--------+
//!   | 0x01   |    length (u16) | flag   | svc    | clid   |   QMUX (6 B)
//!   +--------+--------+--------+--------+--------+--------+
//!   | type   |  txn (1 or 2 B) |  msg_id (u16)   | tlv_len (u16) |   SDU
//!   +--------+--------+--------+-----------------+----------------+
//!   | TLV bytes (tlv_len)                                          |
//!   +--------------------------------------------------------------+
//! ```
//!
//! `length` is the byte count of everything following the leading `if_type`
//! marker — that is, `length = total_bytes - 1`. It includes the `length`
//! field itself, the QMUX body, the SDU header (with trailing `tlv_len`),
//! and all TLVs.
//!
//! Reference: libqmi-glib `qmi-message.c` — only the wire layout is modelled
//! here; libqmi's GPL-licensed code is not vendored.
//!
//! # Where this fits in v3
//!
//! On the AF_QIPCRTR path the kernel handles framing and the vendor
//! fallback delegates it entirely to
//! `libqmi_client_qmux.so`, which means runtime DIAG won't touch this codec.
//! It exists for two narrower reasons:
//!
//! 1. Snapshot tests / fuzz harnesses against a recorded QMUX stream (e.g.
//!    a `.qmdl` capture) without dragging the vendor library in.
//! 2. A future fallback path on devices where the vendor lib is missing or
//!    its symbols disagree, where we'd connect the AF_UNIX socket
//!    ourselves and reimplement the framing.

use std::error::Error;
use std::fmt;

/// Marker byte that prefixes every QMUX frame.
pub const IF_TYPE_QMUX: u8 = 0x01;

/// QMI service identifiers. Only the subset relevant to v3 cellular
/// monitoring is enumerated; vendors define many more (location, sensor,
/// etc.) that are out of scope here.
pub mod service {
    pub const CTL: u8 = 0x00;
    pub const WDS: u8 = 0x01;
    pub const DMS: u8 = 0x02;
    pub const NAS: u8 = 0x03;
    pub const WMS: u8 = 0x04;
    pub const VOICE: u8 = 0x09;
    pub const LOC: u8 = 0x10;
    pub const IMS: u8 = 0x11;
}

/// Direction bit in the QMUX `ctrl_flag` byte.
pub mod ctrl_flag {
    /// Frame originated on the client (App / our daemon).
    pub const FROM_CLIENT: u8 = 0x00;
    /// Frame originated on the modem (response / indication).
    pub const FROM_SERVICE: u8 = 0x80;
}

/// SDU `type` byte values. The same numerical encoding is used by both CTL
/// and non-CTL services.
pub mod sdu_type {
    pub const REQUEST: u8 = 0x00;
    pub const RESPONSE: u8 = 0x02;
    pub const INDICATION: u8 = 0x04;
}

/// QMUX-level fields shared by CTL and non-CTL frames.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QmuxHeader {
    pub ctrl_flag: u8,
    pub service: u8,
    pub client_id: u8,
}

/// Service Data Unit header for `QMI_CTL` (1-byte transaction id).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CtlSdu {
    pub sdu_type: u8,
    pub transaction_id: u8,
    pub message_id: u16,
}

/// Service Data Unit header for any non-CTL service (2-byte transaction id).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SvcSdu {
    pub sdu_type: u8,
    pub transaction_id: u16,
    pub message_id: u16,
}

/// One of the two SDU shapes; chosen by the QMUX `service` byte.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Sdu {
    Ctl(CtlSdu),
    Service(SvcSdu),
}

impl Sdu {
    /// Encoded length in bytes of the SDU header, **including** the trailing
    /// `tlv_length` field.
    fn header_len(self) -> usize {
        match self {
            // type(1) + txn(1) + msg_id(2) + tlv_len(2) = 6
            Sdu::Ctl(_) => 6,
            // type(1) + txn(2) + msg_id(2) + tlv_len(2) = 7
            Sdu::Service(_) => 7,
        }
    }
}

/// A complete QMUX frame ready to write to the socket.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QmiMessage {
    pub qmux: QmuxHeader,
    pub sdu: Sdu,
    pub tlvs: Vec<u8>,
}

impl QmiMessage {
    /// Encode the message to its on-the-wire byte sequence.
    pub fn encode(&self) -> Vec<u8> {
        let sdu_hlen = self.sdu.header_len();
        // Total bytes: if_type(1) + length(2) + qmux body(3) + sdu(hlen) + tlvs.
        let total = 1 + 2 + 3 + sdu_hlen + self.tlvs.len();
        // `length` excludes the if_type marker.
        let length_field = (total - 1) as u16;

        let mut out = Vec::with_capacity(total);
        out.push(IF_TYPE_QMUX);
        out.extend_from_slice(&length_field.to_le_bytes());
        out.push(self.qmux.ctrl_flag);
        out.push(self.qmux.service);
        out.push(self.qmux.client_id);

        match self.sdu {
            Sdu::Ctl(s) => {
                out.push(s.sdu_type);
                out.push(s.transaction_id);
                out.extend_from_slice(&s.message_id.to_le_bytes());
            }
            Sdu::Service(s) => {
                out.push(s.sdu_type);
                out.extend_from_slice(&s.transaction_id.to_le_bytes());
                out.extend_from_slice(&s.message_id.to_le_bytes());
            }
        }
        out.extend_from_slice(&(self.tlvs.len() as u16).to_le_bytes());
        out.extend_from_slice(&self.tlvs);
        out
    }

    /// Decode one frame from the start of `buf`. On success returns the
    /// parsed message and the number of bytes consumed; the caller is
    /// expected to advance its read cursor by that amount.
    pub fn decode(buf: &[u8]) -> Result<(Self, usize), DecodeError> {
        let mut r = Reader::new(buf);

        let if_type = r.read_u8()?;
        if if_type != IF_TYPE_QMUX {
            return Err(DecodeError::BadIfType(if_type));
        }
        // `length` is "total bytes minus the if_type marker", which means it
        // counts itself (the 2-byte length field) along with the QMUX body,
        // SDU, and TLVs. So the body span we measure against `length`
        // starts here — *before* reading the length field.
        let body_start = r.pos;
        let length = r.read_u16_le()?;

        let ctrl_flag = r.read_u8()?;
        let svc = r.read_u8()?;
        let client_id = r.read_u8()?;
        let sdu_type = r.read_u8()?;

        let sdu = if svc == service::CTL {
            let txn = r.read_u8()?;
            let msg_id = r.read_u16_le()?;
            Sdu::Ctl(CtlSdu {
                sdu_type,
                transaction_id: txn,
                message_id: msg_id,
            })
        } else {
            let txn = r.read_u16_le()?;
            let msg_id = r.read_u16_le()?;
            Sdu::Service(SvcSdu {
                sdu_type,
                transaction_id: txn,
                message_id: msg_id,
            })
        };

        let tlv_len = r.read_u16_le()? as usize;
        let tlvs = r.read_bytes(tlv_len)?.to_vec();

        let actual_body = r.pos - body_start;
        if actual_body != length as usize {
            return Err(DecodeError::LengthMismatch {
                declared: length,
                actual: actual_body,
            });
        }

        Ok((
            Self {
                qmux: QmuxHeader {
                    ctrl_flag,
                    service: svc,
                    client_id,
                },
                sdu,
                tlvs,
            },
            r.pos,
        ))
    }
}

/// Error variants produced by [`QmiMessage::decode`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DecodeError {
    /// Buffer ended before all declared bytes could be read.
    Truncated,
    /// First byte was not the QMUX `if_type` marker (`0x01`).
    BadIfType(u8),
    /// Declared QMUX length did not match the body actually consumed.
    LengthMismatch { declared: u16, actual: usize },
}

impl fmt::Display for DecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Truncated => f.write_str("qmux frame truncated"),
            Self::BadIfType(b) => write!(f, "qmux: expected if_type 0x01, got 0x{b:02x}"),
            Self::LengthMismatch { declared, actual } => write!(
                f,
                "qmux length mismatch: declared {declared} but consumed {actual}"
            ),
        }
    }
}

impl Error for DecodeError {}

struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    fn read_u8(&mut self) -> Result<u8, DecodeError> {
        if self.pos >= self.buf.len() {
            return Err(DecodeError::Truncated);
        }
        let v = self.buf[self.pos];
        self.pos += 1;
        Ok(v)
    }

    fn read_u16_le(&mut self) -> Result<u16, DecodeError> {
        if self.pos + 2 > self.buf.len() {
            return Err(DecodeError::Truncated);
        }
        let v = u16::from_le_bytes([self.buf[self.pos], self.buf[self.pos + 1]]);
        self.pos += 2;
        Ok(v)
    }

    fn read_bytes(&mut self, n: usize) -> Result<&'a [u8], DecodeError> {
        if self.pos + n > self.buf.len() {
            return Err(DecodeError::Truncated);
        }
        let s = &self.buf[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ctl_sample() -> QmiMessage {
        QmiMessage {
            qmux: QmuxHeader {
                ctrl_flag: ctrl_flag::FROM_CLIENT,
                service: service::CTL,
                client_id: 0,
            },
            sdu: Sdu::Ctl(CtlSdu {
                sdu_type: sdu_type::REQUEST,
                transaction_id: 1,
                // QMI_CTL_GET_VERSION_INFO — illustrative, not asserted.
                message_id: 0x0021,
            }),
            tlvs: vec![],
        }
    }

    fn nas_sample() -> QmiMessage {
        QmiMessage {
            qmux: QmuxHeader {
                ctrl_flag: ctrl_flag::FROM_CLIENT,
                service: service::NAS,
                client_id: 1,
            },
            sdu: Sdu::Service(SvcSdu {
                sdu_type: sdu_type::REQUEST,
                transaction_id: 0x4321,
                message_id: 0x0024,
            }),
            tlvs: vec![0x01, 0x02, 0x00, 0xAA, 0xBB],
        }
    }

    #[test]
    fn round_trip_ctl_message() {
        let msg = ctl_sample();
        let bytes = msg.encode();
        // 1 (marker) + 2 (length) + 3 (qmux body) + 6 (ctl sdu) + 0 = 12 bytes.
        assert_eq!(bytes.len(), 12);
        // length field = total - 1 = 11
        assert_eq!(u16::from_le_bytes([bytes[1], bytes[2]]), 11);

        let (decoded, n) = QmiMessage::decode(&bytes).expect("decode");
        assert_eq!(n, bytes.len());
        assert_eq!(decoded, msg);
    }

    #[test]
    fn round_trip_service_message_with_tlvs() {
        let msg = nas_sample();
        let bytes = msg.encode();
        // 1 + 2 + 3 + 7 (svc sdu) + 5 (tlvs) = 18
        assert_eq!(bytes.len(), 18);
        // length field = total - 1 = 17
        assert_eq!(u16::from_le_bytes([bytes[1], bytes[2]]), 17);

        let (decoded, n) = QmiMessage::decode(&bytes).expect("decode");
        assert_eq!(n, bytes.len());
        assert_eq!(decoded, msg);
    }

    #[test]
    fn decode_does_not_overrun_concatenated_buffers() {
        // A producer might write two frames back-to-back. decode() should
        // return only the first frame's byte count.
        let mut combined = nas_sample().encode();
        combined.extend_from_slice(&ctl_sample().encode());

        let (first, n) = QmiMessage::decode(&combined).expect("decode first");
        assert_eq!(first, nas_sample());
        assert_eq!(n, 18);

        let (second, m) = QmiMessage::decode(&combined[n..]).expect("decode second");
        assert_eq!(second, ctl_sample());
        assert_eq!(m, 12);
    }

    #[test]
    fn rejects_bad_if_type() {
        let bytes = [0x02u8, 0x09, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00];
        match QmiMessage::decode(&bytes) {
            Err(DecodeError::BadIfType(0x02)) => {}
            other => panic!("expected BadIfType(0x02), got {other:?}"),
        }
    }

    #[test]
    fn rejects_truncated_header() {
        // Only 4 bytes — way short of any valid frame.
        let bytes = [0x01u8, 0x09, 0x00, 0x00];
        match QmiMessage::decode(&bytes) {
            Err(DecodeError::Truncated) => {}
            other => panic!("expected Truncated, got {other:?}"),
        }
    }

    #[test]
    fn rejects_truncated_tlvs() {
        // Build a NAS frame then drop two TLV bytes off the end.
        let mut bytes = nas_sample().encode();
        bytes.truncate(bytes.len() - 2);
        match QmiMessage::decode(&bytes) {
            Err(DecodeError::Truncated) => {}
            other => panic!("expected Truncated, got {other:?}"),
        }
    }

    #[test]
    fn rejects_length_mismatch() {
        // Encode a CTL frame (true length=11), then poison the length field
        // to claim 99 bytes of body.
        let mut bytes = ctl_sample().encode();
        bytes[1] = 99;
        bytes[2] = 0;
        // Decode will Truncated *before* reaching the mismatch check (because
        // we walk the TLV bytes against the buffer first), so synthesise a
        // case where the body is fully present but length is wrong.
        let nas = nas_sample();
        let mut bytes = nas.encode();
        // Real length = 17. Tell the wire it's 16 instead.
        bytes[1] = 16;
        bytes[2] = 0;
        match QmiMessage::decode(&bytes) {
            Err(DecodeError::LengthMismatch {
                declared: 16,
                actual: 17,
            }) => {}
            other => panic!("expected LengthMismatch, got {other:?}"),
        }
    }

    #[test]
    fn ctl_uses_one_byte_transaction_id() {
        let bytes = ctl_sample().encode();
        // After if_type(1) + length(2) + flag(1) + svc(1) + clid(1) + type(1) = byte 7,
        // CTL transaction id is 1 byte at offset 7, and message_id LE follows at 8..10.
        assert_eq!(bytes[7], 1);
        assert_eq!(u16::from_le_bytes([bytes[8], bytes[9]]), 0x0021);
        // tlv_len at 10..12 = 0
        assert_eq!(u16::from_le_bytes([bytes[10], bytes[11]]), 0);
    }

    #[test]
    fn service_uses_two_byte_transaction_id() {
        let bytes = nas_sample().encode();
        // Service: txn at bytes[7..9], msg_id at bytes[9..11], tlv_len at bytes[11..13].
        assert_eq!(u16::from_le_bytes([bytes[7], bytes[8]]), 0x4321);
        assert_eq!(u16::from_le_bytes([bytes[9], bytes[10]]), 0x0024);
        assert_eq!(u16::from_le_bytes([bytes[11], bytes[12]]), 5);
    }
}
