//! LTE RRC OTA log packet (0xB0C0) parser.
//!
//! Subpacket layouts follow the SCAT convention: **byte 0 = subpacket
//! version**, and the rest of the header layout depends on which version
//! band we're in. The naming `rrc_rel_maj` / `rrc_rel_min` here refers
//! to the LTE-RRC release the modem reports inside the subpacket — NOT
//! the subpacket version itself.
//!
//! Cross-referenced against SCAT
//! `src/scat/parsers/qualcomm/diagltelogparser.py::parse_lte_rrc`.
//!
//! ```text
//! Version 2-4  (legacy 5G-less, 12-byte body @ [1:13])
//!   <BB BHHH BH>  rrc_rel_maj rrc_rel_min rbid pci(H) earfcn(H) sfn_subfn(H) pdu_num len(H)
//!
//! Version 5-7  (early Rel-9 era, 16 bytes @ [1:17])
//!   <BB BHHH BLH>  ... sib_mask(L) len(H)
//!
//! Version 8-24 (Rel-10+ baseline, 18 bytes @ [1:19])
//!   <BB BHLH BLH>  rrc_rel_maj rrc_rel_min rbid pci(H) earfcn(L) sfn_subfn(H) pdu_num sib_mask(L) len(H)
//!
//! Version 25-29 (ENDC support, 20 bytes @ [1:21])
//!   <BBBB BHLH BLH>  rrc_rel_maj rrc_rel_min nr_rrc_rel_maj nr_rrc_rel_min rbid pci(H) earfcn(L) sfn_subfn(H) pdu_num sib_mask(L) len(H)
//!
//! Version 30+ (segmented RRC, 23 bytes @ [1:24])
//!   <BBBB BHLH BLHBBB>  ... unk1(B) unk2(B) segment_id(B)
//! ```
//!
//! Mi 12 Pro X65 firmware emits v27 (= 0x1B). Older Mi 8 / Pixel 3 era
//! firmware would emit v9 / v15 / v19. We accept all of these.

use std::convert::TryInto;

/// LTE RRC PDU channel + direction. The on-the-wire `pdu_num` byte maps
/// to these per Qualcomm's `enum lte_rrc_log_pdu_num_t`, but the integer
/// values **shift across subpacket versions** — we resolve `pdu_num` to
/// this enum via [`from_pdu_num`] which picks the right table per
/// pkt_version.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LtePduChannel {
    UlCcch = 1,
    UlDcch = 2,
    DlCcch = 3,
    DlDcch = 4,
    BcchBch = 5,
    BcchDlSch = 6,
    PcchBch = 7,
    McchBcch = 8,
}

