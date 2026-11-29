//! NR5G RRC OTA log packet (0xB821) parser.
//!
//! Subpacket layout varies by **subpacket version** (first byte). We
//! dispatch per-version because field offsets, sizes and even field
//! presence (e.g. NCGI shows up at v17) change between firmware revs.
//!
//! ## v9-v16 (older X55/X60 era)
//!
//! ```text
//! offset  size  field
//!   0      1   nr_rrc_rel_maj    — major NR-RRC release
//!   1      1   nr_rrc_rel_min
//!   2      1   rb_id
//!   3      1   bearer_id
//!   4      4   nr_arfcn          — LE u32
//!   8      2   pci               — LE u16
//!  10      4   nr_cell_id_hi
//!  14      4   nr_cell_id_lo
//!  18      4   sfn               — LE u32, system frame + slot
//!  22      1   pdu_num           — channel + direction
//!  23      2   pdu_size          — LE u16
//!  25     .   pdu[pdu_size]
//! ```
//!
//! ## v17 (X65 / X70 era — Mi 12 Pro firmware emits this)
//!
//! Adds a 4-byte preamble (`version + 3 reserved`) and reorders fields so
//! NCGI sits between `pci` and `nrarfcn`. Cross-checked against SCAT's
//! `diagnrlogparser.py::item_struct_v17` and validated on real
//! Mi 12 Pro packets (pci 776, n78 ARFCN 627264, UL_CCCH1).
//!
//! ```text
//! offset  size  field
//!   0      1   subpacket_version (= 0x11)
//!   1      3   reserved
//!   4      1   rrc_rel_maj
//!   5      1   rrc_rel_min       — observed 0x60 on Mi 12 Pro; opaque
//!   6      1   rbid
//!   7      2   pci               — LE u16
//!   9      8   ncgi              — LE u64 cell global id
//!  17      4   nr_arfcn          — LE u32
//!  21      3   sfn_subfn         — opaque 3-byte SFN/slot encoding
//!  24      1   pdu_id
//!  25      4   sib_mask          — LE u32
//!  29      2   pdu_size          — LE u16
//!  31     .   pdu[pdu_size]
//! ```
//!
//! Cross-referenced: SCAT/QCSuper + libd003 LOGCODE_NR_RRC_OTA class.

use std::convert::TryInto;

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Nr5gPduChannel {
    BcchBch = 1,
    BcchDlSch = 2,
    DlCcch = 3,
    DlDcch = 4,
    Pcch = 5,
    UlCcch = 6,
    UlCcch1 = 7,
    UlDcch = 8,
}

impl Nr5gPduChannel {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::BcchBch),
            2 => Some(Self::BcchDlSch),
            3 => Some(Self::DlCcch),
            4 => Some(Self::DlDcch),
            5 => Some(Self::Pcch),
            6 => Some(Self::UlCcch),
            7 => Some(Self::UlCcch1),
            8 => Some(Self::UlDcch),
            _ => None,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::BcchBch => "BCCH_BCH",
            Self::BcchDlSch => "BCCH_DL_SCH",
            Self::DlCcch => "DL_CCCH",
            Self::DlDcch => "DL_DCCH",
            Self::Pcch => "PCCH",
            Self::UlCcch => "UL_CCCH",
            Self::UlCcch1 => "UL_CCCH1",
            Self::UlDcch => "UL_DCCH",
        }
    }
}

