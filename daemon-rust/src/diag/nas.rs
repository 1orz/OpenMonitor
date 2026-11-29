//! NAS (Network Access Service, QMI 0x03) message constants and
//! response decoders.
//!
//! This module owns the wire-level decoding only; the JSON projection
//! that the App eventually consumes is built by the daemon's snapshot
//! layer at a higher level.

use crate::diag::tlv::{find, read_result, QmiResult, TlvError, ValueReader};

// ── Message ids ─────────────────────────────────────────────────────────

/// Phase 2A: legacy single-radio signal. Kept as a fallback only.
pub const MSG_GET_SIGNAL_STRENGTH: u16 = 0x0020;

/// Serving system (RAT / PLMN / roaming) — legacy fallback for sys_info.
pub const MSG_GET_SERVING_SYSTEM: u16 = 0x0024;

/// Home network (mcc/mnc/operator). Read once at startup.
pub const MSG_GET_HOME_NETWORK: u16 = 0x0025;

/// RF band info per radio interface.
pub const MSG_GET_RF_BAND_INFO: u16 = 0x0031;

/// Operator name (PNN/OPL/SPN). Read once at startup.
pub const MSG_GET_OPERATOR_NAME: u16 = 0x0039;

/// Cell location info — serving + neighboring cells.
pub const MSG_GET_CELL_LOCATION_INFO: u16 = 0x0043;

/// System info — covers LTE / NR5G service domain + EN-DC.
pub const MSG_GET_SYS_INFO: u16 = 0x004D;

/// Phase 2A primary: per-RAT signal strength with NR5G.
pub const MSG_GET_SIGNAL_INFO: u16 = 0x004F;

/// Tx/Rx info — per-chain RSRP, MIMO diagnostic.
pub const MSG_GET_TX_RX_INFO: u16 = 0x005A;

/// LTE CPHY CA info — PCell + SCell list.
pub const MSG_GET_LTE_CPHY_CA_INFO: u16 = 0x005C;

/// Subscribe to event reports (threshold-style). Phase 2B.
pub const MSG_SET_EVENT_REPORT: u16 = 0x0002;

/// Subscribe to indication streams. Phase 2B.
pub const MSG_INDICATION_REGISTER: u16 = 0x0003;

/// `NAS_GET_SUB_BAND_INFO` etc. — kept TBD.

/// Indication: signal info push (TLV layout matches GET_SIGNAL_INFO).
pub const MSG_IND_SIG_INFO: u16 = 0x0051;

/// `NAS_GET_TX_RX_INFO` — needed if calls go through this module.
/// (We export this constant from `qmi-fields-v3.md` §2.1.10 for
/// downstream session methods — value matches what we already have.)

/// Indication: serving system change.
pub const MSG_IND_SERVING_SYSTEM: u16 = 0x0024;

/// Indication: system info change (NSA EN-DC etc).
pub const MSG_IND_SYS_INFO: u16 = 0x004E;

/// Indication: RF band change.
pub const MSG_IND_RF_BAND_INFO: u16 = 0x0066;

/// Indication: NITZ network time.
pub const MSG_IND_NETWORK_TIME: u16 = 0x002C;

// ── Signal Info (msg 0x004F) ───────────────────────────────────────────

/// LTE signal sub-record (TLV 0x14).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LteSignal {
    /// RSSI in dBm (signed; modem reports negative numbers as raw i8).
    pub rssi_dbm: i8,
    /// RSRQ in dB (signed).
    pub rsrq_db: i8,
    /// RSRP in dBm; full int16 because RSRP can reach −140 dBm.
    pub rsrp_dbm: i16,
    /// SNR in 0.1 dB units (raw int16; divide by 10 for dB).
    pub snr_0p1db: i16,
}

/// NR5G signal sub-record (TLV 0x17).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Nr5gSignal {
    /// SS-RSRP in dBm.
    pub rsrp_dbm: i16,
    /// SS-SINR in 0.1 dB units.
    pub snr_0p1db: i16,
}

