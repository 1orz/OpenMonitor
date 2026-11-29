//! Canonical structured record for one decoded DIAG log packet.
//!
//! Per codex-tips.md §Task C: all transports (SEQPACKET, future Path X,
//! synthesised fixtures) must converge on this shape before reaching
//! consumers (IPC bridge → Android UI, event state machine, log file
//! writer, etc.). This keeps decoder stages composable and lets us
//! add new transports without rewiring downstream.
//!
//! The record is `Serialize`-able so the IPC layer can frame it as
//! JSON without further conversion.

use serde::{Deserialize, Serialize};

/// Origin of the record. Helps consumers reason about freshness /
/// authoritativeness (e.g. fake records skip persistence).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DiagSource {
    /// SEQPACKET fd connected to `/vendor/bin/diag-router` (real modem).
    DiagRouterSeqpacket,
    /// Synthesised fixture (unit tests / demo only).
    Fixture,
}

/// Radio access technology + direction. Mostly used for UI filtering.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Rat { Lte, Nr5g, Gsm, Wcdma, Other }

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Direction { Uplink, Downlink, Unknown }

/// Structured per-protocol decode produced by a `LogHandler`. When
/// `None`, the record is "metadata-only" — the raw payload is still
/// available for downstream re-parsing or hex display.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Decoded {
    /// LTE RRC OTA (0xB0C0). `pdu_hex` is the raw ASN.1 UPER bytes.
    /// `ies` holds the decoded IE tree produced by `diag_rrc::asn1`;
    /// post Stage C this is a full hampi-decoded tree, not just the
    /// outer CHOICE name. `#[serde(default)]` keeps older daemon
    /// records back-compat.
    ///
    /// `earfcn` is `u32` because higher LTE bands (CBRS, supplementary
    /// downlink) push above the u16 ceiling; the JSON wire is a plain
    /// number either way.
    LteRrcOta {
        channel: String,
        earfcn: u32,
        pci: u16,
        sfn: u32,
        rrc_rel_maj: u8,
        rrc_rel_min: u8,
        pdu_hex: String,
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
        /// True when the inner RRC PDU looks like ciphertext (very high
        /// byte-entropy, decode produced no structured IE). 8 Elite (X80)
        /// firmware emits RSA-2048-encrypted RRC frames for a subset of
        /// signalling — we surface the metadata (PCI, channel, etc) but
        /// the UI flags the row so the user knows the PDU body is opaque.
        /// `#[serde(default)]` for back-compat with older daemon records.
        #[serde(default)]
        encrypted: bool,
    },
    /// NR5G RRC OTA (0xB821). See `LteRrcOta::ies` for semantics.
    Nr5gRrcOta {
        channel: String,
        nr_arfcn: u32,
        pci: u16,
        sfn: u32,
        nr_cell_id: u64,
        rrc_rel_maj: u8,
        rrc_rel_min: u8,
        pdu_hex: String,
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
        /// See `LteRrcOta::encrypted`.
        #[serde(default)]
        encrypted: bool,
    },
    /// LTE EMM plain OTA (0xB0EC / 0xB0ED).
    LteEmmPlain {
        direction: Direction,
        msg_type: u8,
        msg_name: String,
        ie_bytes_hex: String,
        /// Decoded IE tree. `#[serde(default)]` so older daemon
        /// records (pre Phase 3.3 Stage B) deserialize cleanly with
        /// an empty list.
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
    },
    /// LTE ESM plain OTA (0xB0E5 / 0xB0E6).
    LteEsmPlain {
        direction: Direction,
        pti: u8,
        msg_type: u8,
        msg_name: String,
        ie_bytes_hex: String,
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
    },
    /// 5GMM plain OTA (0xB97F / 0xB980).
    Nr5gmmPlain {
        direction: Direction,
        msg_type: u8,
        msg_name: String,
        ie_bytes_hex: String,
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
    },
    /// 5GSM plain OTA (0xB981 / 0xB982).
    Nr5gsmPlain {
        direction: Direction,
        pdu_session_id: u8,
        pti: u8,
        msg_type: u8,
        msg_name: String,
        ie_bytes_hex: String,
        #[serde(default)]
        ies: Vec<crate::decoded_ie::DecodedIe>,
    },
    /// Decoded SMS (TS 24.011 CP/RP + TS 23.040 TPDU) extracted from the
    /// NAS message container of an LTE EMM / 5GMM transport message.
    /// Direction reports the underlying NAS direction (UE→net or net→UE);
    /// `headers_json` carries the residual CP/RP fields not promoted to
    /// dedicated columns so the UI tree can keep showing them.
    Sms {
        direction: Direction,
        rp_mti: u8,
        cp_mti: u8,
        smsc: Option<String>,
        address: Option<String>,
        timestamp: Option<String>,
        text: Option<String>,
        pdu_hex: String,
        protocol_id: u8,
        dcs: u8,
        headers_json: String,
    },
    /// Decoded DTAP Call Control message (TS 24.008 §9.3) extracted from
    /// the same NAS message container. We only surface header fields the
    /// UI cares about; the residual IE block lives in `ie_bytes_hex`.
    DtapCc {
        direction: Direction,
        msg_type: u8,
        msg_name: String,
        tio: u8,
        ie_bytes_hex: String,
    },
    /// IMS SIP text carried in Qualcomm DIAG logs (commonly 0x1568/0x156E).
    ///
    /// `headers` is the ordered RFC 3261 header list (duplicates preserved
    /// — `Via:` legitimately repeats). `sdp` is set when the message body
    /// carries `application/sdp` (directly or inside `multipart/related`).
    /// Both are `#[serde(default)]` so older daemon JSON (pre Phase 4 SIP
    /// header parse) still round-trips cleanly as empty / None.
    ImsSip {
        direction: Direction,
        start_line: String,
        method: Option<String>,
        status_code: Option<u16>,
        reason: Option<String>,
        summary: String,
        text: String,
        #[serde(default)]
        headers: Vec<crate::diag_ims::SipHeader>,
        #[serde(default)]
        sdp: Option<crate::diag_ims::SdpSession>,
        /// Raw hex of the IMS Log Packet header preceding the SIP text.
        /// Kept around for debug + fallback display when a future
        /// firmware version uses a layout we don't recognise yet.
        #[serde(default)]
        header_hex: String,
        /// Structured IMS Log Packet header fields parsed via the
        /// IMS log-packet header layout (Version / SDP Presence / Lengths /
        /// Message ID / Response Status Code / CM Call ID / SIP Call ID).
        /// `None` when the header didn't match the known structure (rare
        /// firmware variants land here).
        #[serde(default)]
        log_header: Option<crate::diag_ims::ImsLogHeader>,
    },
    /// Catch-all for log codes whose handler hasn't been written yet.
    Raw { description: String },
}

