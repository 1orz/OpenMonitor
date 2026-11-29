//! PCAP-classic file writer for `DiagLogRecord` streams.
//!
//! Wraps decoded RRC / NAS PDUs in GSMTAP v2 frames, then encapsulates each
//! frame in a synthetic IPv4 + UDP packet (dst port 4729) and emits a
//! libpcap classic capture file with `LINKTYPE_RAW`. Wireshark / SCAT /
//! QCSuper all open the resulting `.pcap` directly.
//!
//! Why IPv4/UDP and not a raw GSMTAP linktype: the "raw GSMTAP" link types
//! (217 / 218) are reserved in the tcpdump registry but most Wireshark
//! builds have no wiretap mapping for them, so they error out with
//! "network type 217 unknown or unsupported". Every Wireshark, by
//! contrast, dissects `LINKTYPE_RAW` (raw IP) and has the GSMTAP dissector
//! bound to `udp.port == 4729` — the same convention osmocom tools use.
//!
//! File layout:
//!
//! ```text
//! [u32 magic=0xa1b2c3d4] [u16 vmaj=2] [u16 vmin=4] [i32 thiszone=0]
//! [u32 sigfigs=0] [u32 snaplen=65535] [u32 linktype=LINKTYPE_RAW=101]
//! per-record:
//!   [u32 ts_sec] [u32 ts_usec] [u32 incl_len] [u32 orig_len] [bytes]
//! ```
//!
//! Each record body is `IPv4(20) + UDP(8) + GSMTAP frame`, where the GSMTAP
//! frame is:
//!
//! ```text
//! version(1) hdr_len(1, in 32-bit words) payload_type(1) ts_overhead(1)
//! arfcn(2 BE, high bit set for uplink) signal(1) snr(1) frame_nr(4 BE)
//! sub_type(1) antenna(1) subslot(1) reserved(1) | PDU bytes...
//! ```
//!
//! Payload-type / sub-type mapping mirrors the conventions used by SCAT
//! and QCSuper; Wireshark dissects them automatically. Only the subset of
//! channels we currently decode is covered — unknown variants fall back
//! to `Decoded::Raw` and are written as a baseband GSMTAP frame so the
//! capture file still contains everything that went past the bus.

use std::fs::{File, OpenOptions};
use std::io::{self, BufWriter, Write};
use std::path::PathBuf;

use crate::diag_log::{Decoded, DiagLogRecord, Direction};

pub mod controller;

pub use controller::{active_path, default_path, start, stop, CaptureError, CaptureSummary};

/// libpcap classic magic, microsecond timestamps, little-endian on disk.
const PCAP_MAGIC: u32 = 0xa1b2c3d4;
const PCAP_VERSION_MAJOR: u16 = 2;
const PCAP_VERSION_MINOR: u16 = 4;
/// `LINKTYPE_RAW` — each record begins with a raw IPv4/IPv6 header. The
/// version nibble (0x4_) tells Wireshark it's IPv4. Universally supported,
/// unlike the raw GSMTAP link types (217/218) which most Wireshark builds
/// reject with "network type unknown or unsupported".
const LINKTYPE_RAW: u32 = 101;
/// GSMTAP's well-known UDP port. Wireshark binds its GSMTAP dissector to
/// `udp.port == 4729`, so wrapping frames in UDP/4729 makes dissection
/// automatic on every build.
const GSMTAP_UDP_PORT: u16 = 4729;
/// Wireshark caps GSMTAP-over-UDP at 65535; we match that even though our
/// PDUs are far smaller, so downstream tools never reject the header.
const SNAPLEN: u32 = 65535;

const GSMTAP_VERSION: u8 = 0x02;
/// `hdr_len` is in 32-bit words; the v2 fixed header is 16 bytes = 4 words.
const GSMTAP_HDR_WORDS: u8 = 4;
const GSMTAP_HDR_LEN: usize = (GSMTAP_HDR_WORDS as usize) * 4;

