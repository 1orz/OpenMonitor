//! LTE EMM (EPS Mobility Management) — TS 24.301 §9.
//!
//! Plain (non-security-protected) header (2 bytes):
//!
//! ```text
//!   byte 0:  security_header_type (high 4 bits) | protocol_discriminator (low 4 bits = 0x7)
//!   byte 1:  msg_type
//!   ...IEs
//! ```
//!
//! `security_header_type=0` means "plain NAS" — what we get from the
//! diag log codes 0xB0EC / 0xB0ED. Other values indicate
//! integrity-protected / ciphered messages we'd need to decrypt first
//! (not in our log-code scope).

use super::common::{ProtocolDiscriminator, ParseError};

/// EMM message types (TS 24.301 §9.8.1) — the common ones for v1.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EmmMsgType {
    AttachRequest = 0x41,
    AttachAccept = 0x42,
    AttachComplete = 0x43,
    AttachReject = 0x44,
    DetachRequest = 0x45,
    DetachAccept = 0x46,
    TrackingAreaUpdateRequest = 0x48,
    TrackingAreaUpdateAccept = 0x49,
    TrackingAreaUpdateComplete = 0x4A,
    TrackingAreaUpdateReject = 0x4B,
    ExtendedServiceRequest = 0x4C,
    ServiceReject = 0x4E,
    GutiReallocationCommand = 0x50,
    GutiReallocationComplete = 0x51,
    AuthenticationRequest = 0x52,
    AuthenticationResponse = 0x53,
    AuthenticationReject = 0x54,
    AuthenticationFailure = 0x5C,
    IdentityRequest = 0x55,
    IdentityResponse = 0x56,
    SecurityModeCommand = 0x5D,
    SecurityModeComplete = 0x5E,
    SecurityModeReject = 0x5F,
    EmmStatus = 0x60,
    EmmInformation = 0x61,
    DownlinkNasTransport = 0x62,
    UplinkNasTransport = 0x63,
    CsServiceNotification = 0x64,
    ServiceRequest = 0x4D,
}

impl EmmMsgType {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0x41 => Self::AttachRequest,
            0x42 => Self::AttachAccept,
            0x43 => Self::AttachComplete,
            0x44 => Self::AttachReject,
            0x45 => Self::DetachRequest,
            0x46 => Self::DetachAccept,
            0x48 => Self::TrackingAreaUpdateRequest,
            0x49 => Self::TrackingAreaUpdateAccept,
            0x4A => Self::TrackingAreaUpdateComplete,
            0x4B => Self::TrackingAreaUpdateReject,
            0x4C => Self::ExtendedServiceRequest,
            0x4D => Self::ServiceRequest,
            0x4E => Self::ServiceReject,
            0x50 => Self::GutiReallocationCommand,
            0x51 => Self::GutiReallocationComplete,
            0x52 => Self::AuthenticationRequest,
            0x53 => Self::AuthenticationResponse,
            0x54 => Self::AuthenticationReject,
            0x55 => Self::IdentityRequest,
            0x56 => Self::IdentityResponse,
            0x5C => Self::AuthenticationFailure,
            0x5D => Self::SecurityModeCommand,
            0x5E => Self::SecurityModeComplete,
            0x5F => Self::SecurityModeReject,
            0x60 => Self::EmmStatus,
            0x61 => Self::EmmInformation,
            0x62 => Self::DownlinkNasTransport,
            0x63 => Self::UplinkNasTransport,
            0x64 => Self::CsServiceNotification,
            _ => return None,
        })
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::AttachRequest => "Attach request",
            Self::AttachAccept => "Attach accept",
            Self::AttachComplete => "Attach complete",
            Self::AttachReject => "Attach reject",
            Self::DetachRequest => "Detach request",
            Self::DetachAccept => "Detach accept",
            Self::TrackingAreaUpdateRequest => "TAU request",
            Self::TrackingAreaUpdateAccept => "TAU accept",
            Self::TrackingAreaUpdateComplete => "TAU complete",
            Self::TrackingAreaUpdateReject => "TAU reject",
            Self::ExtendedServiceRequest => "Extended service request",
            Self::ServiceRequest => "Service request",
            Self::ServiceReject => "Service reject",
            Self::GutiReallocationCommand => "GUTI reallocation command",
            Self::GutiReallocationComplete => "GUTI reallocation complete",
            Self::AuthenticationRequest => "Authentication request",
            Self::AuthenticationResponse => "Authentication response",
            Self::AuthenticationReject => "Authentication reject",
            Self::AuthenticationFailure => "Authentication failure",
            Self::IdentityRequest => "Identity request",
            Self::IdentityResponse => "Identity response",
            Self::SecurityModeCommand => "Security mode command",
            Self::SecurityModeComplete => "Security mode complete",
            Self::SecurityModeReject => "Security mode reject",
            Self::EmmStatus => "EMM status",
            Self::EmmInformation => "EMM information",
            Self::DownlinkNasTransport => "DL NAS transport",
            Self::UplinkNasTransport => "UL NAS transport",
            Self::CsServiceNotification => "CS service notification",
        }
    }
}

