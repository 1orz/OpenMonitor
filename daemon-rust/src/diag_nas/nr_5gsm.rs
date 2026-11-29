//! 5G NAS 5GSM (5GS Session Management) — TS 24.501 §8.3.
//!
//! Plain header (4 bytes):
//!
//! ```text
//!   byte 0:  EPD = 0x2E
//!   byte 1:  PDU session identity
//!   byte 2:  PTI (procedure transaction identity)
//!   byte 3:  msg_type
//!   ...IEs
//! ```

use super::common::{ParseError, ProtocolDiscriminator};

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Nr5gsmMsgType {
    PduSessionEstablishmentRequest = 0xC1,
    PduSessionEstablishmentAccept = 0xC2,
    PduSessionEstablishmentReject = 0xC3,
    PduSessionAuthenticationCommand = 0xC5,
    PduSessionAuthenticationComplete = 0xC6,
    PduSessionAuthenticationResult = 0xC7,
    PduSessionModificationRequest = 0xC9,
    PduSessionModificationReject = 0xCA,
    PduSessionModificationCommand = 0xCB,
    PduSessionModificationComplete = 0xCC,
    PduSessionModificationCommandReject = 0xCD,
    PduSessionReleaseRequest = 0xD1,
    PduSessionReleaseReject = 0xD2,
    PduSessionReleaseCommand = 0xD3,
    PduSessionReleaseComplete = 0xD4,
    NotifyResponse = 0xDB,
    NetworkInitiatedNotification = 0xDC,
    Nr5gsmStatus = 0xD6,
}

impl Nr5gsmMsgType {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0xC1 => Self::PduSessionEstablishmentRequest,
            0xC2 => Self::PduSessionEstablishmentAccept,
            0xC3 => Self::PduSessionEstablishmentReject,
            0xC5 => Self::PduSessionAuthenticationCommand,
            0xC6 => Self::PduSessionAuthenticationComplete,
            0xC7 => Self::PduSessionAuthenticationResult,
            0xC9 => Self::PduSessionModificationRequest,
            0xCA => Self::PduSessionModificationReject,
            0xCB => Self::PduSessionModificationCommand,
            0xCC => Self::PduSessionModificationComplete,
            0xCD => Self::PduSessionModificationCommandReject,
            0xD1 => Self::PduSessionReleaseRequest,
            0xD2 => Self::PduSessionReleaseReject,
            0xD3 => Self::PduSessionReleaseCommand,
            0xD4 => Self::PduSessionReleaseComplete,
            0xD6 => Self::Nr5gsmStatus,
            0xDB => Self::NotifyResponse,
            0xDC => Self::NetworkInitiatedNotification,
            _ => return None,
        })
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::PduSessionEstablishmentRequest => "PDU session establishment request",
            Self::PduSessionEstablishmentAccept => "PDU session establishment accept",
            Self::PduSessionEstablishmentReject => "PDU session establishment reject",
            Self::PduSessionAuthenticationCommand => "PDU session authentication command",
            Self::PduSessionAuthenticationComplete => "PDU session authentication complete",
            Self::PduSessionAuthenticationResult => "PDU session authentication result",
            Self::PduSessionModificationRequest => "PDU session modification request",
            Self::PduSessionModificationReject => "PDU session modification reject",
            Self::PduSessionModificationCommand => "PDU session modification command",
            Self::PduSessionModificationComplete => "PDU session modification complete",
            Self::PduSessionModificationCommandReject => "PDU session modification command reject",
            Self::PduSessionReleaseRequest => "PDU session release request",
            Self::PduSessionReleaseReject => "PDU session release reject",
            Self::PduSessionReleaseCommand => "PDU session release command",
            Self::PduSessionReleaseComplete => "PDU session release complete",
            Self::Nr5gsmStatus => "5GSM status",
            Self::NotifyResponse => "Notify response",
            Self::NetworkInitiatedNotification => "Network-initiated notification",
        }
    }
}

#[derive(Debug, Clone)]
pub struct Nr5gsmMessage {
    pub pdu_session_id: u8,
    pub pti: u8,
    pub msg_type: Nr5gsmMsgType,
    pub ie_block: Vec<u8>,
}

pub fn parse_5gsm(buf: &[u8]) -> Result<Nr5gsmMessage, ParseError> {
    if buf.len() < 4 {
        return Err(ParseError::TooShort { needed: 4, got: buf.len() });
    }
    let epd = buf[0];
    if epd != ProtocolDiscriminator::Nr5gSession as u8 {
        return Err(ParseError::UnknownProtocolDiscriminator(epd));
    }
    let pdu_session_id = buf[1];
    let pti = buf[2];
    let msg_type = Nr5gsmMsgType::from_u8(buf[3])
        .ok_or(ParseError::UnknownMsgType { pd: epd, msg_type: buf[3] })?;
    Ok(Nr5gsmMessage {
        pdu_session_id,
        pti,
        msg_type,
        ie_block: buf[4..].to_vec(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pdu_session_estab_request() {
        let buf = [0x2E, 0x01, 0x02, 0xC1, 0xAA];
        let msg = parse_5gsm(&buf).expect("parse");
        assert_eq!(msg.pdu_session_id, 1);
        assert_eq!(msg.pti, 2);
        assert_eq!(msg.msg_type, Nr5gsmMsgType::PduSessionEstablishmentRequest);
        assert_eq!(msg.ie_block, vec![0xAA]);
    }

    #[test]
    fn wrong_epd() {
        let buf = [0x7E, 0x00, 0x00, 0xC1]; // 5GMM not 5GSM
        assert!(matches!(parse_5gsm(&buf), Err(ParseError::UnknownProtocolDiscriminator(0x7E))));
    }

    #[test]
    fn names_non_empty() {
        for m in [
            Nr5gsmMsgType::PduSessionEstablishmentRequest,
            Nr5gsmMsgType::PduSessionReleaseCommand,
            Nr5gsmMsgType::Nr5gsmStatus,
        ] {
            assert!(!m.name().is_empty());
        }
    }
}
