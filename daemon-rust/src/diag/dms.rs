//! DMS (Device Management Service, QMI 0x02) message constants and
//! response decoders.
//!
//! Phase 2A reads DMS once at startup to populate the device-info side
//! of the snapshot — manufacturer, model, baseband / software version,
//! per-slot IMEI, band capabilities, and operating mode. None of this
//! changes at runtime, so daemon polling does not need to revisit DMS.
//!
//! The headline win is
//! `DMS_GET_IDS` (0x0025), which surfaces per-slot IMEI without the
//! Android Q+ carrier-privilege restriction.

use crate::diag::tlv::{find, read_result, QmiResult, TlvError, TlvIter, ValueReader};

// ── Message ids ─────────────────────────────────────────────────────────

pub const MSG_GET_DEVICE_CAPS: u16 = 0x0020;
pub const MSG_GET_DEVICE_MFR: u16 = 0x0021;
pub const MSG_GET_DEVICE_MODEL_ID: u16 = 0x0022;
pub const MSG_GET_DEVICE_REV_ID: u16 = 0x0023;
pub const MSG_GET_IDS: u16 = 0x0025;
pub const MSG_GET_DEVICE_HARDWARE_REV: u16 = 0x002C;
pub const MSG_GET_OPERATING_MODE: u16 = 0x002D;
pub const MSG_GET_BAND_CAPABILITIES: u16 = 0x0045;
pub const MSG_GET_SOFTWARE_VERSION: u16 = 0x0051;

// ── DMS_GET_IDS (msg 0x0025) ────────────────────────────────────────────

/// Decoded `DMS_GET_IDS` response.
///
/// Each TLV holds an ASCII pascal string (length-prefixed by u8 *or* the
/// TLV's own len header — vendors disagree; we accept both shapes by
/// taking the entire TLV value as the string body).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Ids {
    pub result: Option<QmiResult>,
    /// CDMA ESN.
    pub esn: Option<String>,
    /// IMEI for the primary slot (TLV 0x11).
    pub imei: Option<String>,
    /// CDMA MEID (TLV 0x12).
    pub meid: Option<String>,
    /// IMEI software version (TLV 0x13).
    pub imei_sv: Option<String>,
    /// Multi-slot IMEI list (TLV 0x14, dual-SIM modems). Each entry is
    /// a pair `(slot_index, imei)`. The vendor encoding is
    /// `n_slots(u8)` + n × `(slot_index(u8), imei_len(u8), imei[..])`.
    pub imei_per_slot: Vec<(u8, String)>,
}

impl Ids {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x10) {
            out.esn = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x11) {
            out.imei = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x12) {
            out.meid = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x13) {
            out.imei_sv = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x14) {
            out.imei_per_slot = parse_per_slot_imei(v)?;
        }
        Ok(out)
    }
}

fn parse_per_slot_imei(buf: &[u8]) -> Result<Vec<(u8, String)>, TlvError> {
    let mut r = ValueReader::new(buf);
    let n = r.u8()? as usize;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        let slot = r.u8()?;
        let imei = String::from_utf8_lossy(r.pascal_str_u8()?).into_owned();
        out.push((slot, imei));
    }
    Ok(out)
}

// ── DMS_GET_DEVICE_REV_ID (msg 0x0023) ─────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DeviceRevId {
    pub result: Option<QmiResult>,
    /// AMSS / baseband image version (e.g. "MPSS.HE.4.0.x...").
    pub baseband_version: Option<String>,
    /// Boot code revision string.
    pub boot_code_revision: Option<String>,
    /// PRI revision string (provisioning).
    pub pri_revision: Option<String>,
}

impl DeviceRevId {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            out.baseband_version = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x10) {
            out.boot_code_revision = Some(string_from_tlv(v));
        }
        if let Some(v) = find(body, 0x11) {
            out.pri_revision = Some(string_from_tlv(v));
        }
        Ok(out)
    }
}

// ── DMS_GET_OPERATING_MODE (msg 0x002D) ────────────────────────────────