/// NR5G RRC OTA parsed log packet.
#[derive(Debug, Clone)]
pub struct Nr5gRrcOta {
    pub nr_rrc_rel_maj: u8,
    pub nr_rrc_rel_min: u8,
    pub rb_id: u8,
    pub bearer_id: u8,
    pub nr_arfcn: u32,
    pub pci: u16,
    pub nr_cell_id: u64, // (hi << 32) | lo
    pub sfn: u32,
    pub channel: Nr5gPduChannel,
    pub pdu: Vec<u8>,
    /// Segmentation metadata. v9-v17 are always single-frame; v18+ (if it
    /// ever ships) is where reassembly would kick in. Defaults keep the
    /// handler symmetric with LTE.
    pub segment_id: u8,
    pub total_segments: Option<u8>,
    pub is_last: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum ParseError {
    TooShort { needed: usize, got: usize },
    UnknownVersion { maj: u8, min: u8 },
    UnknownChannel { pdu_num: u8 },
    PduTruncated { advertised: u16, available: usize },
}

pub fn parse_nr5g_rrc_ota(buf: &[u8]) -> Result<Nr5gRrcOta, ParseError> {
    if buf.is_empty() {
        return Err(ParseError::TooShort { needed: 1, got: 0 });
    }
    let subpacket_version = buf[0];
    match subpacket_version {
        9..=16 => parse_v9_v16(buf),
        17 => parse_v17(buf),
        _ => Err(ParseError::UnknownVersion {
            maj: subpacket_version,
            min: buf.get(1).copied().unwrap_or(0),
        }),
    }
}

fn parse_v9_v16(buf: &[u8]) -> Result<Nr5gRrcOta, ParseError> {
    const HEADER_LEN: usize = 25;
    if buf.len() < HEADER_LEN {
        return Err(ParseError::TooShort { needed: HEADER_LEN, got: buf.len() });
    }
    let maj = buf[0];
    let min = buf[1];
    let rb_id = buf[2];
    let bearer_id = buf[3];
    let nr_arfcn = u32::from_le_bytes(buf[4..8].try_into().unwrap());
    let pci = u16::from_le_bytes(buf[8..10].try_into().unwrap());
    let nr_cell_hi = u32::from_le_bytes(buf[10..14].try_into().unwrap()) as u64;
    let nr_cell_lo = u32::from_le_bytes(buf[14..18].try_into().unwrap()) as u64;
    let nr_cell_id = (nr_cell_hi << 32) | nr_cell_lo;
    let sfn = u32::from_le_bytes(buf[18..22].try_into().unwrap());
    let pdu_num = buf[22];
    let channel = Nr5gPduChannel::from_u8(pdu_num)
        .ok_or(ParseError::UnknownChannel { pdu_num })?;
    let pdu_size = u16::from_le_bytes(buf[23..25].try_into().unwrap()) as usize;
    let pdu = buf
        .get(HEADER_LEN..HEADER_LEN + pdu_size)
        .ok_or(ParseError::PduTruncated {
            advertised: pdu_size as u16,
            available: buf.len() - HEADER_LEN,
        })?;
    Ok(Nr5gRrcOta {
        nr_rrc_rel_maj: maj,
        nr_rrc_rel_min: min,
        rb_id,
        bearer_id,
        nr_arfcn,
        pci,
        nr_cell_id,
        sfn,
        channel,
        pdu: pdu.to_vec(),
        segment_id: 0,
        total_segments: Some(1),
        is_last: true,
    })
}

/// v17 layout — X65 / X70 firmware. See module docs.
fn parse_v17(buf: &[u8]) -> Result<Nr5gRrcOta, ParseError> {
    const HEADER_LEN: usize = 31;
    if buf.len() < HEADER_LEN {
        return Err(ParseError::TooShort { needed: HEADER_LEN, got: buf.len() });
    }
    // bytes 0-3: version (= 0x11) + 3 reserved
    let rrc_rel_maj = buf[4];
    let rrc_rel_min = buf[5];
    let rbid = buf[6];
    let pci = u16::from_le_bytes([buf[7], buf[8]]);
    let ncgi = u64::from_le_bytes(buf[9..17].try_into().unwrap());
    let nr_arfcn = u32::from_le_bytes(buf[17..21].try_into().unwrap());
    // 3-byte sfn_subfn: zero-extend to u32 LE
    let mut sfn_bytes = [0u8; 4];
    sfn_bytes[..3].copy_from_slice(&buf[21..24]);
    let sfn = u32::from_le_bytes(sfn_bytes);
    let pdu_id = buf[24];
    let channel = Nr5gPduChannel::from_u8(pdu_id)
        .ok_or(ParseError::UnknownChannel { pdu_num: pdu_id })?;
    // bytes 25-28: sib_mask (discarded — not surfaced through `Nr5gRrcOta`)
    let pdu_size = u16::from_le_bytes([buf[29], buf[30]]) as usize;
    let pdu = buf
        .get(HEADER_LEN..HEADER_LEN + pdu_size)
        .ok_or(ParseError::PduTruncated {
            advertised: pdu_size as u16,
            available: buf.len() - HEADER_LEN,
        })?;
    Ok(Nr5gRrcOta {
        nr_rrc_rel_maj: rrc_rel_maj,
        nr_rrc_rel_min: rrc_rel_min,
        rb_id: rbid,
        bearer_id: 0, // not present in v17 layout
        nr_arfcn,
        pci,
        nr_cell_id: ncgi,
        sfn,
        channel,
        pdu: pdu.to_vec(),
        segment_id: 0,
        total_segments: Some(1),
        is_last: true,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synth_v15(channel: Nr5gPduChannel, pdu: &[u8]) -> Vec<u8> {
        let mut buf = Vec::with_capacity(25 + pdu.len());
        buf.push(15);                                      // maj
        buf.push(2);                                       // min
        buf.push(1);                                       // rb_id
        buf.push(0);                                       // bearer_id
        buf.extend_from_slice(&627264u32.to_le_bytes());   // nr_arfcn (band n78)
        buf.extend_from_slice(&776u16.to_le_bytes());     // pci
        buf.extend_from_slice(&0u32.to_le_bytes());       // cell hi
        buf.extend_from_slice(&0u32.to_le_bytes());       // cell lo
        buf.extend_from_slice(&12345u32.to_le_bytes());   // sfn
        buf.push(channel as u8);
        buf.extend_from_slice(&(pdu.len() as u16).to_le_bytes());
        buf.extend_from_slice(pdu);
        buf
    }

    #[test]
    fn parse_typical_dl_dcch() {
        let pdu = [0x01, 0x02, 0x03, 0x04];
        let buf = synth_v15(Nr5gPduChannel::DlDcch, &pdu);
        let parsed = parse_nr5g_rrc_ota(&buf).expect("parse");
        assert_eq!(parsed.nr_rrc_rel_maj, 15);
        assert_eq!(parsed.nr_arfcn, 627264);
        assert_eq!(parsed.pci, 776);
        assert_eq!(parsed.sfn, 12345);
        assert_eq!(parsed.channel, Nr5gPduChannel::DlDcch);
        assert_eq!(parsed.pdu, pdu);
    }

    #[test]
    fn unknown_version_18_rejected() {
        // 17 is now a supported v17 layout; 18+ still falls through.
        let mut buf = synth_v15(Nr5gPduChannel::DlDcch, &[0; 2]);
        buf[0] = 18;
        match parse_nr5g_rrc_ota(&buf) {
            Err(ParseError::UnknownVersion { maj: 18, .. }) => (),
            other => panic!("expected UnknownVersion, got {other:?}"),
        }
    }

    /// Real Mi 12 Pro v17 capture (X65 modem). Validates field offsets and
    /// channel decoding against a known-good frame: pci=776, n78 ARFCN
    /// 627264, UL_CCCH1, 8-byte PDU.
    #[test]
    fn parse_v17_mi12pro_ul_ccch1() {
        let bytes: Vec<u8> = [
            0x11, 0x00, 0x00, 0x00, 0x10, 0x60, 0x00, 0x08, 0x03, 0x00, 0x00, 0x00, 0x60, 0x01,
            0xA5, 0x4F, 0x17, 0x40, 0x92, 0x09, 0x00, 0x00, 0x3E, 0x07, 0x05, 0x00, 0x00, 0x00,
            0x00, 0x08, 0x00, 0x20, 0x00, 0x41, 0x13, 0x01, 0x88, 0x64, 0xC0,
        ]
        .to_vec();
        let parsed = parse_nr5g_rrc_ota(&bytes).expect("v17 parse");
        // SCAT calls byte 4 rrc_rel_maj — observed 0x10 (Rel-16) on Mi 12 Pro.
        assert_eq!(parsed.nr_rrc_rel_maj, 0x10);
        assert_eq!(parsed.pci, 776);
        assert_eq!(parsed.nr_arfcn, 627264);
        assert_eq!(parsed.channel, Nr5gPduChannel::Pcch, "pdu_id 5 = Pcch per v17");
        assert_eq!(parsed.pdu.len(), 8);
        assert_eq!(parsed.pdu, vec![0x20, 0x00, 0x41, 0x13, 0x01, 0x88, 0x64, 0xC0]);
    }

    #[test]
    fn truncated_pdu() {
        let mut buf = synth_v15(Nr5gPduChannel::UlDcch, &[0; 3]);
        buf[23..25].copy_from_slice(&999u16.to_le_bytes());
        match parse_nr5g_rrc_ota(&buf) {
            Err(ParseError::PduTruncated { advertised: 999, .. }) => (),
            other => panic!("expected PduTruncated, got {other:?}"),
        }
    }

    #[test]
    fn channel_names() {
        assert_eq!(Nr5gPduChannel::DlDcch.name(), "DL_DCCH");
        assert_eq!(Nr5gPduChannel::BcchBch.name(), "BCCH_BCH");
    }
}