/// NR5G extended signal info (TLV 0x18) — present on newer modems.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Nr5gSignalExt {
    /// SS-RSRQ in 0.5 dB units (negative scale; raw int16).
    pub rsrq_0p5db: i16,
}

/// GSM signal sub-record (TLV 0x12).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GsmSignal {
    pub rssi_dbm: i8,
}

/// WCDMA signal sub-record (TLV 0x13).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WcdmaSignal {
    pub rssi_dbm: i8,
    /// Ec/Io in 0.5 dB units, negative scale.
    pub ecio_0p5db_neg: i16,
}

/// Decoded `NAS_GET_SIGNAL_INFO` response.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SignalInfo {
    pub result: Option<QmiResult>,
    pub lte: Option<LteSignal>,
    pub nr5g: Option<Nr5gSignal>,
    pub nr5g_ext: Option<Nr5gSignalExt>,
    pub gsm: Option<GsmSignal>,
    pub wcdma: Option<WcdmaSignal>,
}

impl SignalInfo {
    /// Decode the response body. Missing TLVs are simply left `None`;
    /// genuinely malformed TLVs (truncated) propagate as
    /// [`TlvError::Truncated`]. The `result` field always reflects the
    /// modem's RESULT_TLV regardless of which optional TLVs decoded.
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };

        if let Some(v) = find(body, 0x12) {
            let mut r = ValueReader::new(v);
            out.gsm = Some(GsmSignal {
                rssi_dbm: r.i8()?,
            });
        }
        if let Some(v) = find(body, 0x13) {
            let mut r = ValueReader::new(v);
            out.wcdma = Some(WcdmaSignal {
                rssi_dbm: r.i8()?,
                ecio_0p5db_neg: r.i16_le()?,
            });
        }
        if let Some(v) = find(body, 0x14) {
            let mut r = ValueReader::new(v);
            out.lte = Some(LteSignal {
                rssi_dbm: r.i8()?,
                rsrq_db: r.i8()?,
                rsrp_dbm: r.i16_le()?,
                snr_0p1db: r.i16_le()?,
            });
        }
        if let Some(v) = find(body, 0x17) {
            let mut r = ValueReader::new(v);
            let rsrp = r.i16_le()?;
            let snr = r.i16_le()?;
            // i16::MIN is the QMI "no measurement" sentinel — emitted
            // when the modem isn't camped on NR5G but still answers the
            // TLV. Suppress the whole sub-record so the App doesn't
            // render -32768 dBm / -3276.8 dB.
            if !is_i16_sentinel(rsrp) && !is_i16_sentinel(snr) {
                out.nr5g = Some(Nr5gSignal {
                    rsrp_dbm: rsrp,
                    snr_0p1db: snr,
                });
            }
        }
        if let Some(v) = find(body, 0x18) {
            let mut r = ValueReader::new(v);
            let rsrq = r.i16_le()?;
            if !is_i16_sentinel(rsrq) {
                out.nr5g_ext = Some(Nr5gSignalExt { rsrq_0p5db: rsrq });
            }
        }

        Ok(out)
    }
}

/// QMI's "no measurement available" marker for signed-16 metric TLVs.
/// `i16::MIN` is the canonical sentinel; some firmware also emits
/// `0x7FFF` (i16::MAX) for "saturated / out of range".
fn is_i16_sentinel(v: i16) -> bool {
    v == i16::MIN || v == i16::MAX
}

// ── Signal Strength legacy (msg 0x0020) ────────────────────────────────

/// Legacy single-RAT signal payload from `NAS_GET_SIGNAL_STRENGTH`. We
/// keep this only because every modem speaks it, and it serves as an
/// "is the wire path alive" smoke test (see `examples/diag_probe.rs`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LegacySignalStrength {
    pub strength_dbm: i8,
    /// Radio interface code: `0=NoSrv 1=CDMA1X 2=EVDO 3=AMPS 4=GSM
    /// 5=UMTS 8=LTE 9=TDS`. We don't enum-decode this — the caller can
    /// switch on the raw byte.
    pub radio_if: u8,
}

