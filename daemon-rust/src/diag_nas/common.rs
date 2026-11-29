//! Shared NAS primitives — protocol discriminators, IE encoding, errors.

/// NAS Protocol Discriminator (low nibble of byte 0 in LTE NAS,
/// extended PD byte 0 in 5G NAS). Per TS 24.007 §11.2.3.1.1.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProtocolDiscriminator {
    CallControl = 0x3,
    Mobility = 0x5,
    RadioResource = 0x6,
    EmmLte = 0x7,
    Esm = 0x2,
    // 5G extended PD (full byte at offset 0):
    Nr5gMobility = 0x7E,    // 5GMM (TS 24.501)
    Nr5gSession = 0x2E,     // 5GSM (TS 24.501)
}

impl ProtocolDiscriminator {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            0x3 => Some(Self::CallControl),
            0x5 => Some(Self::Mobility),
            0x6 => Some(Self::RadioResource),
            0x7 => Some(Self::EmmLte),
            0x2 => Some(Self::Esm),
            0x7E => Some(Self::Nr5gMobility),
            0x2E => Some(Self::Nr5gSession),
            _ => None,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::CallControl => "CC",
            Self::Mobility => "MM",
            Self::RadioResource => "RR",
            Self::EmmLte => "EMM",
            Self::Esm => "ESM",
            Self::Nr5gMobility => "5GMM",
            Self::Nr5gSession => "5GSM",
        }
    }
}

/// One decoded NAS Information Element. NAS IEs come in several formats:
///
/// - **Type 1 (V)**: 4-bit value, no header. Used in "half-octet" IEs.
/// - **Type 2 (T)**: 1-byte IEI, no length / value (presence is the info).
/// - **Type 3 (TV)**: 1-byte IEI + N-byte fixed-length value (N known by spec).
/// - **Type 4 (TLV)**: 1-byte IEI + 1-byte length + value.
/// - **Type 6 (TLV-E)**: 1-byte IEI + 2-byte length (LE) + value.
///
/// We represent all of them uniformly as `Ie { iei, bytes }` (the
/// downstream renderer decides how to format).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Ie {
    pub iei: u8,
    pub bytes: Vec<u8>,
}

/// NAS parse errors.
#[derive(Debug, PartialEq, Eq)]
pub enum ParseError {
    TooShort { needed: usize, got: usize },
    UnknownProtocolDiscriminator(u8),
    UnknownMsgType { pd: u8, msg_type: u8 },
    /// An optional IE's TLV length runs off the end of the buffer.
    IeOverflow(IeError),
}

#[derive(Debug, PartialEq, Eq)]
pub struct IeError {
    pub iei: u8,
    pub advertised_len: usize,
    pub available: usize,
}

impl From<IeError> for ParseError {
    fn from(e: IeError) -> Self {
        ParseError::IeOverflow(e)
    }
}

/// Pull one TLV IE (Type-4) from `buf` starting at `pos`. Returns the IE
/// plus the new position.
pub fn pull_tlv(buf: &[u8], pos: usize) -> Result<(Ie, usize), IeError> {
    if pos + 2 > buf.len() {
        return Err(IeError {
            iei: 0xFF,
            advertised_len: 0,
            available: buf.len().saturating_sub(pos),
        });
    }
    let iei = buf[pos];
    let len = buf[pos + 1] as usize;
    let end = pos + 2 + len;
    if end > buf.len() {
        return Err(IeError {
            iei,
            advertised_len: len,
            available: buf.len() - pos - 2,
        });
    }
    Ok((Ie { iei, bytes: buf[pos + 2..end].to_vec() }, end))
}

/// Pull one TLV-E IE (Type-6 with 2-byte length).
pub fn pull_tlv_e(buf: &[u8], pos: usize) -> Result<(Ie, usize), IeError> {
    if pos + 3 > buf.len() {
        return Err(IeError {
            iei: 0xFF,
            advertised_len: 0,
            available: buf.len().saturating_sub(pos),
        });
    }
    let iei = buf[pos];
    let len = u16::from_be_bytes([buf[pos + 1], buf[pos + 2]]) as usize;
    let end = pos + 3 + len;
    if end > buf.len() {
        return Err(IeError {
            iei,
            advertised_len: len,
            available: buf.len() - pos - 3,
        });
    }
    Ok((Ie { iei, bytes: buf[pos + 3..end].to_vec() }, end))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pd_name() {
        assert_eq!(ProtocolDiscriminator::EmmLte.name(), "EMM");
        assert_eq!(ProtocolDiscriminator::Nr5gMobility.name(), "5GMM");
    }

    #[test]
    fn tlv_pull_ok() {
        let buf = [0x50, 0x03, 0xAA, 0xBB, 0xCC, 0x60, 0x01, 0xFF];
        let (ie, pos) = pull_tlv(&buf, 0).unwrap();
        assert_eq!(ie.iei, 0x50);
        assert_eq!(ie.bytes, vec![0xAA, 0xBB, 0xCC]);
        assert_eq!(pos, 5);

        let (ie2, pos2) = pull_tlv(&buf, 5).unwrap();
        assert_eq!(ie2.iei, 0x60);
        assert_eq!(ie2.bytes, vec![0xFF]);
        assert_eq!(pos2, 8);
    }

    #[test]
    fn tlv_pull_overflow() {
        let buf = [0x50, 0x10, 0x01, 0x02]; // advertises 0x10 = 16, only 2 follow
        match pull_tlv(&buf, 0) {
            Err(IeError { iei: 0x50, advertised_len: 16, available: 2 }) => (),
            other => panic!("expected overflow, got {other:?}"),
        }
    }

    #[test]
    fn tlv_e_pull_ok() {
        let mut buf = vec![0x7C, 0x00, 0x04, 0xDE, 0xAD, 0xBE, 0xEF];
        let (ie, pos) = pull_tlv_e(&buf, 0).unwrap();
        assert_eq!(ie.iei, 0x7C);
        assert_eq!(ie.bytes, vec![0xDE, 0xAD, 0xBE, 0xEF]);
        assert_eq!(pos, 7);

        // overflow case
        buf[1] = 0xFF;
        buf[2] = 0xFF;
        assert!(pull_tlv_e(&buf, 0).is_err());
    }
}
