//! 5G NAS 5GMM (5GS Mobility Management) — TS 24.501 §8.2.
//!
//! Plain header (3 bytes):
//!
//! ```text
//!   byte 0:  extended_protocol_discriminator = 0x7E
//!   byte 1:  security_header_type            (0 = plain NAS)
//!   byte 2:  msg_type
//!   ...IEs
//! ```

use super::common::{ParseError, ProtocolDiscriminator};

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Nr5gmmMsgType {
    RegistrationRequest = 0x41,
    RegistrationAccept = 0x42,
    RegistrationComplete = 0x43,
    RegistrationReject = 0x44,
    DeregistrationRequestFromUe = 0x45,
    DeregistrationAcceptFromUe = 0x46,
    DeregistrationRequestFromNetwork = 0x47,
    DeregistrationAcceptFromNetwork = 0x48,
    ServiceRequest = 0x4C,
    ServiceReject = 0x4D,
    ServiceAccept = 0x4E,
    ConfigurationUpdateCommand = 0x54,
    ConfigurationUpdateComplete = 0x55,
    AuthenticationRequest = 0x56,
    AuthenticationResponse = 0x57,
    AuthenticationReject = 0x58,
    AuthenticationFailure = 0x59,
    AuthenticationResult = 0x5A,
    IdentityRequest = 0x5B,
    IdentityResponse = 0x5C,
    SecurityModeCommand = 0x5D,
    SecurityModeComplete = 0x5E,
    SecurityModeReject = 0x5F,
    Notification = 0x65,
    NotificationResponse = 0x66,
    UlNasTransport = 0x67,
    DlNasTransport = 0x68,
}

impl Nr5gmmMsgType {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0x41 => Self::RegistrationRequest,
            0x42 => Self::RegistrationAccept,
            0x43 => Self::RegistrationComplete,
            0x44 => Self::RegistrationReject,
            0x45 => Self::DeregistrationRequestFromUe,
            0x46 => Self::DeregistrationAcceptFromUe,
            0x47 => Self::DeregistrationRequestFromNetwork,
            0x48 => Self::DeregistrationAcceptFromNetwork,
            0x4C => Self::ServiceRequest,
            0x4D => Self::ServiceReject,
            0x4E => Self::ServiceAccept,
            0x54 => Self::ConfigurationUpdateCommand,
            0x55 => Self::ConfigurationUpdateComplete,
            0x56 => Self::AuthenticationRequest,
            0x57 => Self::AuthenticationResponse,
            0x58 => Self::AuthenticationReject,
            0x59 => Self::AuthenticationFailure,
            0x5A => Self::AuthenticationResult,
            0x5B => Self::IdentityRequest,
            0x5C => Self::IdentityResponse,
            0x5D => Self::SecurityModeCommand,
            0x5E => Self::SecurityModeComplete,
            0x5F => Self::SecurityModeReject,
            0x65 => Self::Notification,
            0x66 => Self::NotificationResponse,
            0x67 => Self::UlNasTransport,
            0x68 => Self::DlNasTransport,
            _ => return None,
        })
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::RegistrationRequest => "Registration request",
            Self::RegistrationAccept => "Registration accept",
            Self::RegistrationComplete => "Registration complete",
            Self::RegistrationReject => "Registration reject",
            Self::DeregistrationRequestFromUe => "Deregistration request (UE)",
            Self::DeregistrationAcceptFromUe => "Deregistration accept (UE)",
            Self::DeregistrationRequestFromNetwork => "Deregistration request (network)",
            Self::DeregistrationAcceptFromNetwork => "Deregistration accept (network)",
            Self::ServiceRequest => "Service request",
            Self::ServiceReject => "Service reject",
            Self::ServiceAccept => "Service accept",
            Self::ConfigurationUpdateCommand => "Configuration update command",
            Self::ConfigurationUpdateComplete => "Configuration update complete",
            Self::AuthenticationRequest => "Authentication request",
            Self::AuthenticationResponse => "Authentication response",
            Self::AuthenticationReject => "Authentication reject",
            Self::AuthenticationFailure => "Authentication failure",
            Self::AuthenticationResult => "Authentication result",
            Self::IdentityRequest => "Identity request",
            Self::IdentityResponse => "Identity response",
            Self::SecurityModeCommand => "Security mode command",
            Self::SecurityModeComplete => "Security mode complete",
            Self::SecurityModeReject => "Security mode reject",
            Self::Notification => "Notification",
            Self::NotificationResponse => "Notification response",
            Self::UlNasTransport => "UL NAS transport",
            Self::DlNasTransport => "DL NAS transport",
        }
    }
}

#[derive(Debug, Clone)]
pub struct Nr5gmmMessage {
    pub security_header_type: u8,
    pub msg_type: Nr5gmmMsgType,
    pub ie_block: Vec<u8>,
    /// True when the EPD wasn't at offset 0 — we recovered it by scanning
    /// forward through a vendor wrapper. Caller should annotate downstream
    /// (e.g. append "(permissive)" to msg_name) so the UI flags the
    /// ambiguity. Recognised pkt_ver layouts always set this `false`.
    pub permissive: bool,
}

/// Max forward scan when the buffer doesn't start with EPD 0x7E. Bounds the
/// false-positive surface — anything further than this is almost certainly
/// not a 5GMM frame.
const PERMISSIVE_SCAN_LIMIT: usize = 64;