/// Modem operating mode. `Online` is the only state in which NAS
/// queries return meaningful data.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum OperatingMode {
    Online = 0,
    LowPower = 1,
    FactoryTest = 2,
    Offline = 3,
    Resetting = 4,
    Shutdown = 5,
    PersistentLowPower = 6,
    ModeOnlyLowPower = 7,
    Unknown = 0xFF,
}

impl OperatingMode {
    fn from_u8(v: u8) -> Self {
        match v {
            0 => Self::Online,
            1 => Self::LowPower,
            2 => Self::FactoryTest,
            3 => Self::Offline,
            4 => Self::Resetting,
            5 => Self::Shutdown,
            6 => Self::PersistentLowPower,
            7 => Self::ModeOnlyLowPower,
            _ => Self::Unknown,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct OperatingModeResp {
    pub result: Option<QmiResult>,
    pub mode: Option<OperatingMode>,
    /// Bit 0 set when the modem is in offline-without-deregistration.
    pub offline_reason: Option<u16>,
}

impl OperatingModeResp {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            let mut r = ValueReader::new(v);
            out.mode = Some(OperatingMode::from_u8(r.u8()?));
        }
        if let Some(v) = find(body, 0x10) {
            let mut r = ValueReader::new(v);
            out.offline_reason = Some(r.u16_le()?);
        }
        Ok(out)
    }
}

// ── DMS_GET_BAND_CAPABILITIES (msg 0x0045) ─────────────────────────────

/// Decoded `DMS_GET_BAND_CAPABILITIES` response.
///
/// Wire format observed on OPlus 8 Elite (SM8750) 2026-05-07:
///
/// - **TLV 0x01** (8 B) — legacy `RF_band_capability` bitmask covering
///   CDMA / GSM / WCDMA generations (kept as opaque u64).
/// - **TLV 0x10** (8 B) — undocumented 8-byte field, kept raw for now.
///   Likely a vendor RAT/hardware capability mask; semantics TBD.
/// - **TLV 0x11** (8 B) — LTE band uint64 bitmask. Older modems
///   populate this; X80-class chipsets leave it all-zero and emit the
///   list-form TLV 0x12 instead.
/// - **TLV 0x12** (variable) — array form: `u16 count + u16[count]`.
///   Each entry is a 3GPP band number. On 8 Elite this carried 18
///   sub-6 band numbers (LTE/NR refarmable: 1/3/4/5/8/18/19/26/28/
///   34/38/39/40/41/42/43/48/66).
/// - **TLV 0x13** (variable) — same shape as 0x12 with what appears
///   to be the NR5G FR1 subset (includes n77 / n78). Always a
///   subset of 0x12 in our captures.
///
/// `lte_bitmask` and `bands_0x12` / `bands_0x13` are independent — a
/// modem may populate both, only the bitmask, or only the lists.
/// Display layers should prefer the band lists when present and fall
/// back to the bitmask when not.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct BandCapabilities {
    pub result: Option<QmiResult>,
    /// Legacy CDMA/GSM/WCDMA bitmask (TLV 0x01).
    pub legacy_bitmask: Option<u64>,
    /// Vendor-private 8-byte field (TLV 0x10). Semantics unknown —
    /// kept raw so the UI can surface it for
    /// debugging.
    pub vendor_tlv10_raw: Option<[u8; 8]>,
    /// LTE band bitmask (TLV 0x11), bit *n* = band *n+1*. All-zero
    /// on Snapdragon 8 Elite — modem reports via [`bands_tlv12`] then.
    pub lte_bitmask: Option<u64>,
    /// Band list from TLV 0x12 (sub-6 LTE+NR refarmable bands on
    /// 8 Elite). `Vec<u16>` of 3GPP band numbers.
    pub bands_tlv12: Vec<u16>,
    /// Band list from TLV 0x13 (NR5G FR1 subset on 8 Elite).
    pub bands_tlv13: Vec<u16>,
}