impl LegacySignalStrength {
    pub fn parse(body: &[u8]) -> Result<Option<Self>, TlvError> {
        let v = match find(body, 0x01) {
            Some(v) => v,
            None => return Ok(None),
        };
        let mut r = ValueReader::new(v);
        Ok(Some(Self {
            strength_dbm: r.i8()?,
            radio_if: r.u8()?,
        }))
    }
}

// ── System Info (msg 0x004D) ────────────────────────────────────────────

/// Decoded `NAS_GET_SYS_INFO` response. The QMI TLV layout per service
/// domain is huge; we currently extract only the high-signal fields
/// (`nr5g_srv_status`, `endc_value`, plus serving PLMN string when
/// the modem populates TLV 0x5F). Everything else is preserved as raw
/// TLV bytes via the [`raw`] map for forward compatibility.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SysInfo {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// `0=NoSrv 1=Limited 2=Available 3=LimitedRegional 4=PowerSave`.
    pub lte_srv_status: Option<u8>,
    pub nr5g_srv_status: Option<u8>,
    /// Raw u32 from TLV 0x4C — bit-encoded:
    /// `bit0=endc_available, bit1=dcnr_restricted, ...`. On 8 Elite
    /// captured value `3` (= bits 0|1) means EN-DC available + dcnr
    /// restricted (i.e. the device is on NR5G SA, not NSA).
    pub endc_value: Option<u32>,
    /// Serving PLMN string ("46001" = China Unicom) from TLV 0x5F when
    /// present. Length-prefixed by a single u8 (skipped here).
    pub serving_plmn: Option<String>,
}

impl SysInfo {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        // LTE Service Status — TLV 0x16: srv_status u8 + true_srv_status u8 + preferred_data_path u8
        if let Some(v) = find(body, 0x16) {
            if !v.is_empty() {
                out.lte_srv_status = Some(v[0]);
            }
        }
        // NR5G Service Status (SA) — TLV 0x4A: same shape
        if let Some(v) = find(body, 0x4A) {
            if !v.is_empty() {
                out.nr5g_srv_status = Some(v[0]);
            }
        }
        // EN-DC Configured — TLV 0x4C: u32 LE bit field
        if let Some(v) = find(body, 0x4C) {
            if v.len() >= 4 {
                out.endc_value =
                    Some(u32::from_le_bytes([v[0], v[1], v[2], v[3]]));
            }
        }
        // Serving PLMN — TLV 0x5F: u8 prefix + ASCII
        if let Some(v) = find(body, 0x5F) {
            if v.len() > 1 {
                let plmn = strip_ff(&v[1..]);
                if !plmn.is_empty() {
                    out.serving_plmn = Some(String::from_utf8_lossy(plmn).into_owned());
                }
            }
        }
        Ok(out)
    }

    /// Convenience: are we on NR5G SA?
    pub fn is_nr5g_sa(&self) -> bool {
        matches!(self.nr5g_srv_status, Some(s) if s == 2)
    }

    /// Is EN-DC NSA active? (bit 0 of `endc_value`, with bit 1
    /// `dcnr_restricted` clear meaning we're allowed to dual-connect).
    pub fn is_endc_nsa(&self) -> bool {
        matches!(self.endc_value, Some(v) if v & 0b1 != 0 && v & 0b10 == 0)
    }
}

// ── Cell Location Info (msg 0x0043) ────────────────────────────────────

/// Decoded `NAS_GET_CELL_LOCATION_INFO` — focuses on NR5G serving cell
/// and (when present) NR5G neighbor list. LTE intra/inter TLVs (0x13,
/// 0x14, 0x19, 0x1A) are not yet decoded — we'd need an LTE-active
/// device capture first.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CellLocationInfo {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// NR5G ARFCN from TLV 0x2E (u32 LE). On n78 this is ~620000-680000.
    pub nr5g_arfcn: Option<u32>,
    /// NR5G serving cell parsed from TLV 0x2F (22 B on 8 Elite).
    pub nr5g_serving: Option<Nr5gServingCell>,
    /// LTE serving cell parsed from TLV 0x13 (29 B on 12 Pro Snapdragon
    /// 8 Gen 1; first 10 bytes are stable LTE serving info, the rest
    /// holds vendor-extended neighbor data we don't decode yet).
    pub lte_serving: Option<LteServingCell>,
    /// Serving PLMN as ASCII from TLV 0x32 (e.g. "46001").
    pub serving_plmn_ascii: Option<String>,
}

