//! Self-generated DIAG `LOG_CONFIG_F` SET_MASK packets.
//!
//! Builds the modem log-mask activation frames **from the public 3GPP /
//! Qualcomm DIAG protocol** rather than replaying captured vendor bytes.
//! This is what tells the modem which log codes to actually emit once the
//! SWITCH_LOGGING subscription is up — without it the stream stays silent.
//!
//! ## Wire layout
//!
//! ```text
//!  USER_SPACE_DATA wrapper : 20 00 00 00
//!  ── HDLC frame ──────────────────────────────
//!    DIAG LOG_CONFIG_F payload:
//!      u8   cmd_code   = 0x73
//!      u8   pad[3]     = 00 00 00
//!      u32  operation  = 3            (LOG_CONFIG_SET_MASK)
//!      u32  equip_id                  (log_code >> 12)
//!      u32  last_item                 (highest item_id to size the bitmap)
//!      u8   mask[ceil((last_item+1)/8)]   bit i set ⇒ log code (equip<<12|i) on
//!    CRC-16/X.25 (2 bytes, LE)
//!    0x7E flag
//!  (0x7D/0x7E inside the payload+CRC are HDLC-escaped)
//! ```
//!
//! ## Why generate instead of replay
//!
//! The log codes (0xB0C0 LTE RRC, 0xB821 NR RRC, 0x156E IMS SIP, 0xB0EC
//! NAS, …) and the LOG_CONFIG_F format are all public (SCAT / QCSuper /
//! MobileInsight). Only the *layering* — wrapping LOG_CONFIG_F in a
//! USER_SPACE_DATA + HDLC frame and sending it on the diag-router
//! SEQPACKET socket after SWITCH_LOGGING — was non-obvious; we recovered
//! that from a wire capture. With the format understood we emit our own
//! masks for exactly the codes our decoders handle, so there is no
//! vendor-byte dependency in the activation path.

/// Qualcomm `equip_id` for a 16-bit log code is its top nibble.
pub fn equip_id_of(log_code: u16) -> u8 {
    ((log_code >> 12) & 0xF) as u8
}

/// `item_id` is the low 12 bits.
pub fn item_id_of(log_code: u16) -> u16 {
    log_code & 0x0FFF
}

const DIAG_CMD_LOG_CONFIG_F: u8 = 0x73;
const LOG_CONFIG_SET_MASK: u32 = 3;
const USER_SPACE_DATA_TAG: u32 = 0x20;
const HDLC_FLAG: u8 = 0x7E;
const HDLC_ESC: u8 = 0x7D;
const HDLC_ESC_MASK: u8 = 0x20;

/// CRC-16/X.25 (a.k.a. CRC-CCITT, reflected, poly 0x1021, init 0xFFFF,
/// xorout 0xFFFF) — the variant Qualcomm DIAG HDLC uses.
fn crc16_x25(data: &[u8]) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for &b in data {
        crc ^= b as u16;
        for _ in 0..8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ 0x8408;
            } else {
                crc >>= 1;
            }
        }
    }
    !crc
}

/// HDLC-escape a byte stream and append the trailing flag. Does NOT add
/// the CRC — caller appends CRC bytes into `data` first if needed. Here
/// we escape the whole payload+CRC then add one 0x7E flag.
fn hdlc_escape_with_flag(payload_and_crc: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload_and_crc.len() + 8);
    for &b in payload_and_crc {
        if b == HDLC_FLAG || b == HDLC_ESC {
            out.push(HDLC_ESC);
            out.push(b ^ HDLC_ESC_MASK);
        } else {
            out.push(b);
        }
    }
    out.push(HDLC_FLAG);
    out
}

/// Build one `LOG_CONFIG_F SET_MASK` USER_SPACE_DATA frame enabling the
/// given `item_ids` within `equip_id`. `last_item` sizes the bitmap and
/// must be ≥ the largest item enabled (we round it up to a byte boundary).
pub fn build_set_mask(equip_id: u8, item_ids: &[u16]) -> Vec<u8> {
    let last_item = item_ids.iter().copied().max().unwrap_or(0) as u32;
    let bitmap_bytes = (last_item as usize / 8) + 1;

    // DIAG payload (pre-HDLC)
    let mut payload = Vec::with_capacity(16 + bitmap_bytes);
    payload.push(DIAG_CMD_LOG_CONFIG_F);
    payload.extend_from_slice(&[0, 0, 0]); // pad
    payload.extend_from_slice(&LOG_CONFIG_SET_MASK.to_le_bytes());
    payload.extend_from_slice(&(equip_id as u32).to_le_bytes());
    payload.extend_from_slice(&(last_item + 1).to_le_bytes());

    let mut bitmap = vec![0u8; bitmap_bytes];
    for &item in item_ids {
        let idx = item as usize;
        bitmap[idx / 8] |= 1 << (idx % 8);
    }
    payload.extend_from_slice(&bitmap);

    // CRC then HDLC-escape the (payload || crc) and append the flag.
    let crc = crc16_x25(&payload);
    let mut with_crc = payload;
    with_crc.extend_from_slice(&crc.to_le_bytes());
    let hdlc = hdlc_escape_with_flag(&with_crc);

    // Prepend the diag-router USER_SPACE_DATA tag.
    let mut frame = Vec::with_capacity(4 + hdlc.len());
    frame.extend_from_slice(&USER_SPACE_DATA_TAG.to_le_bytes());
    frame.extend_from_slice(&hdlc);
    frame
}