// GSMTAP payload types we emit. Values match `osmocom/gsmtap.h`.
const GSMTAP_TYPE_UM: u8 = 0x01;
const GSMTAP_TYPE_LTE_RRC: u8 = 0x0d;
const GSMTAP_TYPE_LTE_NAS: u8 = 0x12;
const GSMTAP_TYPE_NR_RRC: u8 = 0x14;

// GSMTAP LTE_RRC sub-types — Wireshark's `lte-rrc.h` PDU type enum.
const GSMTAP_LTE_RRC_BCCH_BCH: u8 = 0;
const GSMTAP_LTE_RRC_BCCH_DL_SCH: u8 = 1;
const GSMTAP_LTE_RRC_DL_CCCH: u8 = 2;
const GSMTAP_LTE_RRC_DL_DCCH: u8 = 3;
const GSMTAP_LTE_RRC_PCCH: u8 = 4;
const GSMTAP_LTE_RRC_UL_CCCH: u8 = 5;
const GSMTAP_LTE_RRC_UL_DCCH: u8 = 6;

// GSMTAP NR_RRC sub-types — same enum order Wireshark expects.
const GSMTAP_NR_RRC_BCCH_BCH: u8 = 0;
const GSMTAP_NR_RRC_BCCH_DL_SCH: u8 = 1;
const GSMTAP_NR_RRC_DL_CCCH: u8 = 2;
const GSMTAP_NR_RRC_DL_DCCH: u8 = 3;
const GSMTAP_NR_RRC_PCCH: u8 = 4;
const GSMTAP_NR_RRC_UL_CCCH: u8 = 5;
const GSMTAP_NR_RRC_UL_DCCH: u8 = 6;

/// Classic-PCAP global header size; exposed for tests.
pub const PCAP_GLOBAL_HEADER_LEN: usize = 24;
/// Per-record header size; exposed for tests.
pub const PCAP_RECORD_HEADER_LEN: usize = 16;

/// Appends GSMTAP-wrapped DIAG records to a libpcap classic file.
///
/// Lifecycle: `create()` opens the file and writes the global header;
/// `write_record()` appends one frame per call; `close()` flushes and
/// returns the on-disk byte count plus record count.
pub struct PcapFileWriter {
    path: PathBuf,
    writer: BufWriter<File>,
    bytes_written: u64,
    records_written: u64,
}

impl PcapFileWriter {
    /// Open (creating parents as needed) and write the 24-byte global header.
    /// Truncates an existing file — captures are write-once.
    pub fn create(path: PathBuf) -> io::Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let file = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(&path)?;
        let mut writer = BufWriter::new(file);
        let header = global_header();
        writer.write_all(&header)?;
        writer.flush()?;
        Ok(Self {
            path,
            writer,
            bytes_written: header.len() as u64,
            records_written: 0,
        })
    }

    /// Append one record. Records the daemon can't map to a known channel
    /// are written as `GSMTAP_TYPE_UM` with the raw DIAG payload so the
    /// `.pcap` still contains every frame the bus pushed.
    pub fn write_record(&mut self, record: &DiagLogRecord) -> io::Result<()> {
        let gsmtap = build_gsmtap_frame(record);
        let frame = wrap_ipv4_udp(&gsmtap);
        let (ts_sec, ts_usec) = split_timestamp_ms(record.received_at_ms);

        let mut hdr = [0u8; PCAP_RECORD_HEADER_LEN];
        hdr[0..4].copy_from_slice(&ts_sec.to_le_bytes());
        hdr[4..8].copy_from_slice(&ts_usec.to_le_bytes());
        let incl_len = frame.len() as u32;
        hdr[8..12].copy_from_slice(&incl_len.to_le_bytes());
        hdr[12..16].copy_from_slice(&incl_len.to_le_bytes());

        self.writer.write_all(&hdr)?;
        self.writer.write_all(&frame)?;
        self.bytes_written += (hdr.len() + frame.len()) as u64;
        self.records_written += 1;
        Ok(())
    }

    pub fn path(&self) -> &PathBuf {
        &self.path
    }

    pub fn records(&self) -> u64 {
        self.records_written
    }

    pub fn bytes(&self) -> u64 {
        self.bytes_written
    }

    /// Flush and consume. Returns `(path, bytes_written, records_written)`
    /// so the IPC layer can report a useful payload back to the App.
    pub fn close(mut self) -> io::Result<(PathBuf, u64, u64)> {
        self.writer.flush()?;
        Ok((self.path, self.bytes_written, self.records_written))
    }
}