impl LtePduChannel {
    /// Legacy mapping used by v1..v14 subpackets. Kept around so older
    /// firmware captures (and our long-standing unit tests for v17 — which
    /// historically used this mapping in synth fixtures) keep round-tripping.
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::UlCcch),
            2 => Some(Self::UlDcch),
            3 => Some(Self::DlCcch),
            4 => Some(Self::DlDcch),
            5 => Some(Self::BcchBch),
            6 => Some(Self::BcchDlSch),
            7 => Some(Self::PcchBch),
            8 => Some(Self::McchBcch),
            _ => None,
        }
    }

    /// Version-aware decode.
    ///
    /// SCAT's `lte_rrc_log_pdu_num_t` shifted at subpacket version 15:
    /// pre-v15 used `UL_CCCH=1, UL_DCCH=2, DL_CCCH=3, DL_DCCH=4, BCCH_BCH=5,
    /// BCCH_DL_SCH=6, PCCH=7, MCCH=8`, but v15+ reordered to
    /// `BCCH_BCH=1, BCCH_DL_SCH=2, MCCH=3, PCCH=4, DL_CCCH=5, DL_DCCH=6,
    /// UL_CCCH=7, UL_DCCH=8`. pdu_num 9..=15 are the LTE-M / NB-IoT
    /// channel variants (BR / NB suffixes per SCAT v2). We fold them
    /// into the closest non-NB equivalent so the channel filter doesn't
    /// blackhole them — losing the NB / BR suffix is fine for UX, the
    /// underlying PDU is still in `pdu_hex` for forensic use.
    ///
    /// Modern X55/X65/X70/X80 modems all emit v25+ frames so they hit
    /// the v15+ table — without this we silently mislabelled every UL
    /// RRC frame as PCCH/MCCH (which downstream then renders as ↓).
    pub fn from_pdu_num(pkt_version: u8, v: u8) -> Option<Self> {
        if pkt_version >= 15 {
            match v {
                1 => Some(Self::BcchBch),
                2 => Some(Self::BcchDlSch),
                3 => Some(Self::McchBcch),
                4 => Some(Self::PcchBch),
                5 => Some(Self::DlCcch),
                6 => Some(Self::DlDcch),
                7 => Some(Self::UlCcch),
                8 => Some(Self::UlDcch),
                // LTE-M (eMTC) — share channel semantics with v15+ DL/UL.
                9 => Some(Self::BcchDlSch),   // BCCH_DL_SCH_BR
                // NB-IoT (Cat-NB1/NB2) — same here.
                10 => Some(Self::BcchDlSch),  // BCCH_DL_SCH_NB
                11 => Some(Self::PcchBch),    // PCCH_NB
                12 => Some(Self::DlCcch),     // DL_CCCH_NB
                13 => Some(Self::DlDcch),     // DL_DCCH_NB
                14 => Some(Self::UlCcch),     // UL_CCCH_NB
                15 => Some(Self::UlDcch),     // UL_DCCH_NB
                _ => None,
            }
        } else {
            Self::from_u8(v)
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::UlCcch => "UL_CCCH",
            Self::UlDcch => "UL_DCCH",
            Self::DlCcch => "DL_CCCH",
            Self::DlDcch => "DL_DCCH",
            Self::BcchBch => "BCCH_BCH",
            Self::BcchDlSch => "BCCH_DL_SCH",
            Self::PcchBch => "PCCH",
            Self::McchBcch => "MCCH",
        }
    }
}