/// The log codes our decoders actually handle, grouped for mask
/// generation. Mirrors `diag_dci::client::make_router` registrations.
pub const SIGNALING_LOG_CODES: &[u16] = &[
    // IMS SIP (equip 1)
    0x1568, 0x156E,
    // IMS supplementary: RTP/RTCP header + XCAP (#5 + #4 of the wider
    // expansion). Exact numbers vary by firmware; we list the cited
    // Qualcomm assignments and let SET_MASK try them all — receiver
    // tolerates codes that don't actually exist on this firmware.
    0x156B, // IMS Audio RTP capture
    0x156D, // IMS RTCP report
    0x1571, // IMS XCAP request/response
    0x1572, // IMS WiFi Calling supplementary

    // LTE RRC OTA (equip 0xB)
    0xB0C0,
    // LTE NAS EMM/ESM plain OTA in/out (equip 0xB). ESM OTA is
    // 0xB0E2/0xB0E3; 0xB0E5 is the ESM bearer-context *state* log.
    0xB0EC, 0xB0ED, 0xB0E2, 0xB0E3,
    // NR RRC OTA (equip 0xB)
    0xB821,
    // NR NAS 5GMM/5GSM in/out (equip 0xB)
    0xB97F, 0xB980, 0xB981, 0xB982,
    // Useful low-level context our recogniser/UI surface
    0xB0C1, 0xB0C2, // LTE RRC MIB / serving-cell
    0xB822, 0xB823, // NR RRC MIB / serving-cell

    // ML1 / PHY measurements (#7) — RSRP/RSRQ/SINR + beam tracking
    0xB179, // LTE ML1 Serving Cell Info
    0xB17F, // LTE ML1 Cell Measurement Result
    0xB97A, // NR5G ML1 Measurement Result
    0xB97E, // NR5G ML1 Searcher Measurement

    // NR MAC / RLC / PDCP (#3) — Layer-2 PDU contents
    0xB883, // NR5G MAC DCI
    0xB880, // NR5G MAC PDSCH stats
    0xB888, // NR5G MAC PUSCH stats
    0xB870, // NR5G RLC UL Stats
    0xB871, // NR5G RLC DL Stats
];

/// Build the full set of SET_MASK frames covering every equip_id that
/// appears in [`SIGNALING_LOG_CODES`]. Returns one frame per equip_id.
pub fn signaling_set_mask_frames() -> Vec<Vec<u8>> {
    use std::collections::BTreeMap;
    let mut by_equip: BTreeMap<u8, Vec<u16>> = BTreeMap::new();
    for &code in SIGNALING_LOG_CODES {
        by_equip
            .entry(equip_id_of(code))
            .or_default()
            .push(item_id_of(code));
    }
    by_equip
        .into_iter()
        .map(|(equip, items)| build_set_mask(equip, &items))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn equip_and_item_split() {
        assert_eq!(equip_id_of(0xB0C0), 0xB);
        assert_eq!(item_id_of(0xB0C0), 0x0C0);
        assert_eq!(equip_id_of(0x156E), 0x1);
        assert_eq!(item_id_of(0x156E), 0x56E);
    }

    /// CRC-16/X.25 known-answer: "123456789" → 0x906E.
    #[test]
    fn crc16_x25_known_answer() {
        assert_eq!(crc16_x25(b"123456789"), 0x906E);
    }

    #[test]
    fn hdlc_escapes_flag_and_esc() {
        let out = hdlc_escape_with_flag(&[0x7E, 0x7D, 0x41]);
        // 0x7E → 7D 5E ; 0x7D → 7D 5D ; 0x41 passthrough ; trailing 7E.
        assert_eq!(out, vec![0x7D, 0x5E, 0x7D, 0x5D, 0x41, 0x7E]);
    }

    #[test]
    fn set_mask_structure() {
        // equip 1, items 0x568 + 0x56E (IMS SIP).
        let frame = build_set_mask(1, &[0x568, 0x56E]);
        assert_eq!(&frame[0..4], &[0x20, 0x00, 0x00, 0x00], "USER_SPACE_DATA tag");
        assert_eq!(frame[4], 0x73, "LOG_CONFIG_F");
        assert_eq!(u32::from_le_bytes(frame[8..12].try_into().unwrap()), 3, "SET_MASK op");
        assert_eq!(u32::from_le_bytes(frame[12..16].try_into().unwrap()), 1, "equip_id");
        // last_item = max item + 1 = 0x56F
        assert_eq!(u32::from_le_bytes(frame[16..20].try_into().unwrap()), 0x56F);
        // Frame ends with HDLC flag.
        assert_eq!(*frame.last().unwrap(), 0x7E);
    }

    #[test]
    fn signaling_frames_cover_equip_1_and_11() {
        let frames = signaling_set_mask_frames();
        // equip 1 (IMS) + equip 0xB (RRC/NAS) = 2 frames.
        assert_eq!(frames.len(), 2);
        for f in &frames {
            assert_eq!(&f[0..4], &[0x20, 0x00, 0x00, 0x00]);
            assert_eq!(f[4], 0x73);
        }
    }
}