fn global_header() -> [u8; PCAP_GLOBAL_HEADER_LEN] {
    let mut out = [0u8; PCAP_GLOBAL_HEADER_LEN];
    out[0..4].copy_from_slice(&PCAP_MAGIC.to_le_bytes());
    out[4..6].copy_from_slice(&PCAP_VERSION_MAJOR.to_le_bytes());
    out[6..8].copy_from_slice(&PCAP_VERSION_MINOR.to_le_bytes());
    out[8..12].copy_from_slice(&0i32.to_le_bytes());      // thiszone (UTC)
    out[12..16].copy_from_slice(&0u32.to_le_bytes());     // sigfigs
    out[16..20].copy_from_slice(&SNAPLEN.to_le_bytes());
    out[20..24].copy_from_slice(&LINKTYPE_RAW.to_le_bytes());
    out
}

/// One's-complement checksum over a byte slice (RFC 1071), used for the
/// IPv4 header. Operates on 16-bit big-endian words; a trailing odd byte is
/// padded with zero.
fn ones_complement_sum(bytes: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut i = 0;
    while i + 1 < bytes.len() {
        sum += u16::from_be_bytes([bytes[i], bytes[i + 1]]) as u32;
        i += 2;
    }
    if i < bytes.len() {
        sum += (bytes[i] as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

/// Encapsulate a GSMTAP frame in a synthetic IPv4 + UDP packet (loopback
/// addresses, src/dst port 4729). The IPv4 header checksum is computed; the
/// UDP checksum is left 0, which is legal over IPv4 and tells Wireshark to
/// skip UDP-checksum validation.
fn wrap_ipv4_udp(gsmtap: &[u8]) -> Vec<u8> {
    let udp_len = 8 + gsmtap.len();
    let total_len = 20 + udp_len;
    let mut out = Vec::with_capacity(total_len);

    // ---- IPv4 header (20 bytes, no options) ----
    out.push(0x45); // version 4, IHL 5 (20 bytes)
    out.push(0x00); // DSCP / ECN
    out.extend_from_slice(&(total_len as u16).to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes()); // identification
    out.extend_from_slice(&0u16.to_be_bytes()); // flags + fragment offset
    out.push(64); // TTL
    out.push(17); // protocol = UDP
    out.extend_from_slice(&0u16.to_be_bytes()); // checksum placeholder
    out.extend_from_slice(&[127, 0, 0, 1]); // src 127.0.0.1
    out.extend_from_slice(&[127, 0, 0, 1]); // dst 127.0.0.1
    let ip_csum = ones_complement_sum(&out[0..20]);
    out[10..12].copy_from_slice(&ip_csum.to_be_bytes());

    // ---- UDP header (8 bytes) ----
    out.extend_from_slice(&GSMTAP_UDP_PORT.to_be_bytes()); // src port
    out.extend_from_slice(&GSMTAP_UDP_PORT.to_be_bytes()); // dst port
    out.extend_from_slice(&(udp_len as u16).to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes()); // checksum 0 = not computed

    out.extend_from_slice(gsmtap);
    out
}

fn split_timestamp_ms(ms: i64) -> (u32, u32) {
    if ms <= 0 {
        return (0, 0);
    }
    let secs = (ms / 1000) as u32;
    let usecs = ((ms % 1000) as u32) * 1000;
    (secs, usecs)
}

/// Hex characters separated by anything other than `0-9a-fA-F` are skipped,
/// matching the `hex()` helper format ("AA BB CC"). Anything malformed is
/// dropped silently — the worst-case is an empty PDU, which still produces
/// a valid GSMTAP header.
fn parse_pdu_hex(s: &str) -> Vec<u8> {
    let cleaned: String = s.chars().filter(|c| c.is_ascii_hexdigit()).collect();
    cleaned
        .as_bytes()
        .chunks(2)
        .filter_map(|c| {
            if c.len() == 2 {
                let hi = (c[0] as char).to_digit(16)?;
                let lo = (c[1] as char).to_digit(16)?;
                Some(((hi << 4) | lo) as u8)
            } else {
                None
            }
        })
        .collect()
}

#[derive(Debug, Clone, Copy)]
struct GsmtapMeta {
    payload_type: u8,
    sub_type: u8,
    /// True when the frame represents an uplink direction. GSMTAP signals
    /// uplink by setting the high bit of `arfcn`.
    uplink: bool,
    arfcn_low: u16,
    frame_nr: u32,
}

impl GsmtapMeta {
    fn raw_fallback() -> Self {
        Self {
            payload_type: GSMTAP_TYPE_UM,
            sub_type: 0,
            uplink: false,
            arfcn_low: 0,
            frame_nr: 0,
        }
    }
}

fn lte_rrc_subtype(channel: &str) -> (u8, bool) {
    match channel {
        "BCCH_BCH" => (GSMTAP_LTE_RRC_BCCH_BCH, false),
        "BCCH_DL_SCH" => (GSMTAP_LTE_RRC_BCCH_DL_SCH, false),
        "DL_CCCH" => (GSMTAP_LTE_RRC_DL_CCCH, false),
        "DL_DCCH" => (GSMTAP_LTE_RRC_DL_DCCH, false),
        "PCCH" => (GSMTAP_LTE_RRC_PCCH, false),
        "UL_CCCH" => (GSMTAP_LTE_RRC_UL_CCCH, true),
        "UL_DCCH" => (GSMTAP_LTE_RRC_UL_DCCH, true),
        _ => (GSMTAP_LTE_RRC_DL_DCCH, false),
    }
}

fn nr_rrc_subtype(channel: &str) -> (u8, bool) {
    match channel {
        "BCCH_BCH" => (GSMTAP_NR_RRC_BCCH_BCH, false),
        "BCCH_DL_SCH" => (GSMTAP_NR_RRC_BCCH_DL_SCH, false),
        "DL_CCCH" => (GSMTAP_NR_RRC_DL_CCCH, false),
        "DL_DCCH" => (GSMTAP_NR_RRC_DL_DCCH, false),
        "PCCH" => (GSMTAP_NR_RRC_PCCH, false),
        "UL_CCCH" | "UL_CCCH1" => (GSMTAP_NR_RRC_UL_CCCH, true),
        "UL_DCCH" => (GSMTAP_NR_RRC_UL_DCCH, true),
        _ => (GSMTAP_NR_RRC_DL_DCCH, false),
    }
}

fn is_uplink(dir: &Direction) -> bool {
    matches!(dir, Direction::Uplink)
}

/// Map a `DiagLogRecord` to (GSMTAP metadata, PDU bytes). The PDU is
/// extracted from the structured `Decoded` payload where available;
/// records without a known decode fall back to the raw DIAG payload.
fn classify(record: &DiagLogRecord) -> (GsmtapMeta, Vec<u8>) {
    match &record.decoded {
        Some(Decoded::LteRrcOta { channel, earfcn, sfn, pdu_hex, .. }) => {
            let (sub_type, uplink) = lte_rrc_subtype(channel);
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_RRC,
                    sub_type,
                    uplink,
                    // GSMTAP `arfcn_low` is u16 (14-bit field + 2 PCS/uplink
                    // flags) so we have to narrow. LTE earfcn maxes out at
                    // ~70646 across all bands, which already exceeds u16 —
                    // for now we accept the truncation; CBRS / SDL bands
                    // would need a wider GSMTAP encoding (v3).
                    arfcn_low: (*earfcn) as u16,
                    frame_nr: *sfn,
                },
                parse_pdu_hex(pdu_hex),
            )
        }
        Some(Decoded::Nr5gRrcOta { channel, nr_arfcn, sfn, pdu_hex, .. }) => {
            let (sub_type, uplink) = nr_rrc_subtype(channel);
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_NR_RRC,
                    sub_type,
                    uplink,
                    // NR ARFCNs exceed u16 — we keep the low bits in the
                    // GSMTAP arfcn field for dissector hints and rely on
                    // Wireshark's NR-RRC dissector to ignore it.
                    arfcn_low: (*nr_arfcn & 0x7FFF) as u16,
                    frame_nr: *sfn,
                },
                parse_pdu_hex(pdu_hex),
            )
        }
        Some(Decoded::LteEmmPlain { direction, ie_bytes_hex, msg_type, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 0,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                prefix_msg_type(*msg_type, ie_bytes_hex),
            )
        }
        Some(Decoded::LteEsmPlain { direction, ie_bytes_hex, msg_type, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 1,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                prefix_msg_type(*msg_type, ie_bytes_hex),
            )
        }
        Some(Decoded::Nr5gmmPlain { direction, ie_bytes_hex, msg_type, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 2,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                prefix_msg_type(*msg_type, ie_bytes_hex),
            )
        }
        Some(Decoded::Nr5gsmPlain { direction, ie_bytes_hex, msg_type, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 3,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                prefix_msg_type(*msg_type, ie_bytes_hex),
            )
        }
        Some(Decoded::ImsSip { text, .. }) => {
            (GsmtapMeta::raw_fallback(), text.as_bytes().to_vec())
        }
        Some(Decoded::Sms { direction, pdu_hex, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 0,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                parse_pdu_hex(pdu_hex),
            )
        }
        Some(Decoded::DtapCc { direction, ie_bytes_hex, msg_type, .. }) => {
            (
                GsmtapMeta {
                    payload_type: GSMTAP_TYPE_LTE_NAS,
                    sub_type: 4,
                    uplink: is_uplink(direction),
                    arfcn_low: 0,
                    frame_nr: 0,
                },
                prefix_msg_type(*msg_type, ie_bytes_hex),
            )
        }
        Some(Decoded::Raw { .. }) | None => {
            (GsmtapMeta::raw_fallback(), record.payload.clone())
        }
    }
}