/// NR5G serving cell — fields parsed from CELL_LOCATION_INFO TLV 0x2F.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Nr5gServingCell {
    /// 3-byte BCD-packed PLMN (b0=mcc[1]<<4|mcc[0], b1=mnc[2]<<4|mcc[2], b2=mnc[1]<<4|mnc[0]).
    pub plmn_bcd: [u8; 3],
    pub mcc: u16,
    pub mnc: u16,
    /// Tracking Area Code (3-byte LE).
    pub tac: u32,
    /// NR Cell Identity (8-byte LE; 36 bits valid in spec).
    pub nci: u64,
    /// Physical cell id (u16 LE).
    pub pci: u16,
    /// Reference Signal Received Power (i16 LE). Units may differ across
    /// vendors; on 8 Elite captured raw was -105 with no obvious scaling.
    pub rsrp_raw: i16,
    /// Reference Signal Received Quality (i16 LE).
    pub rsrq_raw: i16,
    /// Signal-to-Noise Ratio in 0.1 dB units (i16 LE).
    pub snr_0p1db: i16,
}

impl CellLocationInfo {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x2E) {
            if v.len() >= 4 {
                out.nr5g_arfcn =
                    Some(u32::from_le_bytes([v[0], v[1], v[2], v[3]]));
            }
        }
        if let Some(v) = find(body, 0x2F) {
            if v.len() >= 22 {
                let plmn_bcd = [v[0], v[1], v[2]];
                let (mcc, mnc) = decode_plmn_bcd(plmn_bcd);
                let tac = u32::from_le_bytes([v[3], v[4], v[5], 0]);
                let nci = u64::from_le_bytes([
                    v[6], v[7], v[8], v[9], v[10], v[11], v[12], v[13],
                ]);
                let pci = u16::from_le_bytes([v[14], v[15]]);
                let rsrp_raw = i16::from_le_bytes([v[16], v[17]]);
                let rsrq_raw = i16::from_le_bytes([v[18], v[19]]);
                let snr_0p1db = i16::from_le_bytes([v[20], v[21]]);
                out.nr5g_serving = Some(Nr5gServingCell {
                    plmn_bcd,
                    mcc,
                    mnc,
                    tac,
                    nci,
                    pci,
                    rsrp_raw,
                    rsrq_raw,
                    snr_0p1db,
                });
            }
        }
        if let Some(v) = find(body, 0x13) {
            out.lte_serving = LteServingCell::parse_tlv13(v);
        }
        if let Some(v) = find(body, 0x32) {
            let trimmed = strip_ff(v);
            if !trimmed.is_empty() {
                out.serving_plmn_ascii =
                    Some(String::from_utf8_lossy(trimmed).into_owned());
            }
        }
        Ok(out)
    }
}

// ── LTE CPHY CA Info (msg 0x005C) ──────────────────────────────────────

/// Skeleton — full PCell/SCell list parsing pending an LTE-active
/// device capture. Right now we expose the boolean "CA is configured"
/// signal (TLV 0x15 first byte indicates SCell count on 8 Elite when
/// active; zero in our SA capture).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LteCphyCaInfo {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// True when the modem reported any active SCell. Coarse but
    /// useful — a real PCell/SCell breakdown will arrive once we
    /// capture an LTE CA-active session.
    pub ca_active: bool,
}

impl LteCphyCaInfo {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x15) {
            // First byte is the SCell count on most vendors; non-zero
            // means CA is active.
            out.ca_active = v.first().is_some_and(|&b| b != 0);
        }
        Ok(out)
    }
}

// ── RF Band Info (msg 0x0031) ──────────────────────────────────────────

