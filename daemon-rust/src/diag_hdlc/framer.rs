//! HDLC de-framer for Qualcomm DIAG modem packets.
//!
//! A complete frame on the wire looks like:
//!
//! ```text
//! [unescaped data...] [CRC-16 lo] [CRC-16 hi] [0x7E flag]
//! ```
//!
//! With escapes:
//! - `0x7E` → `0x7D 0x5E` (would otherwise be a flag)
//! - `0x7D` → `0x7D 0x5D` (would otherwise be an escape)
//!
//! Some captures elide the leading 0x7E flag (the frame starts right after
//! the SEQPACKET outer header). We tolerate both: a leading 0x7E is skipped
//! if present.
//!
//! On success returns the unescaped data bytes (excluding CRC and flag).
//! `verify_crc=true` validates CRC-16-X25 of the unescaped data against the
//! trailer 2 bytes; pass `false` to skip validation when working with
//! synthesised test fixtures whose CRC may be stale.

use super::crc16::crc16_x25;

/// Errors decoding an HDLC frame.
#[derive(Debug, PartialEq, Eq)]
pub enum DeframeError {
    /// Input ended before the trailing 0x7E flag was seen.
    NoTerminator,
    /// `0x7D` was followed by a byte other than `0x5E` or `0x5D`.
    BadEscape(u8),
    /// Frame too short to contain CRC + flag.
    TooShort,
    /// CRC mismatch.
    CrcMismatch { expected: u16, actual: u16 },
}

/// De-frame one HDLC packet from `buf`. Returns `(payload, consumed)` —
/// `consumed` is the number of input bytes used (so callers can advance
/// past this frame in a stream). The returned `payload` excludes the CRC
/// and trailing 0x7E.
pub fn deframe(buf: &[u8], verify_crc: bool) -> Result<(Vec<u8>, usize), DeframeError> {
    let mut i = 0;
    // Tolerate optional leading 0x7E flag.
    if buf.first() == Some(&0x7E) {
        i = 1;
    }

    let mut out = Vec::with_capacity(buf.len());
    while i < buf.len() {
        match buf[i] {
            0x7E => {
                // End of frame.
                if out.len() < 2 {
                    return Err(DeframeError::TooShort);
                }
                let crc_hi = out.pop().unwrap();
                let crc_lo = out.pop().unwrap();
                let frame_crc = u16::from_le_bytes([crc_lo, crc_hi]);
                if verify_crc {
                    let calc = crc16_x25(&out);
                    if calc != frame_crc {
                        return Err(DeframeError::CrcMismatch {
                            expected: frame_crc,
                            actual: calc,
                        });
                    }
                }
                return Ok((out, i + 1));
            }
            0x7D => {
                if i + 1 >= buf.len() {
                    return Err(DeframeError::NoTerminator);
                }
                let next = buf[i + 1];
                let decoded = match next {
                    0x5E => 0x7E,
                    0x5D => 0x7D,
                    other => return Err(DeframeError::BadEscape(other)),
                };
                out.push(decoded);
                i += 2;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    Err(DeframeError::NoTerminator)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn synthesized_frame_roundtrip() {
        // Build a frame from scratch using our CRC, then de-frame it.
        // Body = simulated LTE_PUCCH_TX_REPORT: cmd_code=0x10, pad=0x00,
        //   outer_len=0x24, inner_len=0x24, log_code=0xB8C9, qclock + payload.
        let body: Vec<u8> = vec![
            0x10, 0x00, 0x24, 0x00, 0x24, 0x00, 0xc9, 0xb8, 0x52, 0xab, 0x20, 0x3f, 0x61, 0x61,
            0x10, 0x01, 0x00, 0x00, 0x02, 0x00, 0x36, 0xad, 0x7c, 0xca, 0x00, 0x00, 0x00, 0xfc,
            0x0c, 0x00, 0xfe, 0x04, 0x10, 0x00, 0xfe, 0x04, 0x10, 0x00,
        ];
        let crc = crc16_x25(&body);
        let mut wire = body.clone();
        wire.extend_from_slice(&crc.to_le_bytes());
        wire.push(0x7E);

        let (payload, consumed) = deframe(&wire, true).expect("decode");
        assert_eq!(consumed, wire.len());
        assert_eq!(payload, body);
        assert_eq!(&payload[0..2], &[0x10, 0x00]); // cmd_code LOG_F + pad
        assert_eq!(&payload[6..8], &[0xc9, 0xb8]); // log_code LE 0xB8C9

        // Accept leading 0x7E flag too
        wire.insert(0, 0x7E);
        let (payload2, _) = deframe(&wire, true).expect("decode with leading flag");
        assert_eq!(payload2, body);
    }

    #[test]
    fn escape_handling() {
        // Construct a packet whose payload contains a 0x7E (must be escaped
        // on the wire). Use a single byte payload = 0x7E.
        // CRC of [0x7E] under CRC-16-X25:
        let pay = [0x7Eu8];
        let crc = crc16_x25(&pay);
        let mut wire = vec![0x7D, 0x5E]; // escaped 0x7E
        wire.push((crc & 0xFF) as u8);
        wire.push((crc >> 8) as u8);
        wire.push(0x7E);
        let (out, n) = deframe(&wire, true).expect("decode");
        assert_eq!(out, vec![0x7E]);
        assert_eq!(n, wire.len());

        // Same for an escaped 0x7D.
        let pay2 = [0x7Du8];
        let crc2 = crc16_x25(&pay2);
        let mut wire2 = vec![0x7D, 0x5D];
        wire2.push((crc2 & 0xFF) as u8);
        wire2.push((crc2 >> 8) as u8);
        wire2.push(0x7E);
        let (out2, _) = deframe(&wire2, true).expect("decode 0x7D");
        assert_eq!(out2, vec![0x7D]);
    }

    #[test]
    fn bad_escape_rejected() {
        let bad = [0x7D, 0xFF, 0x7E];
        assert!(matches!(deframe(&bad, false), Err(DeframeError::BadEscape(0xFF))));
    }

    #[test]
    fn no_terminator() {
        let truncated = [0x10, 0x20, 0x30];
        assert_eq!(deframe(&truncated, false), Err(DeframeError::NoTerminator));
    }

    #[test]
    fn crc_mismatch_caught() {
        let mut bad = vec![
            0x10, 0x00, 0x24, 0x00, 0x24, 0x00, 0xc9, 0xb8,
            // wrong CRC
            0x00, 0x00,
            0x7e,
        ];
        match deframe(&bad, true) {
            Err(DeframeError::CrcMismatch { .. }) => (),
            other => panic!("expected CrcMismatch, got {other:?}"),
        }

        // Same data with verify_crc=false should pass
        bad[8] = 0x00;
        bad[9] = 0x00;
        let (_p, _n) = deframe(&bad, false).expect("decode without verify");
    }
}