/// Canonical DIAG log record. Everything downstream consumes this.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagLogRecord {
    /// Where this record came from.
    pub source: DiagSource,
    /// Qualcomm DIAG log code (e.g. 0xB0C0).
    pub log_code: u16,
    /// Human-readable log-code name (e.g. "LTE_RRC_OTA"). Free-text
    /// because not all codes have enum members.
    pub log_code_name: String,
    /// Raw 64-bit qclock timestamp from the DIAG log packet header.
    pub qclock_raw: u64,
    /// Wall-clock epoch milliseconds when the record was received by
    /// the daemon. Useful for UI sort + log persistence; clients
    /// should NOT rely on this for protocol-level ordering.
    pub received_at_ms: i64,
    /// Raw DIAG log packet payload (everything after the 16-byte log
    /// header). Always present so downstream can re-parse if needed.
    pub payload: Vec<u8>,
    /// Optional structured decode. `None` for unknown log codes.
    pub decoded: Option<Decoded>,
}

impl DiagLogRecord {
    /// Convenience: format payload as space-separated hex.
    pub fn payload_hex(&self) -> String {
        self.payload
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<Vec<_>>()
            .join(" ")
    }
}

/// Helper used by handler code to render `Vec<u8>` as hex.
pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02X}")).collect::<Vec<_>>().join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn record_serializes_to_json() {
        let rec = DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0C0,
            log_code_name: "LTE_RRC_OTA".into(),
            qclock_raw: 0x1234,
            received_at_ms: 1_700_000_000_000,
            payload: vec![0xAA, 0xBB],
            decoded: Some(Decoded::LteRrcOta {
                channel: "DL_DCCH".into(),
                earfcn: 100,
                pci: 453,
                sfn: 7,
                rrc_rel_maj: 15,
                rrc_rel_min: 2,
                pdu_hex: "AA BB".into(),
                ies: vec![],
                encrypted: false,
            }),
        };
        let j = serde_json::to_string(&rec).unwrap();
        assert!(j.contains("\"log_code\":45248")); // 0xB0C0 = 45248
        assert!(j.contains("\"kind\":\"lte_rrc_ota\""));
        let _ = j.contains("\"PCI\""); // just make sure no panic
        // round-trip
        let back: DiagLogRecord = serde_json::from_str(&j).unwrap();
        assert_eq!(back.log_code, 0xB0C0);
        assert_eq!(back.payload, vec![0xAA, 0xBB]);
    }

    #[test]
    fn payload_hex_format() {
        let rec = DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0,
            log_code_name: "".into(),
            qclock_raw: 0,
            received_at_ms: 0,
            payload: vec![0xDE, 0xAD, 0xBE, 0xEF],
            decoded: None,
        };
        assert_eq!(rec.payload_hex(), "DE AD BE EF");
    }
}