/// One row of the RF Band Info table. Vendor-extended on Snapdragon
/// X80: 7 bytes per entry instead of libqmi-glib's documented 5.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RfBandEntry {
    /// Standard radio interface code: `4=GSM 5=UMTS 6=LTE 9=NR5G`.
    /// Some OPlus firmware reports `0x0c` for NR5G; treat unknown
    /// values as opaque.
    pub radio_if: u8,
    pub active_band: u16,
    pub active_channel: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RfBandInfo {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// All entries, preferring the v2 layout (TLV 0x11) when present
    /// because it carries a 32-bit channel (NR5G ARFCN exceeds u16).
    pub entries: Vec<RfBandEntry>,
}

impl RfBandInfo {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        // Prefer v2 (TLV 0x11) — 7 B per entry: radio_if u8 + band u16 + channel u32.
        if let Some(v) = find(body, 0x11) {
            out.entries = parse_rf_band_v2(v);
        } else if let Some(v) = find(body, 0x01) {
            // Legacy TLV 0x01 — same shape on 8 Elite (vendor truncates).
            out.entries = parse_rf_band_v2(v);
        }
        Ok(out)
    }
}

fn parse_rf_band_v2(v: &[u8]) -> Vec<RfBandEntry> {
    if v.is_empty() {
        return Vec::new();
    }
    let count = v[0] as usize;
    let mut out = Vec::with_capacity(count);
    let mut pos = 1;
    while out.len() < count && pos + 7 <= v.len() {
        out.push(RfBandEntry {
            radio_if: v[pos],
            active_band: u16::from_le_bytes([v[pos + 1], v[pos + 2]]),
            active_channel: u32::from_le_bytes([
                v[pos + 3],
                v[pos + 4],
                v[pos + 5],
                v[pos + 6],
            ]),
        });
        pos += 7;
    }
    out
}

// ── Home Network (msg 0x0025) ──────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct HomeNetwork {
    pub result: Option<crate::diag::tlv::QmiResult>,
    pub mcc: Option<u16>,
    pub mnc: Option<u16>,
    pub description: Option<String>,
}

impl HomeNetwork {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            if v.len() >= 5 {
                out.mcc = Some(u16::from_le_bytes([v[0], v[1]]));
                out.mnc = Some(u16::from_le_bytes([v[2], v[3]]));
                let desc_len = v[4] as usize;
                if v.len() >= 5 + desc_len && desc_len > 0 {
                    out.description = Some(
                        String::from_utf8_lossy(&v[5..5 + desc_len]).into_owned(),
                    );
                }
            }
        }
        Ok(out)
    }
}

// ── Operator Name (msg 0x0039) ─────────────────────────────────────────

/// Decoded operator brand name. The vendor TLV 0x14 has a small
/// 4-byte header followed by two equal-length entries that look like
/// `len(u8) + utf16be_chars[len]` (PNN short + long name).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct OperatorName {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// First UTF-16BE name extracted (e.g. "中国联通").
    pub name: Option<String>,
}

impl OperatorName {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };

        // Format varies by vendor:
        //   8 Elite (NR5G):  TLV 0x14 with 4-byte header + UTF-16BE
        //                    (len-prefixed) — "中国联通".
        //   12 Pro (LTE):    TLV 0x10 with 2-byte header + 8-byte ASCII
        //                    "giffgaff" (the test SIM's brand).
        // Try TLV 0x10 first (more common on LTE), then fall back to 0x14.
        if let Some(v) = find(body, 0x10) {
            // Layout observed on 12 Pro: header(2B) + len(u8) + ASCII[len].
            if v.len() >= 3 {
                let len = v[2] as usize;
                if v.len() >= 3 + len && len > 0 {
                    let s =
                        String::from_utf8_lossy(strip_ff(&v[3..3 + len])).into_owned();
                    if !s.is_empty() {
                        out.name = Some(s);
                    }
                }
            }
        }
        if out.name.is_none() {
            if let Some(v) = find(body, 0x14) {
                // 8 Elite: 4-byte header, then len(u8) + utf16be chars.
                // The declared length is sometimes underspecified by
                // firmware, leaving an uninitialised PNN-long-name block
                // after the brand chars. Take the declared len, then
                // trim the resulting string at the first non-printable
                // character so "中国联通⤳ㄝㄞㄣ㎛阱" reduces to the
                // valid leading run "中国联通".
                if v.len() > 5 {
                    let len = v[4] as usize;
                    let bytes_avail = v.len().saturating_sub(5);
                    let bytes_needed = (len * 2).min(bytes_avail).min(64);
                    if bytes_needed >= 2 {
                        let chars: Vec<u16> = v[5..5 + bytes_needed]
                            .chunks_exact(2)
                            .map(|c| u16::from_be_bytes([c[0], c[1]]))
                            .collect();
                        if let Ok(s) = String::from_utf16(&chars) {
                            let trimmed: String = s
                                .chars()
                                .take_while(|c| is_likely_brand_char(*c))
                                .collect();
                            if !trimmed.is_empty() {
                                out.name = Some(trimmed);
                            }
                        }
                    }
                }
            }
        }
        Ok(out)
    }
}