/// Parsed LTE EMM message header + raw IE block.
#[derive(Debug, Clone)]
pub struct LteEmmMessage {
    pub security_header_type: u8,
    pub msg_type: EmmMsgType,
    /// Raw IE block (everything after the 2-byte header). Detailed IE
    /// parsing is per-message-type; we leave the bytes for the renderer
    /// to format.
    pub ie_block: Vec<u8>,
}

/// Parse a plain (non-security-protected) LTE EMM message.
pub fn parse_lte_emm(buf: &[u8]) -> Result<LteEmmMessage, ParseError> {
    if buf.len() < 2 {
        return Err(ParseError::TooShort { needed: 2, got: buf.len() });
    }
    let security_header_type = (buf[0] & 0xF0) >> 4;
    let pd = buf[0] & 0x0F;
    if pd != ProtocolDiscriminator::EmmLte as u8 {
        return Err(ParseError::UnknownProtocolDiscriminator(pd));
    }
    let msg_type = EmmMsgType::from_u8(buf[1])
        .ok_or(ParseError::UnknownMsgType { pd, msg_type: buf[1] })?;
    Ok(LteEmmMessage {
        security_header_type,
        msg_type,
        ie_block: buf[2..].to_vec(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn attach_request() {
        let buf = [0x07, 0x41, 0x01, 0x02, 0x03];
        let msg = parse_lte_emm(&buf).expect("parse");
        assert_eq!(msg.security_header_type, 0);
        assert_eq!(msg.msg_type, EmmMsgType::AttachRequest);
        assert_eq!(msg.ie_block, vec![0x01, 0x02, 0x03]);
    }

    #[test]
    fn auth_request() {
        let buf = [0x07, 0x52];
        let msg = parse_lte_emm(&buf).expect("parse");
        assert_eq!(msg.msg_type, EmmMsgType::AuthenticationRequest);
        assert_eq!(msg.msg_type.name(), "Authentication request");
    }

    #[test]
    fn wrong_pd_rejected() {
        let buf = [0x02, 0x41]; // PD=2 (ESM) not EMM
        match parse_lte_emm(&buf) {
            Err(ParseError::UnknownProtocolDiscriminator(2)) => (),
            other => panic!("expected UnknownProtocolDiscriminator, got {other:?}"),
        }
    }

    #[test]
    fn unknown_msg_type() {
        let buf = [0x07, 0xFF];
        match parse_lte_emm(&buf) {
            Err(ParseError::UnknownMsgType { msg_type: 0xFF, .. }) => (),
            other => panic!("expected UnknownMsgType, got {other:?}"),
        }
    }

    #[test]
    fn too_short() {
        let buf = [0x07];
        match parse_lte_emm(&buf) {
            Err(ParseError::TooShort { needed: 2, got: 1 }) => (),
            other => panic!("expected TooShort, got {other:?}"),
        }
    }

    #[test]
    fn names_non_empty_for_common_messages() {
        for m in [
            EmmMsgType::AttachRequest,
            EmmMsgType::AuthenticationRequest,
            EmmMsgType::SecurityModeCommand,
            EmmMsgType::IdentityRequest,
        ] {
            assert!(!m.name().is_empty());
        }
    }
}
