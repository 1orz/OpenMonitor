//! Qualcomm DIAG log codes — the subset OpenMonitor cares about for
//! signaling + RAT-layer events.
//!
//! Source for the canonical hex assignments:
//! - SCAT (`fgsect/scat`) `scat/parsers/qualcomm/log_codes.py`
//! - QCSuper (`P1sec/QCSuper`) `qcsuper/sources/log_codes.py`
//!
//! We **don't** enumerate every log code — only the ones we plan to decode
//! in v1.

/// Named log codes we have parsers (or stubs) for.
#[repr(u16)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum LogCode {
    // IMS / VoLTE SIP
    ImsSipMessage = 0x1568,
    ImsSipMessageExt = 0x156E,

    // LTE — RRC OTA
    LteRrcOta = 0xB0C0,
    LteRrcMib = 0xB0C1,
    LteRrcServingCellInfo = 0xB0C2,
    // LTE — NAS
    LteNasEsmSecOtaIncoming = 0xB0E0,
    LteNasEsmSecOtaOutgoing = 0xB0E1,
    LteNasEsmPlainOtaIncoming = 0xB0E2,
    LteNasEsmPlainOtaOutgoing = 0xB0E3,
    /// ESM bearer-context state log (MobileInsight `LTE_NAS_ESM_State`),
    /// not an OTA message.
    LteNasEsmState = 0xB0E5,
    LteNasEmmSecOtaIncoming = 0xB0EA,
    LteNasEmmSecOtaOutgoing = 0xB0EB,
    LteNasEmmPlainOtaIncoming = 0xB0EC,
    LteNasEmmPlainOtaOutgoing = 0xB0ED,
    LteNasEmmStateChange = 0xB0EE,
    LteNasEsmStateChange = 0xB0EF,
    // LTE — ML1 (PHY measurements)
    LteMl1Serving = 0xB179,
    LteMl1CellMeas = 0xB17F,
    LteMl1IntraFreqMeas = 0xB180,
    // LTE — MAC / RACH
    LteMacRachAttempt = 0xB061,
    LteMacRachResponse = 0xB062,
    LteMacUlBuffer = 0xB063,
    // LTE — PHY frequent
    LtePucchTxReport = 0xB8C9,    // 1 kHz HARQ feedback
    LteLl1PucchCsfLog = 0xB887,

    // NR5G — RRC OTA
    Nr5gRrcOta = 0xB821,
    Nr5gRrcMib = 0xB822,
    Nr5gRrcServingCellInfo = 0xB823,
    // NR5G — NAS
    Nr5gNas5gmmPlainOtaIncoming = 0xB97F,
    Nr5gNas5gmmPlainOtaOutgoing = 0xB980,
    Nr5gNas5gsmPlainOtaIncoming = 0xB981,
    Nr5gNas5gsmPlainOtaOutgoing = 0xB982,
    Nr5gNas5gmmStateChange = 0xB983,
    // NR5G — ML1 (PHY measurements)
    Nr5gMl1MeasResult = 0xB97A,
    Nr5gMl1Search = 0xB888,
    // NR5G — MAC
    Nr5gMacPdschStats = 0xB888 + 1, // placeholder until verified
}

impl LogCode {
    /// Try to convert a raw u16 to a known `LogCode`. Returns `None` for
    /// unrecognised codes (callers should fall back to `log_code_name` or
    /// a generic "unknown log code" handler).
    pub fn from_u16(v: u16) -> Option<Self> {
        match v {
            0x1568 => Some(Self::ImsSipMessage),
            0x156E => Some(Self::ImsSipMessageExt),
            0xB0C0 => Some(Self::LteRrcOta),
            0xB0C1 => Some(Self::LteRrcMib),
            0xB0C2 => Some(Self::LteRrcServingCellInfo),
            0xB0E0 => Some(Self::LteNasEsmSecOtaIncoming),
            0xB0E1 => Some(Self::LteNasEsmSecOtaOutgoing),
            0xB0E2 => Some(Self::LteNasEsmPlainOtaIncoming),
            0xB0E3 => Some(Self::LteNasEsmPlainOtaOutgoing),
            0xB0E5 => Some(Self::LteNasEsmState),
            0xB0EA => Some(Self::LteNasEmmSecOtaIncoming),
            0xB0EB => Some(Self::LteNasEmmSecOtaOutgoing),
            0xB0EC => Some(Self::LteNasEmmPlainOtaIncoming),
            0xB0ED => Some(Self::LteNasEmmPlainOtaOutgoing),
            0xB0EE => Some(Self::LteNasEmmStateChange),
            0xB0EF => Some(Self::LteNasEsmStateChange),
            0xB179 => Some(Self::LteMl1Serving),
            0xB17F => Some(Self::LteMl1CellMeas),
            0xB180 => Some(Self::LteMl1IntraFreqMeas),
            0xB061 => Some(Self::LteMacRachAttempt),
            0xB062 => Some(Self::LteMacRachResponse),
            0xB063 => Some(Self::LteMacUlBuffer),
            0xB8C9 => Some(Self::LtePucchTxReport),
            0xB887 => Some(Self::LteLl1PucchCsfLog),
            0xB821 => Some(Self::Nr5gRrcOta),
            0xB822 => Some(Self::Nr5gRrcMib),
            0xB823 => Some(Self::Nr5gRrcServingCellInfo),
            0xB97F => Some(Self::Nr5gNas5gmmPlainOtaIncoming),
            0xB980 => Some(Self::Nr5gNas5gmmPlainOtaOutgoing),
            0xB981 => Some(Self::Nr5gNas5gsmPlainOtaIncoming),
            0xB982 => Some(Self::Nr5gNas5gsmPlainOtaOutgoing),
            0xB983 => Some(Self::Nr5gNas5gmmStateChange),
            0xB97A => Some(Self::Nr5gMl1MeasResult),
            0xB888 => Some(Self::Nr5gMl1Search),
            _ => None,
        }
    }