/// Whether `c` plausibly belongs to an operator brand name (CJK / ASCII
/// printable / kana / Hangul). Used to trim the trailing junk that
/// follows the actual name in the vendor-extended PNN block.
fn is_likely_brand_char(c: char) -> bool {
    let cp = c as u32;
    (0x20..0x7F).contains(&cp)                  // ASCII printable
        || (0x4E00..=0x9FFF).contains(&cp)      // CJK Unified Ideographs
        || (0x3400..=0x4DBF).contains(&cp)      // CJK Extension A
        || (0x3040..=0x30FF).contains(&cp)      // Hiragana / Katakana
        || (0xAC00..=0xD7AF).contains(&cp)      // Hangul Syllables
        || (0xFF00..=0xFFEF).contains(&cp)      // Halfwidth / Fullwidth
}

// ── helpers ────────────────────────────────────────────────────────────

/// Strip trailing `0xFF` padding (standard 3GPP "no value" filler used
/// in PLMN ASCII strings).
fn strip_ff(v: &[u8]) -> &[u8] {
    let end = v.iter().rposition(|&b| b != 0xFF).map(|p| p + 1).unwrap_or(0);
    &v[..end]
}

// ── TX/RX Info (msg 0x005A) ────────────────────────────────────────────

/// One Rx chain — each TLV decodes to this structure (21 bytes wire).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RxChain {
    pub is_radio_tuned: bool,
    /// Receive power in 0.1 dBm units. Vendor sentinel `i32::MIN` means
    /// "N/A" — surface as `None`.
    pub rx_power_0p1dbm: Option<i32>,
    /// Ec/Io in 0.1 dB units (negative scale). `i32::MIN` = N/A.
    pub ecio_0p1db: Option<i32>,
    /// RSRP in 0.1 dBm units. `i32::MIN` = N/A.
    pub rsrp_0p1dbm: Option<i32>,
    /// Phase in tenths-of-degree. Diagnostic only.
    pub phase: Option<i32>,
    /// RSRQ in 0.1 dB units. `i32::MIN` = N/A.
    pub rsrq_0p1db: Option<i32>,
}

/// One Tx chain (5 bytes wire on 12 Pro).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TxInfo {
    pub is_in_traffic: bool,
    /// Tx power in 0.1 dBm units. Sentinel = N/A.
    pub tx_power_0p1dbm: Option<i32>,
}

/// Decoded `NAS_GET_TX_RX_INFO` response. Populated only for the
/// `radio_if` you requested (LTE / NR5G / GSM / WCDMA per request TLV).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct TxRxInfo {
    pub result: Option<crate::diag::tlv::QmiResult>,
    /// Primary Rx chain (TLV 0x10).
    pub rx0: Option<RxChain>,
    /// Diversity Rx chain (TLV 0x11).
    pub rx1: Option<RxChain>,
    /// Tx (TLV 0x12).
    pub tx: Option<TxInfo>,
    /// 4×4 MIMO additional chains (TLV 0x13 / 0x14) — populated on
    /// supporting modems / RAT. None on 12 Pro LTE.
    pub rx2: Option<RxChain>,
    pub rx3: Option<RxChain>,
}