impl BandCapabilities {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            if v.len() >= 8 {
                let mut r = ValueReader::new(v);
                out.legacy_bitmask = Some(r.u64_le()?);
            }
        }
        if let Some(v) = find(body, 0x10) {
            if v.len() >= 8 {
                let mut arr = [0u8; 8];
                arr.copy_from_slice(&v[..8]);
                out.vendor_tlv10_raw = Some(arr);
            }
        }
        if let Some(v) = find(body, 0x11) {
            if v.len() >= 8 {
                let mut r = ValueReader::new(v);
                out.lte_bitmask = Some(r.u64_le()?);
            }
        }
        if let Some(v) = find(body, 0x12) {
            out.bands_tlv12 = parse_band_list(v)?;
        }
        if let Some(v) = find(body, 0x13) {
            out.bands_tlv13 = parse_band_list(v)?;
        }
        Ok(out)
    }
}

/// Decode `u16 count + u16[count] band_numbers` (LE). Unused trailing
/// bytes are tolerated — we trust the count over `value.len() / 2`.
fn parse_band_list(value: &[u8]) -> Result<Vec<u16>, TlvError> {
    let mut r = ValueReader::new(value);
    let count = r.u16_le()? as usize;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(r.u16_le()?);
    }
    Ok(out)
}

// ── DMS_GET_SOFTWARE_VERSION (msg 0x0051) ──────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SoftwareVersion {
    pub result: Option<QmiResult>,
    pub version: Option<String>,
}

impl SoftwareVersion {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            out.version = Some(string_from_tlv(v));
        }
        Ok(out)
    }
}

// ── DMS_GET_DEVICE_MFR / MODEL_ID / HARDWARE_REV — string TLVs ─────────

/// Generic string-only response for `DMS_GET_DEVICE_MFR` (0x0021),
/// `DMS_GET_DEVICE_MODEL_ID` (0x0022), and `DMS_GET_DEVICE_HARDWARE_REV`
/// (0x002C). All three put their payload in TLV `0x01`.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct StringResponse {
    pub result: Option<QmiResult>,
    pub value: Option<String>,
}

impl StringResponse {
    pub fn parse(body: &[u8]) -> Result<Self, TlvError> {
        let mut out = Self {
            result: read_result(body),
            ..Self::default()
        };
        if let Some(v) = find(body, 0x01) {
            out.value = Some(string_from_tlv(v));
        }
        Ok(out)
    }
}

// ── helpers ─────────────────────────────────────────────────────────────

/// Convert a TLV value of an ASCII string into a Rust String, stripping
/// any trailing NUL (some modems include a terminator, others don't).
/// Lossy UTF-8 conversion — the field is supposed to be 7-bit ASCII.
fn string_from_tlv(v: &[u8]) -> String {
    // Some firmware ships an extra u8 length prefix; detect it: if the
    // first byte equals (v.len() - 1), strip it.
    let body = if !v.is_empty() && v[0] as usize == v.len() - 1 {
        &v[1..]
    } else {
        v
    };
    let trimmed: &[u8] = match body.iter().position(|&b| b == 0) {
        Some(idx) => &body[..idx],
        None => body,
    };
    String::from_utf8_lossy(trimmed).into_owned()
}

