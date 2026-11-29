//! LTE ESM (EPS Session Management) — TS 24.301 §8.3.
//!
//! Plain header (3 bytes):
//!
//! ```text
//!   byte 0:  security_header_type (high 4 bits) | PD (low 4 bits = 0x2)
//!   byte 1:  procedure_transaction_identifier (PTI)
//!   byte 2:  msg_type
//!   ...IEs
//! ```

use super::common::{ParseError, ProtocolDiscriminator};

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EsmMsgType {
    ActivateDefaultEpsBearerContextRequest = 0xC1,
    ActivateDefaultEpsBearerContextAccept = 0xC2,
    ActivateDefaultEpsBearerContextReject = 0xC3,
    ActivateDedicatedEpsBearerContextRequest = 0xC5,
    ActivateDedicatedEpsBearerContextAccept = 0xC6,
    ActivateDedicatedEpsBearerContextReject = 0xC7,
    ModifyEpsBearerContextRequest = 0xC9,
    ModifyEpsBearerContextAccept = 0xCA,
    ModifyEpsBearerContextReject = 0xCB,
    DeactivateEpsBearerContextRequest = 0xCD,
    DeactivateEpsBearerContextAccept = 0xCE,
    PdnConnectivityRequest = 0xD0,
    PdnConnectivityReject = 0xD1,
    PdnDisconnectRequest = 0xD2,
    PdnDisconnectReject = 0xD3,
    BearerResourceAllocationRequest = 0xD4,
    BearerResourceAllocationReject = 0xD5,
    BearerResourceModificationRequest = 0xD6,
    BearerResourceModificationReject = 0xD7,
    EsmInformationRequest = 0xD9,
    EsmInformationResponse = 0xDA,
    Notification = 0xDB,
    EsmStatus = 0xE8,
}

impl EsmMsgType {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0xC1 => Self::ActivateDefaultEpsBearerContextRequest,
            0xC2 => Self::ActivateDefaultEpsBearerContextAccept,
            0xC3 => Self::ActivateDefaultEpsBearerContextReject,
            0xC5 => Self::ActivateDedicatedEpsBearerContextRequest,
            0xC6 => Self::ActivateDedicatedEpsBearerContextAccept,
            0xC7 => Self::ActivateDedicatedEpsBearerContextReject,
            0xC9 => Self::ModifyEpsBearerContextRequest,
            0xCA => Self::ModifyEpsBearerContextAccept,
            0xCB => Self::ModifyEpsBearerContextReject,
            0xCD => Self::DeactivateEpsBearerContextRequest,
            0xCE => Self::DeactivateEpsBearerContextAccept,
            0xD0 => Self::PdnConnectivityRequest,
            0xD1 => Self::PdnConnectivityReject,
            0xD2 => Self::PdnDisconnectRequest,
            0xD3 => Self::PdnDisconnectReject,
            0xD4 => Self::BearerResourceAllocationRequest,
            0xD5 => Self::BearerResourceAllocationReject,
            0xD6 => Self::BearerResourceModificationRequest,
            0xD7 => Self::BearerResourceModificationReject,
            0xD9 => Self::EsmInformationRequest,
            0xDA => Self::EsmInformationResponse,
            0xDB => Self::Notification,
            0xE8 => Self::EsmStatus,
            _ => return None,
        })
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::ActivateDefaultEpsBearerContextRequest => "Activate default EPS bearer context request",
            Self::ActivateDefaultEpsBearerContextAccept => "Activate default EPS bearer context accept",
            Self::ActivateDefaultEpsBearerContextReject => "Activate default EPS bearer context reject",
            Self::ActivateDedicatedEpsBearerContextRequest => "Activate dedicated EPS bearer context request",
            Self::ActivateDedicatedEpsBearerContextAccept => "Activate dedicated EPS bearer context accept",
            Self::ActivateDedicatedEpsBearerContextReject => "Activate dedicated EPS bearer context reject",
            Self::ModifyEpsBearerContextRequest => "Modify EPS bearer context request",
            Self::ModifyEpsBearerContextAccept => "Modify EPS bearer context accept",
            Self::ModifyEpsBearerContextReject => "Modify EPS bearer context reject",
            Self::DeactivateEpsBearerContextRequest => "Deactivate EPS bearer context request",
            Self::DeactivateEpsBearerContextAccept => "Deactivate EPS bearer context accept",
            Self::PdnConnectivityRequest => "PDN connectivity request",
            Self::PdnConnectivityReject => "PDN connectivity reject",
            Self::PdnDisconnectRequest => "PDN disconnect request",
            Self::PdnDisconnectReject => "PDN disconnect reject",
            Self::BearerResourceAllocationRequest => "Bearer resource allocation request",
            Self::BearerResourceAllocationReject => "Bearer resource allocation reject",
            Self::BearerResourceModificationRequest => "Bearer resource modification request",
            Self::BearerResourceModificationReject => "Bearer resource modification reject",
            Self::EsmInformationRequest => "ESM information request",
            Self::EsmInformationResponse => "ESM information response",
            Self::Notification => "Notification",
            Self::EsmStatus => "ESM status",
        }
    }
}

#[derive(Debug, Clone)]
pub struct LteEsmMessage {
    pub security_header_type: u8,
    pub pti: u8,
    pub msg_type: EsmMsgType,
    pub ie_block: Vec<u8>,
}

pub fn parse_lte_esm(buf: &[u8]) -> Result<LteEsmMessage, ParseError> {
    if buf.len() < 3 {
        return Err(ParseError::TooShort { needed: 3, got: buf.len() });
    }
    let security_header_type = (buf[0] & 0xF0) >> 4;
    let pd = buf[0] & 0x0F;
    if pd != ProtocolDiscriminator::Esm as u8 {
        return Err(ParseError::UnknownProtocolDiscriminator(pd));
    }
    let pti = buf[1];
    let msg_type = EsmMsgType::from_u8(buf[2])
        .ok_or(ParseError::UnknownMsgType { pd, msg_type: buf[2] })?;
    Ok(LteEsmMessage {
        security_header_type,
        pti,
        msg_type,
        ie_block: buf[3..].to_vec(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pdn_connectivity_request() {
        let buf = [0x02, 0x01, 0xD0, 0xAA, 0xBB];
        let msg = parse_lte_esm(&buf).expect("parse");
        assert_eq!(msg.security_header_type, 0);
        assert_eq!(msg.pti, 0x01);
        assert_eq!(msg.msg_type, EsmMsgType::PdnConnectivityRequest);
        assert_eq!(msg.ie_block, vec![0xAA, 0xBB]);
    }

    #[test]
    fn esm_info_request() {
        let buf = [0x02, 0x02, 0xD9];
        let msg = parse_lte_esm(&buf).expect("parse");
        assert_eq!(msg.msg_type, EsmMsgType::EsmInformationRequest);
    }

    #[test]
    fn wrong_pd() {
        let buf = [0x07, 0x01, 0xD0]; // PD=7 (EMM)
        assert!(matches!(parse_lte_esm(&buf), Err(ParseError::UnknownProtocolDiscriminator(7))));
    }
}