/// NAS handlers expose `ie_bytes_hex` (the body after the protocol
/// discriminator + msg_type), but Wireshark expects the cleartext NAS PDU
/// starting at the security_header / extended_protocol_discriminator byte.
/// We can't reconstruct the byte we discarded losslessly, so we prepend a
/// minimal "plain-text NAS" header (sec_hdr=0, protocol=EMM) plus the raw
/// msg_type so the dissector at least lines up on the type field.
fn prefix_msg_type(msg_type: u8, ie_hex: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(2 + ie_hex.len() / 2);
    // Plain EMM/5GMM header byte — Wireshark accepts 0x07 / 0x7E here and
    // dissects ESM/5GSM under the same prefix because the diag log code
    // already disambiguates which sub-type we sent.
    out.push(0x07);
    out.push(msg_type);
    out.extend_from_slice(&parse_pdu_hex(ie_hex));
    out
}

fn build_gsmtap_frame(record: &DiagLogRecord) -> Vec<u8> {
    let (meta, pdu) = classify(record);
    let mut out = Vec::with_capacity(GSMTAP_HDR_LEN + pdu.len());
    out.push(GSMTAP_VERSION);
    out.push(GSMTAP_HDR_WORDS);
    out.push(meta.payload_type);
    out.push(0);                            // ts_overhead
    let arfcn = if meta.uplink {
        meta.arfcn_low | 0x4000
    } else {
        meta.arfcn_low
    };
    out.extend_from_slice(&arfcn.to_be_bytes());
    out.push(0);                            // signal_dbm
    out.push(0);                            // snr_db
    out.extend_from_slice(&meta.frame_nr.to_be_bytes());
    out.push(meta.sub_type);
    out.push(0);                            // antenna_nr
    out.push(0);                            // sub_slot
    out.push(0);                            // reserved
    debug_assert_eq!(out.len(), GSMTAP_HDR_LEN);
    out.extend_from_slice(&pdu);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::{Decoded, DiagLogRecord, DiagSource, Direction};
    use std::fs;
    use tempfile::TempDir;

    fn lte_rrc_record(channel: &str, pdu_hex: &str) -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0C0,
            log_code_name: "LTE_RRC_OTA".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_000_000,
            payload: vec![],
            decoded: Some(Decoded::LteRrcOta {
                channel: channel.into(),
                earfcn: 1300,
                pci: 453,
                sfn: 0x1234_5678,
                rrc_rel_maj: 15,
                rrc_rel_min: 2,
                pdu_hex: pdu_hex.into(),
                ies: vec![],
                encrypted: false,
            }),
        }
    }

    fn lte_nas_record(direction: Direction, msg_type: u8, ie_hex: &str) -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0EC,
            log_code_name: "LTE_NAS_EMM_PLAIN_IN".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_000_500,
            payload: vec![],
            decoded: Some(Decoded::LteEmmPlain {
                direction,
                msg_type,
                msg_name: "Attach request".into(),
                ie_bytes_hex: ie_hex.into(),
                ies: vec![],
            }),
        }
    }

    fn raw_record(payload: Vec<u8>) -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xBEEF,
            log_code_name: "LOG_BEEF".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_001_000,
            payload,
            decoded: Some(Decoded::Raw { description: "unknown".into() }),
        }
    }

    fn read_u32_le(buf: &[u8], offset: usize) -> u32 {
        u32::from_le_bytes(buf[offset..offset + 4].try_into().unwrap())
    }

    fn read_u16_le(buf: &[u8], offset: usize) -> u16 {
        u16::from_le_bytes(buf[offset..offset + 2].try_into().unwrap())
    }

    /// IPv4(20) + UDP(8) prefix that now sits in front of every GSMTAP frame.
    const IP_UDP_HDR: usize = 28;

    #[test]
    fn classic_pcap_global_header_has_correct_magic_and_dlt() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("openmonitor-1.pcap");
        let writer = PcapFileWriter::create(path.clone()).unwrap();
        let _ = writer.close().unwrap();

        let bytes = fs::read(&path).unwrap();
        assert_eq!(bytes.len(), PCAP_GLOBAL_HEADER_LEN);
        assert_eq!(read_u32_le(&bytes, 0), PCAP_MAGIC);
        assert_eq!(read_u16_le(&bytes, 4), PCAP_VERSION_MAJOR);
        assert_eq!(read_u16_le(&bytes, 6), PCAP_VERSION_MINOR);
        assert_eq!(read_u32_le(&bytes, 16), SNAPLEN);
        assert_eq!(read_u32_le(&bytes, 20), LINKTYPE_RAW);
    }

    #[test]
    fn record_wrapped_in_ipv4_udp_to_gsmtap_port() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("ipudp.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&lte_rrc_record("DL_DCCH", "20 12")).unwrap();
        let _ = w.close().unwrap();

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN..];
        // IPv4: version 4 / IHL 5, protocol UDP (17).
        assert_eq!(frame[0], 0x45);
        assert_eq!(frame[9], 17);
        // IPv4 header checksum must verify (sum of header words == 0xFFFF).
        assert_eq!(super::ones_complement_sum(&frame[0..20]), 0);
        // UDP dst port == 4729 (GSMTAP).
        let dst_port = u16::from_be_bytes([frame[22], frame[23]]);
        assert_eq!(dst_port, GSMTAP_UDP_PORT);
        // GSMTAP frame begins right after the 28-byte IP/UDP prefix.
        assert_eq!(frame[IP_UDP_HDR], GSMTAP_VERSION);
    }

    #[test]
    fn gsmtap_header_for_lte_rrc_dl_dcch() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("lte.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&lte_rrc_record("DL_DCCH", "20 12 34 56")).unwrap();
        let (_, bytes, recs) = w.close().unwrap();
        assert_eq!(recs, 1);
        assert!(bytes > (PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN) as u64);

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN + IP_UDP_HDR..];
        assert_eq!(frame[0], GSMTAP_VERSION);
        assert_eq!(frame[1], GSMTAP_HDR_WORDS);
        assert_eq!(frame[2], GSMTAP_TYPE_LTE_RRC);
        // DL has no uplink flag → arfcn high bit clear.
        let arfcn = u16::from_be_bytes([frame[4], frame[5]]);
        assert_eq!(arfcn & 0x4000, 0, "DL should not have uplink flag");
        assert_eq!(arfcn & 0x3FFF, 1300, "earfcn=1300 preserved");
        // sub_type at offset 12 = DL_DCCH = 3
        assert_eq!(frame[12], GSMTAP_LTE_RRC_DL_DCCH);
        // PDU follows the 16-byte header.
        assert_eq!(&frame[GSMTAP_HDR_LEN..], &[0x20, 0x12, 0x34, 0x56]);
        // Frame number is BE-encoded sfn.
        let frame_nr = u32::from_be_bytes(frame[8..12].try_into().unwrap());
        assert_eq!(frame_nr, 0x1234_5678);
    }

    #[test]
    fn gsmtap_header_for_lte_rrc_uplink_flags_arfcn() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("ul.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&lte_rrc_record("UL_DCCH", "AA BB")).unwrap();
        let _ = w.close().unwrap();

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN + IP_UDP_HDR..];
        let arfcn = u16::from_be_bytes([frame[4], frame[5]]);
        assert_eq!(arfcn & 0x4000, 0x4000, "UL must set uplink flag");
        assert_eq!(frame[12], GSMTAP_LTE_RRC_UL_DCCH);
    }

    #[test]
    fn gsmtap_header_for_lte_nas() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("nas.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&lte_nas_record(Direction::Uplink, 0x41, "27 0B 0C"))
            .unwrap();
        let _ = w.close().unwrap();

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN + IP_UDP_HDR..];
        assert_eq!(frame[2], GSMTAP_TYPE_LTE_NAS);
        let arfcn = u16::from_be_bytes([frame[4], frame[5]]);
        assert_eq!(arfcn & 0x4000, 0x4000, "uplink direction → uplink flag");
        // Body: [0x07 sec_hdr] [msg_type] [ie bytes...]
        let body = &frame[GSMTAP_HDR_LEN..];
        assert_eq!(body[0], 0x07);
        assert_eq!(body[1], 0x41);
        assert_eq!(&body[2..], &[0x27, 0x0B, 0x0C]);
    }

    #[test]
    fn multiple_records_no_tearing() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("multi.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&lte_rrc_record("DL_DCCH", "01 02")).unwrap();
        w.write_record(&lte_nas_record(Direction::Downlink, 0x42, "AA"))
            .unwrap();
        w.write_record(&raw_record(vec![0xDE, 0xAD, 0xBE, 0xEF])).unwrap();
        let (_, _, recs) = w.close().unwrap();
        assert_eq!(recs, 3);

        let blob = fs::read(&path).unwrap();
        // Walk the file from the global header and confirm we hit exactly
        // three records and end at EOF.
        let mut cursor = PCAP_GLOBAL_HEADER_LEN;
        let mut counted = 0u32;
        while cursor < blob.len() {
            assert!(
                cursor + PCAP_RECORD_HEADER_LEN <= blob.len(),
                "record header truncated"
            );
            let incl = read_u32_le(&blob, cursor + 8) as usize;
            let orig = read_u32_le(&blob, cursor + 12) as usize;
            assert_eq!(incl, orig, "incl/orig length disagree at record {counted}");
            cursor += PCAP_RECORD_HEADER_LEN;
            assert!(
                cursor + incl <= blob.len(),
                "record body extends past EOF at record {counted}"
            );
            // Each record body now starts with the synthetic IPv4 header
            // (version 4 / IHL 5 = 0x45); the GSMTAP version byte sits right
            // after the 28-byte IP/UDP prefix.
            assert_eq!(blob[cursor], 0x45);
            assert_eq!(blob[cursor + IP_UDP_HDR], GSMTAP_VERSION);
            cursor += incl;
            counted += 1;
        }
        assert_eq!(counted, 3);
        assert_eq!(cursor, blob.len(), "cursor must land exactly at EOF");
    }

    #[test]
    fn raw_record_falls_back_to_gsmtap_um() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("raw.pcap");
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&raw_record(vec![0x11, 0x22, 0x33])).unwrap();
        let _ = w.close().unwrap();

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN + IP_UDP_HDR..];
        assert_eq!(frame[2], GSMTAP_TYPE_UM);
        assert_eq!(&frame[GSMTAP_HDR_LEN..], &[0x11, 0x22, 0x33]);
    }

    #[test]
    fn timestamp_split_microseconds() {
        assert_eq!(split_timestamp_ms(1_700_000_000_500), (1_700_000_000, 500_000));
        assert_eq!(split_timestamp_ms(0), (0, 0));
        assert_eq!(split_timestamp_ms(-5), (0, 0));
    }

    #[test]
    fn parse_pdu_hex_tolerates_whitespace_and_garbage() {
        assert_eq!(parse_pdu_hex("AA BB CC"), vec![0xAA, 0xBB, 0xCC]);
        assert_eq!(parse_pdu_hex("aa-bb-cc"), vec![0xAA, 0xBB, 0xCC]);
        assert_eq!(parse_pdu_hex(""), Vec::<u8>::new());
        // Odd length: last nibble is dropped.
        assert_eq!(parse_pdu_hex("ABC"), vec![0xAB]);
    }

    #[test]
    fn nr_rrc_record_emits_nr_type() {
        let tmp = TempDir::new().unwrap();
        let path = tmp.path().join("nr.pcap");
        let rec = DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB821,
            log_code_name: "NR5G_RRC_OTA".into(),
            qclock_raw: 0,
            received_at_ms: 1_700_000_002_000,
            payload: vec![],
            decoded: Some(Decoded::Nr5gRrcOta {
                channel: "DL_DCCH".into(),
                nr_arfcn: 627264,
                pci: 776,
                sfn: 42,
                nr_cell_id: 0,
                rrc_rel_maj: 17,
                rrc_rel_min: 1,
                pdu_hex: "1C 8E 7F".into(),
                ies: vec![],
                encrypted: false,
            }),
        };
        let mut w = PcapFileWriter::create(path.clone()).unwrap();
        w.write_record(&rec).unwrap();
        let _ = w.close().unwrap();

        let blob = fs::read(&path).unwrap();
        let frame = &blob[PCAP_GLOBAL_HEADER_LEN + PCAP_RECORD_HEADER_LEN + IP_UDP_HDR..];
        assert_eq!(frame[2], GSMTAP_TYPE_NR_RRC);
        assert_eq!(frame[12], GSMTAP_NR_RRC_DL_DCCH);
        assert_eq!(&frame[GSMTAP_HDR_LEN..], &[0x1C, 0x8E, 0x7F]);
    }
}