/// Convenience: dump every TLV as `(id, len)` for diagnostics. Used by
/// `examples/diag_probe.rs` when an unexpected response shape lands.
pub fn debug_dump(body: &[u8]) -> Vec<(u8, usize)> {
    TlvIter::new(body)
        .map(|t| (t.id, t.value.len()))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_parses_imei_and_per_slot() {
        // RESULT + IMEI (TLV 0x11, with leading u8 len prefix)
        // + per-slot list (TLV 0x14: 2 slots).
        let imei = b"359311140281101";
        let mut body: Vec<u8> = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        body.extend_from_slice(&[0x11, (imei.len() as u8 + 1), 0x00, imei.len() as u8]);
        body.extend_from_slice(imei);

        // per-slot: n=2, (slot=0, len=15, "1111…1"), (slot=1, len=15, "2222…2")
        let imei0 = vec![b'1'; 15];
        let imei1 = vec![b'2'; 15];
        let value_len = 1 + (1 + 1 + imei0.len()) + (1 + 1 + imei1.len());
        body.extend_from_slice(&[0x14]);
        body.extend_from_slice(&(value_len as u16).to_le_bytes());
        body.push(2);
        body.push(0);
        body.push(imei0.len() as u8);
        body.extend_from_slice(&imei0);
        body.push(1);
        body.push(imei1.len() as u8);
        body.extend_from_slice(&imei1);

        let ids = Ids::parse(&body).unwrap();
        assert!(ids.result.unwrap().is_ok());
        assert_eq!(ids.imei.as_deref(), Some("359311140281101"));
        assert_eq!(ids.imei_per_slot.len(), 2);
        assert_eq!(ids.imei_per_slot[0], (0, "111111111111111".to_string()));
        assert_eq!(ids.imei_per_slot[1], (1, "222222222222222".to_string()));
    }

    #[test]
    fn operating_mode_decodes_online() {
        // RESULT + 0x01 = mode byte (0 = Online).
        let body = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00];
        let r = OperatingModeResp::parse(&body).unwrap();
        assert!(r.result.unwrap().is_ok());
        assert_eq!(r.mode, Some(OperatingMode::Online));
    }

    #[test]
    fn band_caps_decodes_8elite_capture() {
        // Real wire bytes captured on OPlus 8 Elite (PLQ110, SM8750)
        // 2026-05-07 from DMS_GET_BAND_CAPABILITIES response.
        let body: Vec<u8> = vec![
            // TLV 0x02 RESULT — success
            0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
            // TLV 0x01 legacy bitmask (CDMA/GSM/WCDMA)
            0x01, 0x08, 0x00, 0x80, 0x01, 0x48, 0x0e, 0x00, 0x00, 0x02, 0x10,
            // TLV 0x10 vendor raw 8B
            0x10, 0x08, 0x00, 0x9d, 0x00, 0x06, 0x0a, 0xe2, 0x87, 0x00, 0x00,
            // TLV 0x11 LTE bitmask — all zero on 8 Elite
            0x11, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            // TLV 0x12 band list, count=18, bands {1,3,4,5,8,18,19,26,28,34,38,39,40,41,42,43,48,66}
            0x12, 0x26, 0x00,
            0x12, 0x00, 0x01, 0x00, 0x03, 0x00, 0x04, 0x00, 0x05, 0x00, 0x08, 0x00,
            0x12, 0x00, 0x13, 0x00, 0x1a, 0x00, 0x1c, 0x00, 0x22, 0x00, 0x26, 0x00,
            0x27, 0x00, 0x28, 0x00, 0x29, 0x00, 0x2a, 0x00, 0x2b, 0x00, 0x30, 0x00,
            0x42, 0x00,
            // TLV 0x13 band list, count=14, bands {1,3,5,8,18,26,28,38,40,41,48,66,77,78}
            0x13, 0x1e, 0x00,
            0x0e, 0x00, 0x01, 0x00, 0x03, 0x00, 0x05, 0x00, 0x08, 0x00, 0x12, 0x00,
            0x1a, 0x00, 0x1c, 0x00, 0x26, 0x00, 0x28, 0x00, 0x29, 0x00, 0x30, 0x00,
            0x42, 0x00, 0x4d, 0x00, 0x4e, 0x00,
        ];

        let caps = BandCapabilities::parse(&body).unwrap();
        assert!(caps.result.unwrap().is_ok());
        assert_eq!(caps.lte_bitmask, Some(0));
        assert_eq!(
            caps.bands_tlv12,
            vec![1, 3, 4, 5, 8, 18, 19, 26, 28, 34, 38, 39, 40, 41, 42, 43, 48, 66]
        );
        assert_eq!(
            caps.bands_tlv13,
            vec![1, 3, 5, 8, 18, 26, 28, 38, 40, 41, 48, 66, 77, 78]
        );
        assert!(caps.vendor_tlv10_raw.is_some());
    }

    #[test]
    fn string_response_strips_length_prefix_and_nul() {
        // Manufacturer "QUALCOMM\0" with length prefix.
        let s = b"QUALCOMM";
        let mut body: Vec<u8> = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        let val = {
            let mut v = vec![s.len() as u8];
            v.extend_from_slice(s);
            v
        };
        body.push(0x01);
        body.extend_from_slice(&(val.len() as u16).to_le_bytes());
        body.extend_from_slice(&val);

        let r = StringResponse::parse(&body).unwrap();
        assert_eq!(r.value.as_deref(), Some("QUALCOMM"));
    }
}