impl TxRxInfo {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        out.rx0 = find(body, 0x10).and_then(parse_rx_chain);
        out.rx1 = find(body, 0x11).and_then(parse_rx_chain);
        out.tx = find(body, 0x12).and_then(parse_tx_info);
        out.rx2 = find(body, 0x13).and_then(parse_rx_chain);
        out.rx3 = find(body, 0x14).and_then(parse_rx_chain);
        Ok(out)
    }
}

fn parse_rx_chain(v: &[u8]) -> Option<RxChain> {
    if v.len() < 21 {
        return None;
    }
    let mut r = ValueReader::new(v);
    let is_radio_tuned = r.u8().ok()? != 0;
    let rx_power = r.i32_le().ok()?;
    let ecio = r.i32_le().ok()?;
    let rsrp = r.i32_le().ok()?;
    let phase = r.i32_le().ok()?;
    let rsrq = r.i32_le().ok()?;
    let unwrap_sentinel = |v: i32| if v == i32::MIN { None } else { Some(v) };
    Some(RxChain {
        is_radio_tuned,
        rx_power_0p1dbm: unwrap_sentinel(rx_power),
        ecio_0p1db: unwrap_sentinel(ecio),
        rsrp_0p1dbm: unwrap_sentinel(rsrp),
        phase: unwrap_sentinel(phase),
        rsrq_0p1db: unwrap_sentinel(rsrq),
    })
}

fn parse_tx_info(v: &[u8]) -> Option<TxInfo> {
    if v.len() < 5 {
        return None;
    }
    let is_in_traffic = v[0] != 0;
    let tx_power = i32::from_le_bytes([v[1], v[2], v[3], v[4]]);
    Some(TxInfo {
        is_in_traffic,
        tx_power_0p1dbm: if tx_power == i32::MIN || tx_power == 0xFFFF8000u32 as i32 {
            None
        } else {
            Some(tx_power)
        },
    })
}

// ── LTE serving cell (CELL_LOCATION_INFO TLV 0x13 prefix) ──────────────

/// LTE serving cell info — first 14 bytes of TLV 0x13 are stable
/// across firmware. Trailing bytes encode neighbor lists in vendor
/// formats that vary widely; expose the raw bytes for diagnostics
/// rather than decoded structures we can't validate.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LteServingCell {
    pub ue_in_idle: bool,
    pub mcc: u16,
    pub mnc: u16,
    pub tac: u16,
    /// 28-bit Global Cell ID.
    pub global_cell_id: u32,
    /// Raw bytes of the rest of the TLV (neighbor list / PCI / EARFCN
    /// in vendor format). Surfaced for diagnostics; UI layers should
    /// treat as opaque until a confirmed format lands.
    pub trailing_bytes: Vec<u8>,
}

impl LteServingCell {
    /// Parse from the value of `CELL_LOCATION_INFO` TLV 0x13.
    pub fn parse_tlv13(v: &[u8]) -> Option<Self> {
        if v.len() < 10 {
            return None;
        }
        let ue_in_idle = v[0] != 0;
        let plmn = [v[1], v[2], v[3]];
        let (mcc, mnc) = decode_plmn_bcd(plmn);
        let tac = u16::from_le_bytes([v[4], v[5]]);
        let global_cell_id = u32::from_le_bytes([v[6], v[7], v[8], v[9]]);
        let trailing_bytes = v.get(10..).map(|s| s.to_vec()).unwrap_or_default();
        Some(Self {
            ue_in_idle,
            mcc,
            mnc,
            tac,
            global_cell_id,
            trailing_bytes,
        })
    }
}