    /// Short human-readable name.
    pub fn name(self) -> &'static str {
        match self {
            Self::ImsSipMessage => "IMS_SIP_MESSAGE",
            Self::ImsSipMessageExt => "IMS_SIP_MESSAGE_EXT",
            Self::LteRrcOta => "LTE_RRC_OTA",
            Self::LteRrcMib => "LTE_RRC_MIB",
            Self::LteRrcServingCellInfo => "LTE_RRC_SERVING_CELL_INFO",
            Self::LteNasEsmSecOtaIncoming => "LTE_NAS_ESM_SEC_OTA_IN",
            Self::LteNasEsmSecOtaOutgoing => "LTE_NAS_ESM_SEC_OTA_OUT",
            Self::LteNasEsmPlainOtaIncoming => "LTE_NAS_ESM_PLAIN_IN",
            Self::LteNasEsmPlainOtaOutgoing => "LTE_NAS_ESM_PLAIN_OUT",
            Self::LteNasEsmState => "LTE_NAS_ESM_STATE",
            Self::LteNasEmmSecOtaIncoming => "LTE_NAS_EMM_SEC_OTA_IN",
            Self::LteNasEmmSecOtaOutgoing => "LTE_NAS_EMM_SEC_OTA_OUT",
            Self::LteNasEmmPlainOtaIncoming => "LTE_NAS_EMM_PLAIN_IN",
            Self::LteNasEmmPlainOtaOutgoing => "LTE_NAS_EMM_PLAIN_OUT",
            Self::LteNasEmmStateChange => "LTE_NAS_EMM_STATE_CHANGE",
            Self::LteNasEsmStateChange => "LTE_NAS_ESM_STATE_CHANGE",
            Self::LteMl1Serving => "LTE_ML1_SERVING",
            Self::LteMl1CellMeas => "LTE_ML1_CELL_MEAS",
            Self::LteMl1IntraFreqMeas => "LTE_ML1_INTRA_FREQ_MEAS",
            Self::LteMacRachAttempt => "LTE_MAC_RACH_ATTEMPT",
            Self::LteMacRachResponse => "LTE_MAC_RACH_RESPONSE",
            Self::LteMacUlBuffer => "LTE_MAC_UL_BUFFER",
            Self::LtePucchTxReport => "LTE_PUCCH_TX_REPORT",
            Self::LteLl1PucchCsfLog => "LTE_LL1_PUCCH_CSF_LOG",
            Self::Nr5gRrcOta => "NR5G_RRC_OTA",
            Self::Nr5gRrcMib => "NR5G_RRC_MIB",
            Self::Nr5gRrcServingCellInfo => "NR5G_RRC_SERVING_CELL_INFO",
            Self::Nr5gNas5gmmPlainOtaIncoming => "NR5G_NAS_5GMM_PLAIN_IN",
            Self::Nr5gNas5gmmPlainOtaOutgoing => "NR5G_NAS_5GMM_PLAIN_OUT",
            Self::Nr5gNas5gsmPlainOtaIncoming => "NR5G_NAS_5GSM_PLAIN_IN",
            Self::Nr5gNas5gsmPlainOtaOutgoing => "NR5G_NAS_5GSM_PLAIN_OUT",
            Self::Nr5gNas5gmmStateChange => "NR5G_NAS_5GMM_STATE_CHANGE",
            Self::Nr5gMl1MeasResult => "NR5G_ML1_MEAS_RESULT",
            Self::Nr5gMl1Search => "NR5G_ML1_SEARCH",
            Self::Nr5gMacPdschStats => "NR5G_MAC_PDSCH_STATS",
        }
    }
}

/// Human-readable name for a raw u16 log_code. Returns `"UNKNOWN_0xNNNN"`
/// for codes not in `LogCode`.
pub fn log_code_name(code: u16) -> String {
    if let Some(known) = LogCode::from_u16(code) {
        known.name().to_string()
    } else {
        format!("UNKNOWN_0x{code:04X}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn from_u16_roundtrips_for_canonical_codes() {
        for code in [
            0x1568u16, 0x156E, 0xB0C0, 0xB0EE, 0xB821, 0xB97F, 0xB8C9, 0xB17F,
        ] {
            let parsed = LogCode::from_u16(code).expect("known code");
            assert_eq!(parsed as u16, code);
        }
    }

    #[test]
    fn unknown_codes_get_hex_name() {
        assert_eq!(log_code_name(0xDEAD), "UNKNOWN_0xDEAD");
    }

    #[test]
    fn names_are_non_empty() {
        for code in [
            LogCode::LteRrcOta, LogCode::Nr5gRrcOta, LogCode::LteNasEmmPlainOtaIncoming,
            LogCode::ImsSipMessage,
        ] {
            assert!(!code.name().is_empty());
        }
    }
}