pub fn parse_5gmm(buf: &[u8]) -> Result<Nr5gmmMessage, ParseError> {
    if buf.len() < 3 {
        return Err(ParseError::TooShort { needed: 3, got: buf.len() });
    }
    let nr5g_epd = ProtocolDiscriminator::Nr5gMobility as u8;
    if buf[0] == nr5g_epd {
        return parse_at(buf, 0, false);
    }
    // Permissive recovery for unknown pkt_ver layouts (e.g. X65 modem on
    // Xiaomi 12 Pro emits a 4-byte vendor header `00 09 00 02` (LE
    // 0x00020009) ahead of the standard NAS frame — SCAT doesn't recognise
    // this version so there's no public layout reference). Scan forward for
    // the first EPD byte and treat that as the start of the plain NAS PDU.
    // Capped at 64 bytes to keep the false-positive surface tight.
    let scan_end = core::cmp::min(buf.len(), PERMISSIVE_SCAN_LIMIT);
    for off in 1..scan_end {
        if buf[off] == nr5g_epd && buf.len() - off >= 3 {
            // Reject if msg_type byte is clearly bogus — saves us reporting
            // every stray 0x7E inside ciphered TLVs.
            if Nr5gmmMsgType::from_u8(buf[off + 2]).is_some() {
                return parse_at(buf, off, true);
            }
        }
    }
    Err(ParseError::UnknownProtocolDiscriminator(buf[0]))
}

fn parse_at(buf: &[u8], off: usize, permissive: bool) -> Result<Nr5gmmMessage, ParseError> {
    let epd = buf[off];
    if epd != ProtocolDiscriminator::Nr5gMobility as u8 {
        return Err(ParseError::UnknownProtocolDiscriminator(epd));
    }
    let security_header_type = buf[off + 1];
    let msg_type = Nr5gmmMsgType::from_u8(buf[off + 2])
        .ok_or(ParseError::UnknownMsgType { pd: epd, msg_type: buf[off + 2] })?;
    Ok(Nr5gmmMessage {
        security_header_type,
        msg_type,
        ie_block: buf[off + 3..].to_vec(),
        permissive,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn registration_request() {
        let buf = [0x7E, 0x00, 0x41, 0xAA, 0xBB];
        let msg = parse_5gmm(&buf).expect("parse");
        assert_eq!(msg.msg_type, Nr5gmmMsgType::RegistrationRequest);
        assert_eq!(msg.ie_block, vec![0xAA, 0xBB]);
        assert!(!msg.permissive, "EPD at offset 0 must not flag permissive");
    }

    #[test]
    fn authentication_request() {
        let buf = [0x7E, 0x00, 0x56];
        let msg = parse_5gmm(&buf).expect("parse");
        assert_eq!(msg.msg_type.name(), "Authentication request");
    }

    #[test]
    fn wrong_epd() {
        // Pure 5GSM frame (EPD 0x2E) with no embedded 0x7E should still
        // fail — permissive scan must not yield false positives.
        let buf = [0x2E, 0x00, 0x41];
        assert!(matches!(parse_5gmm(&buf), Err(ParseError::UnknownProtocolDiscriminator(0x2E))));
    }

    /// Simulated X65 layout: 4-byte vendor header `00 09 00 02` (LE
    /// pkt_ver=0x00020009) + 8 bytes of vendor padding + plain NAS frame
    /// `7E 00 41 ...`. SCAT doesn't recognise this pkt_ver — we recover by
    /// scanning forward for 0x7E.
    #[test]
    fn permissive_x65_registration_request() {
        let mut buf = vec![0x00, 0x09, 0x00, 0x02]; // pkt_ver header (LE)
        buf.extend_from_slice(&[0xDE, 0xAD, 0xBE, 0xEF, 0x11, 0x22, 0x33, 0x44]); // vendor padding
        buf.extend_from_slice(&[0x7E, 0x00, 0x41]); // EPD, sec_hdr=plain, msg_type=Registration request
        // A few IEs trailing — content doesn't matter for this assertion.
        buf.extend_from_slice(&[0x01, 0x02, 0x03, 0x04, 0x05]);
        assert!(buf.len() <= 64, "fixture exceeds scan window");
        let msg = parse_5gmm(&buf).expect("permissive parse");
        assert_eq!(msg.msg_type as u8, 0x41);
        assert_eq!(msg.msg_type, Nr5gmmMsgType::RegistrationRequest);
        assert!(msg.permissive, "X65 wrapper must set permissive=true");
        // ie_block carries everything after the 3-byte plain NAS header.
        assert!(!msg.ie_block.is_empty(), "ie_block must capture trailing IEs");
    }

    /// EPD past the 64-byte scan window must NOT be picked up — guards
    /// against unbounded false positives on raw ciphered blobs.
    #[test]
    fn permissive_scan_capped_at_64_bytes() {
        let mut buf = vec![0xAAu8; 70];
        buf[0] = 0x00; // ensure first byte isn't EPD
        buf[64] = 0x7E;
        buf[65] = 0x00;
        buf[66] = 0x41;
        let err = parse_5gmm(&buf).expect_err("must not recover past 64-byte cap");
        assert!(matches!(err, ParseError::UnknownProtocolDiscriminator(_)));
    }

    /// Stray 0x7E followed by garbage (msg_type not in table) must not be
    /// claimed as a valid frame — keeps the permissive scan honest.
    #[test]
    fn permissive_rejects_stray_7e() {
        let buf = [0x00, 0x09, 0x00, 0x02, 0x7E, 0x00, 0xFE]; // 0xFE isn't a known msg_type
        let err = parse_5gmm(&buf).expect_err("garbage msg_type must not match");
        assert!(matches!(err, ParseError::UnknownProtocolDiscriminator(_)));
    }
}