/// Decode 3GPP BCD-packed PLMN bytes to (mcc, mnc).
///
/// Format (per 3GPP TS 24.008 §10.5.1.3):
/// ```text
/// b0: mcc[1] << 4 | mcc[0]
/// b1: mnc[2] << 4 | mcc[2]   (mnc[2]=0xF when MNC is 2-digit)
/// b2: mnc[1] << 4 | mnc[0]
/// ```
fn decode_plmn_bcd(b: [u8; 3]) -> (u16, u16) {
    let mcc_d0 = (b[0] & 0x0F) as u16;
    let mcc_d1 = ((b[0] >> 4) & 0x0F) as u16;
    let mcc_d2 = (b[1] & 0x0F) as u16;
    let mnc_d2 = ((b[1] >> 4) & 0x0F) as u16;
    let mnc_d0 = (b[2] & 0x0F) as u16;
    let mnc_d1 = ((b[2] >> 4) & 0x0F) as u16;

    let mcc = mcc_d0 * 100 + mcc_d1 * 10 + mcc_d2;
    let mnc = if mnc_d2 == 0xF {
        mnc_d0 * 10 + mnc_d1
    } else {
        mnc_d0 * 100 + mnc_d1 * 10 + mnc_d2
    };
    (mcc, mnc)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Synthesise a wire frame for the success-but-no-service case
    /// observed on 8 Elite (no SIM / airplane mode).
    fn wire_no_service() -> Vec<u8> {
        // RESULT_TLV 0x02 + legacy STRENGTH_TLV 0x01.
        vec![
            0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,  // result_code=0
            0x01, 0x02, 0x00, 0x00, 0x00,              // strength=0 dBm, radio_if=0
        ]
    }

    #[test]
    fn legacy_signal_decodes_no_service() {
        let body = wire_no_service();
        let r = read_result(&body).unwrap();
        assert!(r.is_ok());
        let s = LegacySignalStrength::parse(&body).unwrap().unwrap();
        assert_eq!(s.strength_dbm, 0);
        assert_eq!(s.radio_if, 0);
    }

    #[test]
    fn signal_info_decodes_lte_only() {
        // RESULT_TLV (success) + LTE TLV 0x14.
        // rssi=-90, rsrq=-12, rsrp=-105, snr=145 (=14.5 dB).
        let body: Vec<u8> = vec![
            0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x14, 0x06, 0x00,
            (-90i8) as u8,
            (-12i8) as u8,
            // rsrp -105 = 0xFF97
            0x97, 0xFF,
            // snr 145 = 0x0091
            0x91, 0x00,
        ];
        let s = SignalInfo::parse(&body).unwrap();
        assert!(s.result.unwrap().is_ok());
        let lte = s.lte.unwrap();
        assert_eq!(lte.rssi_dbm, -90);
        assert_eq!(lte.rsrq_db, -12);
        assert_eq!(lte.rsrp_dbm, -105);
        assert_eq!(lte.snr_0p1db, 145);
        assert!(s.nr5g.is_none());
    }

    #[test]
    fn signal_info_decodes_lte_and_nr5g() {
        // RESULT + LTE 0x14 + NR 0x17 + NR ext 0x18.
        let mut body: Vec<u8> = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        // LTE
        body.extend_from_slice(&[0x14, 0x06, 0x00]);
        body.extend_from_slice(&[(-95i8) as u8, (-10i8) as u8]);
        body.extend_from_slice(&(-110i16).to_le_bytes());
        body.extend_from_slice(&100i16.to_le_bytes());
        // NR5G
        body.extend_from_slice(&[0x17, 0x04, 0x00]);
        body.extend_from_slice(&(-100i16).to_le_bytes());
        body.extend_from_slice(&80i16.to_le_bytes());
        // NR5G ext
        body.extend_from_slice(&[0x18, 0x02, 0x00]);
        body.extend_from_slice(&(-20i16).to_le_bytes());

        let s = SignalInfo::parse(&body).unwrap();
        assert_eq!(s.lte.unwrap().rsrp_dbm, -110);
        assert_eq!(s.nr5g.unwrap().rsrp_dbm, -100);
        assert_eq!(s.nr5g.unwrap().snr_0p1db, 80);
        assert_eq!(s.nr5g_ext.unwrap().rsrq_0p5db, -20);
    }

    #[test]
    fn signal_info_handles_missing_tlvs_gracefully() {
        // Only RESULT_TLV — no signal data at all. Modem can return
        // this when the radio is in NO_SERVICE.
        let body = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        let s = SignalInfo::parse(&body).unwrap();
        assert!(s.result.unwrap().is_ok());
        assert!(s.lte.is_none());
        assert!(s.nr5g.is_none());
    }
}