/// LTE RRC OTA parsed log packet.
#[derive(Debug, Clone)]
pub struct LteRrcOta {
    pub rrc_rel_maj: u8,
    pub rrc_rel_min: u8,
    pub rb_id: u8,
    /// LTE RRC version + EUTRA legacy field. Repurposed as `freq_class`
    /// in older layouts; not surfaced through the daemon API today.
    pub freq_class: u8,
    pub earfcn: u32,
    pub pci: u16,
    pub sfn: u32,
    pub channel: LtePduChannel,
    pub pdu: Vec<u8>,
    /// Segmentation metadata. `segment_id == 0` and `total_segments == Some(1)`
    /// (or `is_last == true`) describe the single-frame case. v2-v29
    /// subpackets are always single-frame; v30+ may carry intermediate
    /// segments which the handler must reassemble.
    pub segment_id: u8,
    pub total_segments: Option<u8>,
    pub is_last: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum ParseError {
    TooShort { needed: usize, got: usize },
    UnknownVersion { maj: u8, min: u8 },
    UnknownChannel { pdu_num: u8 },
    PduTruncated { advertised: u32, available: usize },
}

/// Parse the payload of a 0xB0C0 LTE RRC OTA log packet. The payload here is
/// the bytes **after** the 16-byte DIAG log header (see `diag_log::packet`).
///
/// Byte 0 of the payload is the subpacket version; everything else depends
/// on which version band we're in.
pub fn parse_lte_rrc_ota(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    if buf.is_empty() {
        return Err(ParseError::TooShort { needed: 1, got: 0 });
    }
    let pkt_version = buf[0];
    match pkt_version {
        2..=4 => parse_v2_v4(buf),
        5..=7 => parse_v5_v7(buf),
        8..=24 => parse_v8_v24(buf),
        25..=29 => parse_v25_v29(buf),
        30..=63 => parse_v30(buf),
        _ => Err(ParseError::UnknownVersion {
            maj: pkt_version,
            min: buf.get(1).copied().unwrap_or(0),
        }),
    }
}

fn need(buf: &[u8], n: usize) -> Result<(), ParseError> {
    if buf.len() < n {
        Err(ParseError::TooShort { needed: n, got: buf.len() })
    } else {
        Ok(())
    }
}

/// SCAT layout for v2-v4. 13-byte header, 16-bit earfcn.
fn parse_v2_v4(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    const H: usize = 13;
    need(buf, H)?;
    let rrc_rel_maj = buf[1];
    let rrc_rel_min = buf[2];
    let rb_id = buf[3];
    let pci = u16::from_le_bytes([buf[4], buf[5]]);
    let earfcn = u16::from_le_bytes([buf[6], buf[7]]) as u32;
    let sfn_subfn = u16::from_le_bytes([buf[8], buf[9]]);
    let pdu_num = buf[10];
    let pdu_size = u16::from_le_bytes([buf[11], buf[12]]) as usize;
    finalize(buf, H, rrc_rel_maj, rrc_rel_min, rb_id, 0, pci, earfcn, sfn_subfn, pdu_num, pdu_size, Seg::single())
}

/// SCAT layout for v5-v7. 16-byte header, 16-bit earfcn, adds sib_mask.
fn parse_v5_v7(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    const H: usize = 17;
    need(buf, H)?;
    let rrc_rel_maj = buf[1];
    let rrc_rel_min = buf[2];
    let rb_id = buf[3];
    let pci = u16::from_le_bytes([buf[4], buf[5]]);
    let earfcn = u16::from_le_bytes([buf[6], buf[7]]) as u32;
    let sfn_subfn = u16::from_le_bytes([buf[8], buf[9]]);
    let pdu_num = buf[10];
    // sib_mask at buf[11..15] — discarded
    let pdu_size = u16::from_le_bytes([buf[15], buf[16]]) as usize;
    finalize(buf, H, rrc_rel_maj, rrc_rel_min, rb_id, 0, pci, earfcn, sfn_subfn, pdu_num, pdu_size, Seg::single())
}

/// SCAT v8-v24. 18-byte header @ [1:19], 32-bit earfcn (still LTE only).
fn parse_v8_v24(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    const H: usize = 19;
    need(buf, H)?;
    let rrc_rel_maj = buf[1];
    let rrc_rel_min = buf[2];
    let rb_id = buf[3];
    let pci = u16::from_le_bytes([buf[4], buf[5]]);
    let earfcn = u32::from_le_bytes(buf[6..10].try_into().unwrap());
    let sfn_subfn = u16::from_le_bytes([buf[10], buf[11]]);
    let pdu_num = buf[12];
    // sib_mask at buf[13..17] — discarded
    let pdu_size = u16::from_le_bytes([buf[17], buf[18]]) as usize;
    finalize(buf, H, rrc_rel_maj, rrc_rel_min, rb_id, 0, pci, earfcn, sfn_subfn, pdu_num, pdu_size, Seg::single())
}

/// SCAT v25-v29. 20-byte header @ [1:21], ENDC adds nr_rrc_rel_maj/min.
/// X65 firmware (Mi 12 Pro) emits v27 from this band.
fn parse_v25_v29(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    const H: usize = 21;
    need(buf, H)?;
    let rrc_rel_maj = buf[1];
    let rrc_rel_min = buf[2];
    let _nr_rrc_rel_maj = buf[3];
    let _nr_rrc_rel_min = buf[4];
    let rb_id = buf[5];
    let pci = u16::from_le_bytes([buf[6], buf[7]]);
    let earfcn = u32::from_le_bytes(buf[8..12].try_into().unwrap());
    let sfn_subfn = u16::from_le_bytes([buf[12], buf[13]]);
    let pdu_num = buf[14];
    // sib_mask at buf[15..19] — discarded
    let pdu_size = u16::from_le_bytes([buf[19], buf[20]]) as usize;
    finalize(buf, H, rrc_rel_maj, rrc_rel_min, rb_id, 0, pci, earfcn, sfn_subfn, pdu_num, pdu_size, Seg::single())
}

/// SCAT v30+. 23-byte header @ [1:24], adds RRC segmentation.
///
/// Bytes 21..24: `total_segments` (u8), `is_last` flag (u8, non-zero = last
/// fragment), `segment_id` (u8). Reassembly happens in the handler via
/// `reassembly::Reassembler`; for non-segmented packets (total==1) the
/// message body parses as a standalone PDU.
fn parse_v30(buf: &[u8]) -> Result<LteRrcOta, ParseError> {
    const H: usize = 24;
    need(buf, H)?;
    let rrc_rel_maj = buf[1];
    let rrc_rel_min = buf[2];
    let _nr_rrc_rel_maj = buf[3];
    let _nr_rrc_rel_min = buf[4];
    let rb_id = buf[5];
    let pci = u16::from_le_bytes([buf[6], buf[7]]);
    let earfcn = u32::from_le_bytes(buf[8..12].try_into().unwrap());
    let sfn_subfn = u16::from_le_bytes([buf[12], buf[13]]);
    let pdu_num = buf[14];
    let pdu_size = u16::from_le_bytes([buf[19], buf[20]]) as usize;
    let total = buf[21];
    let is_last_flag = buf[22] != 0;
    let segment_id = buf[23];
    let seg = Seg {
        segment_id,
        total_segments: if total == 0 { None } else { Some(total) },
        is_last: is_last_flag || total <= 1,
    };
    finalize(buf, H, rrc_rel_maj, rrc_rel_min, rb_id, 0, pci, earfcn, sfn_subfn, pdu_num, pdu_size, seg)
}

/// Per-packet segmentation metadata; v2-v29 always emit `single()`.
#[derive(Debug, Clone, Copy)]
struct Seg {
    segment_id: u8,
    total_segments: Option<u8>,
    is_last: bool,
}

impl Seg {
    fn single() -> Self {
        Self { segment_id: 0, total_segments: Some(1), is_last: true }
    }
}

fn finalize(
    buf: &[u8],
    header_len: usize,
    rrc_rel_maj: u8,
    rrc_rel_min: u8,
    rb_id: u8,
    freq_class: u8,
    pci: u16,
    earfcn: u32,
    sfn_subfn: u16,
    pdu_num: u8,
    pdu_size: usize,
    seg: Seg,
) -> Result<LteRrcOta, ParseError> {
    // buf[0] is the subpacket pkt_version — needed to pick the right
    // pdu_num→channel table (pre-v15 vs v15+ used different enums).
    let pkt_version = buf.first().copied().unwrap_or(0);
    let channel = LtePduChannel::from_pdu_num(pkt_version, pdu_num)
        .ok_or(ParseError::UnknownChannel { pdu_num })?;
    let pdu = buf.get(header_len..header_len + pdu_size).ok_or(ParseError::PduTruncated {
        advertised: pdu_size as u32,
        available: buf.len().saturating_sub(header_len),
    })?;
    // sfn_subfn is a packed 16-bit: high 12 bits = SFN, low 4 bits = subframe.
    // We surface the combined value as `sfn` for downstream consistency.
    Ok(LteRrcOta {
        rrc_rel_maj,
        rrc_rel_min,
        rb_id,
        freq_class,
        earfcn,
        pci,
        sfn: u32::from(sfn_subfn),
        channel,
        pdu: pdu.to_vec(),
        segment_id: seg.segment_id,
        total_segments: seg.total_segments,
        is_last: seg.is_last,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Build a SCAT-style v17 LTE subpacket: byte 0 = version, then the
    /// v8-v24 layout follows.
    fn synth_v17(channel: LtePduChannel, pdu: &[u8]) -> Vec<u8> {
        let mut buf = Vec::with_capacity(19 + pdu.len());
        buf.push(17);                                       // pkt_version
        buf.push(15);                                       // rrc_rel_maj
        buf.push(2);                                        // rrc_rel_min
        buf.push(0);                                        // rb_id
        buf.extend_from_slice(&453u16.to_le_bytes());       // pci
        buf.extend_from_slice(&100u32.to_le_bytes());       // earfcn
        buf.extend_from_slice(&123u16.to_le_bytes());       // sfn_subfn
        buf.push(pdu_num_for_v15plus(channel));             // pdu_num (v15+ table)
        buf.extend_from_slice(&0u32.to_le_bytes());         // sib_mask
        buf.extend_from_slice(&(pdu.len() as u16).to_le_bytes()); // len
        buf.extend_from_slice(pdu);
        buf
    }

    /// Inverse of [`LtePduChannel::from_pdu_num`] for the v15+ table —
    /// only used by the test synthesisers below to emit byte-identical
    /// fixtures for what real modems put on the wire.
    fn pdu_num_for_v15plus(c: LtePduChannel) -> u8 {
        match c {
            LtePduChannel::BcchBch => 1,
            LtePduChannel::BcchDlSch => 2,
            LtePduChannel::McchBcch => 3,
            LtePduChannel::PcchBch => 4,
            LtePduChannel::DlCcch => 5,
            LtePduChannel::DlDcch => 6,
            LtePduChannel::UlCcch => 7,
            LtePduChannel::UlDcch => 8,
        }
    }

    #[test]
    fn parse_v17_dl_dcch() {
        let pdu = [0xAB, 0xCD, 0xEF];
        let buf = synth_v17(LtePduChannel::DlDcch, &pdu);
        let parsed = parse_lte_rrc_ota(&buf).expect("parse");
        assert_eq!(parsed.rrc_rel_maj, 15);
        assert_eq!(parsed.pci, 453);
        assert_eq!(parsed.earfcn, 100);
        assert_eq!(parsed.channel, LtePduChannel::DlDcch);
        assert_eq!(parsed.pdu, pdu);
    }

    /// Real Mi 12 Pro v27 capture. Validates the v25-v29 layout. The wire
    /// byte at offset 14 is `pdu_num=7`; under the v15+ table that means
    /// UL_CCCH (pre-v15 it would have been PCCH, hence the earlier
    /// confusion).
    #[test]
    fn parse_v27_mi12pro_ul_ccch() {
        let bytes: Vec<u8> = vec![
            0x1B, 0x10, 0x10, 0x10, 0x60, 0x00, 0xF9, 0x00, 0xE2, 0x05, 0x00, 0x00, 0xB9, 0x34,
            0x07, 0x00, 0x00, 0x00, 0x00, 0x07, 0x00, 0x40, 0x04, 0x8E, 0xB8, 0x91, 0x79, 0x30,
        ];
        let parsed = parse_lte_rrc_ota(&bytes).expect("v27 parse");
        assert_eq!(parsed.pci, 249, "Mi 12 Pro PCI");
        assert_eq!(parsed.earfcn, 1506, "LTE Band 3 carrier");
        assert_eq!(parsed.channel, LtePduChannel::UlCcch, "v15+ pdu_num=7 → UL_CCCH");
        assert_eq!(parsed.pdu.len(), 7);
        assert_eq!(parsed.pdu, vec![0x40, 0x04, 0x8E, 0xB8, 0x91, 0x79, 0x30]);
    }

    #[test]
    fn unknown_version_rejected() {
        let buf = vec![1u8; 30]; // version 1 below the 2..=63 acceptance band
        match parse_lte_rrc_ota(&buf) {
            Err(ParseError::UnknownVersion { maj: 1, .. }) => (),
            other => panic!("expected UnknownVersion, got {other:?}"),
        }
    }

    #[test]
    fn unknown_channel_rejected() {
        let mut buf = synth_v17(LtePduChannel::UlDcch, &[0; 2]);
        buf[12] = 99;  // pdu_num at offset 12 in v8-v24 layout
        match parse_lte_rrc_ota(&buf) {
            Err(ParseError::UnknownChannel { pdu_num: 99 }) => (),
            other => panic!("expected UnknownChannel, got {other:?}"),
        }
    }

    #[test]
    fn pdu_too_short_rejected() {
        let mut buf = synth_v17(LtePduChannel::DlCcch, &[0xAA; 5]);
        // len field at bytes 17..19 — claim 999, only 5 follow.
        buf[17..19].copy_from_slice(&999u16.to_le_bytes());
        match parse_lte_rrc_ota(&buf) {
            Err(ParseError::PduTruncated { advertised: 999, .. }) => (),
            other => panic!("expected PduTruncated, got {other:?}"),
        }
    }

    #[test]
    fn channel_names() {
        assert_eq!(LtePduChannel::UlDcch.name(), "UL_DCCH");
        assert_eq!(LtePduChannel::BcchDlSch.name(), "BCCH_DL_SCH");
    }
}
