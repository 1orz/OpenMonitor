//! QMI client over `AF_QIPCRTR` (Android only).
//!
//! Snapdragon devices route QMI service traffic through the kernel's
//! `qrtr.ko` driver, exposed to userspace as the `AF_QIPCRTR` (=42)
//! socket family. Each modem service registers a `(node, port)`
//! endpoint that the kernel's name service announces over a control
//! port; clients then `connect()` to that endpoint and exchange bare
//! QMI service messages with `sendto` / `recvfrom`.
//!
//! This bypasses every userspace vendor library we previously
//! considered (`libqmi_cci.so`, `libqmiservices.so`,
//! `libqmi_client_qmux.so`). The legacy "qmux_radio + dlopen vendor lib" path is a
//! separate `DescriptorQmiMux` fallback that is not relied upon on
//! Android 12+ (the `qmuxd` userspace daemon holds the socket
//! exclusively there).
//!
//! # Wire format
//!
//! ## Sockaddr (12 bytes, little-endian on aarch64)
//!
//! ```text
//!   +------+------+--------+--------+
//!   | fam  | pad  | node u32 | port u32 |
//!   +------+------+--------+--------+
//! ```
//!
//! Sentinel addresses:
//!
//! - node `0xFFFFFFFF` = broadcast / unspec
//! - port `0xFFFFFFFE` = `QRTR_PORT_CTRL` — kernel name service
//!
//! ## QMI service message (sent on a connected service socket)
//!
//! ```text
//!   +------+--------+--------+--------+----------+
//!   | flag |  txid  |  msg_id|  m_len |   TLVs   |
//!   |  u8  |  u16   |  u16   |  u16   |  m_len B |
//!   +------+--------+--------+--------+----------+
//! ```
//!
//! `flag` is request (0x00), response (0x02), or indication (0x04) —
//! the same encoding as legacy QMUX SDU but **without** the QMUX
//! prefix. `txid` lets the client correlate a response with its
//! request.
//!
//! ## QRTR control packet (sent on the local control port)
//!
//! ```text
//!   +-------+--------+--------+
//!   |  cmd  | service| instance|     (u32 LE × 3)  — for NEW_LOOKUP
//!   +-------+--------+--------+
//! ```
//!
//! Replies on the same control socket are `NEW_SERVER` packets
//! announcing matching `(node, port)` pairs.

#![allow(dead_code)] // Phase 2 wires up gradually; constants/helpers go live as the upper layers land.

use std::error::Error;
use std::fmt;
use std::io;
use std::mem;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::ptr;
use std::time::Duration;

// ── Constants ──────────────────────────────────────────────────────────

/// `AF_QIPCRTR` — modern QRTR socket family (Linux ≥ 4.7).
pub const AF_QIPCRTR: libc::c_int = 42;

/// `AF_MSM_IPC` — legacy QRTR socket family used on older Qualcomm
/// kernels. Kept for documentation; we do not currently fall back to
/// it because both target devices ship 5.15+ kernels.
pub const AF_MSM_IPC: libc::c_int = 27;

/// Reserved kernel control port. Clients send `NEW_LOOKUP` /
/// `NEW_SERVER` packets here to enumerate modem services.
pub const QRTR_PORT_CTRL: u32 = 0xFFFF_FFFE;

/// Broadcast / unspecified node id.
pub const QRTR_NODE_BCAST: u32 = 0xFFFF_FFFF;

/// Control packet command words. Names mirror Linux kernel
/// `include/uapi/linux/qrtr.h`.
pub mod ctrl {
    pub const TYPE_DATA: u32 = 1;
    pub const TYPE_HELLO: u32 = 2;
    pub const TYPE_BYE: u32 = 3;
    pub const TYPE_NEW_SERVER: u32 = 4;
    pub const TYPE_DEL_SERVER: u32 = 5;
    pub const TYPE_DEL_CLIENT: u32 = 6;
    pub const TYPE_RESUME_TX: u32 = 7;
    pub const TYPE_EXIT: u32 = 8;
    pub const TYPE_PING: u32 = 9;
    pub const TYPE_NEW_LOOKUP: u32 = 10;
    pub const TYPE_DEL_LOOKUP: u32 = 11;
}

/// QMI service identifiers we care about in phase 2 (NAS+DMS first).
#[allow(missing_docs)]
pub mod service {
    pub const CTL: u32 = 0;
    pub const WDS: u32 = 1;
    pub const DMS: u32 = 2;
    pub const NAS: u32 = 3;
    pub const WMS: u32 = 4;
    pub const VOICE: u32 = 9;
    pub const LOC: u32 = 0x10;
    pub const IMS: u32 = 0x11;
}

/// QMI SDU control flag — request frame.
pub const QMI_FLAG_REQUEST: u8 = 0x00;
/// QMI SDU control flag — response frame.
pub const QMI_FLAG_RESPONSE: u8 = 0x02;
/// QMI SDU control flag — indication frame.
pub const QMI_FLAG_INDICATION: u8 = 0x04;

// ── Sockaddr_qrtr ──────────────────────────────────────────────────────

/// Wire-form sockaddr for `AF_QIPCRTR`. 12 bytes little-endian on
/// aarch64; the kernel rejects anything shorter.
#[repr(C, packed)]
#[derive(Debug, Clone, Copy, Default)]
pub struct SockAddrQrtr {
    pub family: u16,
    pub _pad: u16,
    pub node: u32,
    pub port: u32,
}

impl SockAddrQrtr {
    pub fn new(node: u32, port: u32) -> Self {
        Self {
            family: AF_QIPCRTR as u16,
            _pad: 0,
            node,
            port,
        }
    }

    /// Sockaddr aimed at the local control port. Used as the recipient
    /// of `NEW_LOOKUP` / `NEW_SERVER` requests.
    pub fn ctrl() -> Self {
        Self::new(QRTR_NODE_BCAST, QRTR_PORT_CTRL)
    }
}

// ── QrtrSocket — thin wrapper around the syscalls ──────────────────────

/// Raw `AF_QIPCRTR` socket. Owns the underlying fd; closed on drop.
pub struct QrtrSocket {
    fd: OwnedFd,
}

impl QrtrSocket {
    /// `socket(AF_QIPCRTR, SOCK_DGRAM, 0)`.
    pub fn open() -> io::Result<Self> {
        // SAFETY: socket() is safe to call; we wrap the resulting fd
        // immediately and never alias it.
        let fd = unsafe { libc::socket(AF_QIPCRTR, libc::SOCK_DGRAM, 0) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: fd is a freshly-allocated open descriptor, so we own
        // it exclusively.
        Ok(Self {
            fd: unsafe { OwnedFd::from_raw_fd(fd) },
        })
    }

    /// `connect(fd, &sockaddr_qrtr)` to bind to a peer service.
    pub fn connect_to(&self, addr: SockAddrQrtr) -> io::Result<()> {
        // SAFETY: addr lives at least until connect returns; we pass
        // the correct length for the AF_QIPCRTR family.
        let rc = unsafe {
            libc::connect(
                self.fd.as_raw_fd(),
                &addr as *const SockAddrQrtr as *const libc::sockaddr,
                mem::size_of::<SockAddrQrtr>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    /// `sendto(fd, buf, len, 0, NULL, 0)` — used after `connect_to`.
    pub fn send(&self, buf: &[u8]) -> io::Result<usize> {
        // SAFETY: buf is a valid byte slice, fd is open, addr=NULL is
        // legal once the socket is connected.
        let rc = unsafe {
            libc::sendto(
                self.fd.as_raw_fd(),
                buf.as_ptr() as *const libc::c_void,
                buf.len(),
                0,
                ptr::null(),
                0,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(rc as usize)
    }

    /// `sendto(fd, buf, len, 0, &addr, len)` — explicit destination,
    /// used for control-port traffic before any peer has been chosen.
    pub fn send_to(&self, buf: &[u8], addr: SockAddrQrtr) -> io::Result<usize> {
        // SAFETY: addr lives across the call; len is the wire-form
        // sockaddr_qrtr length.
        let rc = unsafe {
            libc::sendto(
                self.fd.as_raw_fd(),
                buf.as_ptr() as *const libc::c_void,
                buf.len(),
                0,
                &addr as *const SockAddrQrtr as *const libc::sockaddr,
                mem::size_of::<SockAddrQrtr>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(rc as usize)
    }

    /// `recvfrom(fd, buf, len, 0, &mut addr, &mut len)`. Returns the
    /// number of bytes read and the originating peer address.
    pub fn recv_from(&self, buf: &mut [u8]) -> io::Result<(usize, SockAddrQrtr)> {
        let mut addr = SockAddrQrtr::default();
        let mut addrlen = mem::size_of::<SockAddrQrtr>() as libc::socklen_t;
        // SAFETY: buf is valid, addrlen is initialised to the real
        // struct size, kernel writes fewer bytes if the actual sender
        // address is shorter.
        let rc = unsafe {
            libc::recvfrom(
                self.fd.as_raw_fd(),
                buf.as_mut_ptr() as *mut libc::c_void,
                buf.len(),
                0,
                &mut addr as *mut SockAddrQrtr as *mut libc::sockaddr,
                &mut addrlen,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok((rc as usize, addr))
    }

    /// Apply a receive timeout via `setsockopt(SO_RCVTIMEO)`. Necessary
    /// for `lookup_services` so a missing modem can't hang us forever.
    pub fn set_recv_timeout(&self, dur: Duration) -> io::Result<()> {
        let tv = libc::timeval {
            tv_sec: dur.as_secs() as libc::time_t,
            tv_usec: dur.subsec_micros() as libc::suseconds_t,
        };
        // SAFETY: tv is a stack local of the right type; SO_RCVTIMEO
        // accepts a `struct timeval` value.
        let rc = unsafe {
            libc::setsockopt(
                self.fd.as_raw_fd(),
                libc::SOL_SOCKET,
                libc::SO_RCVTIMEO,
                &tv as *const libc::timeval as *const libc::c_void,
                mem::size_of::<libc::timeval>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    /// Send a QMI service request and block until the matching response
    /// arrives. Indications are silently consumed during the wait. Use
    /// after [`connect_to`] has bound this socket to a service endpoint.
    ///
    /// Returns the parsed header plus the response body bytes (TLV
    /// stream). The caller is expected to compare `txid` against its
    /// own counter — we return whatever flag/msg_id the modem sent.
    pub fn request(
        &self,
        txid: u16,
        msg_id: u16,
        body: &[u8],
        timeout: std::time::Duration,
    ) -> io::Result<(QmiHeader, Vec<u8>)> {
        self.set_recv_timeout(timeout)?;
        let req = encode_request(txid, msg_id, body);
        self.send(&req)?;
        let mut buf = [0u8; 4096];
        loop {
            match self.recv_from(&mut buf) {
                Ok((n, _)) => {
                    match QmiHeader::parse(&buf[..n]) {
                        Ok((hdr, payload))
                            if hdr.flag == QMI_FLAG_RESPONSE && hdr.txid == txid =>
                        {
                            return Ok((hdr, payload.to_vec()));
                        }
                        // Indication or stale response — keep reading.
                        Ok(_) => continue,
                        Err(_) => continue,
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
    }

    /// Drain pending control-port replies into a Vec of QRTR control
    /// packets. Reads until the kernel returns `EAGAIN` /
    /// `EWOULDBLOCK`, so the socket should have a recv timeout set.
    /// `EINTR` triggers a retry — the QRTR fast path can return that
    /// instead of `EAGAIN` when the timeout fires under load.
    pub fn drain_ctrl(&self) -> io::Result<Vec<CtrlPacket>> {
        let mut out = Vec::new();
        let mut buf = [0u8; 64];
        loop {
            match self.recv_from(&mut buf) {
                Ok((n, _addr)) => {
                    if let Some(p) = CtrlPacket::parse(&buf[..n]) {
                        out.push(p);
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        Ok(out)
    }

    /// Discover all `(service, instance, node, port)` tuples announced
    /// by the kernel's name service. `service=0` matches everything.
    pub fn lookup_services(
        &self,
        service: u32,
        instance: u32,
        timeout: Duration,
    ) -> io::Result<Vec<ServerEntry>> {
        self.set_recv_timeout(timeout)?;

        // NEW_LOOKUP packet: cmd, service, instance — 12 bytes.
        let mut req = [0u8; 12];
        req[0..4].copy_from_slice(&ctrl::TYPE_NEW_LOOKUP.to_le_bytes());
        req[4..8].copy_from_slice(&service.to_le_bytes());
        req[8..12].copy_from_slice(&instance.to_le_bytes());

        self.send_to(&req, SockAddrQrtr::ctrl())?;

        let pkts = self.drain_ctrl()?;
        let servers: Vec<ServerEntry> = pkts
            .into_iter()
            .filter_map(|p| match p {
                CtrlPacket::NewServer(s) => Some(s),
                _ => None,
            })
            .collect();
        Ok(servers)
    }
}

impl AsRawFd for QrtrSocket {
    fn as_raw_fd(&self) -> RawFd {
        self.fd.as_raw_fd()
    }
}

// ── Control-packet parsing ─────────────────────────────────────────────

/// One announcement from the kernel name service.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ServerEntry {
    pub service: u32,
    pub instance: u32,
    pub node: u32,
    pub port: u32,
}

/// Recognised QRTR control packet variants. Anything else collapses to
/// `Other` carrying the raw `cmd` so callers can log unknown traffic
/// without losing it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CtrlPacket {
    NewServer(ServerEntry),
    DelServer(ServerEntry),
    Hello,
    Bye(u32),       // node id
    DelClient(u32, u32),
    Other(u32),
}

impl CtrlPacket {
    fn parse(buf: &[u8]) -> Option<Self> {
        if buf.len() < 4 {
            return None;
        }
        let cmd = u32::from_le_bytes(buf[0..4].try_into().ok()?);
        match cmd {
            x if x == ctrl::TYPE_NEW_SERVER || x == ctrl::TYPE_DEL_SERVER => {
                if buf.len() < 20 {
                    return None;
                }
                let entry = ServerEntry {
                    service: u32::from_le_bytes(buf[4..8].try_into().ok()?),
                    instance: u32::from_le_bytes(buf[8..12].try_into().ok()?),
                    node: u32::from_le_bytes(buf[12..16].try_into().ok()?),
                    port: u32::from_le_bytes(buf[16..20].try_into().ok()?),
                };
                Some(if cmd == ctrl::TYPE_NEW_SERVER {
                    Self::NewServer(entry)
                } else {
                    Self::DelServer(entry)
                })
            }
            x if x == ctrl::TYPE_HELLO => Some(Self::Hello),
            x if x == ctrl::TYPE_BYE => buf
                .get(4..8)
                .and_then(|b| b.try_into().ok())
                .map(|b: [u8; 4]| Self::Bye(u32::from_le_bytes(b))),
            x if x == ctrl::TYPE_DEL_CLIENT => {
                if buf.len() < 12 {
                    return None;
                }
                Some(Self::DelClient(
                    u32::from_le_bytes(buf[4..8].try_into().ok()?),
                    u32::from_le_bytes(buf[8..12].try_into().ok()?),
                ))
            }
            other => Some(Self::Other(other)),
        }
    }
}

// ── QMI message framing helpers ────────────────────────────────────────

/// Encode a QMI service request: `flag(1) + txid(2 LE) + msg_id(2 LE)
/// + body_len(2 LE) + body`.
pub fn encode_request(txid: u16, msg_id: u16, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(7 + body.len());
    out.push(QMI_FLAG_REQUEST);
    out.extend_from_slice(&txid.to_le_bytes());
    out.extend_from_slice(&msg_id.to_le_bytes());
    out.extend_from_slice(&(body.len() as u16).to_le_bytes());
    out.extend_from_slice(body);
    out
}

/// View into a parsed QMI service message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QmiHeader {
    pub flag: u8,
    pub txid: u16,
    pub msg_id: u16,
    pub body_len: u16,
}

impl QmiHeader {
    /// Parse the 7-byte header. Returns the header and the slice of
    /// body bytes (TLVs).
    pub fn parse(buf: &[u8]) -> Result<(Self, &[u8]), DecodeError> {
        if buf.len() < 7 {
            return Err(DecodeError::Truncated);
        }
        let flag = buf[0];
        let txid = u16::from_le_bytes([buf[1], buf[2]]);
        let msg_id = u16::from_le_bytes([buf[3], buf[4]]);
        let body_len = u16::from_le_bytes([buf[5], buf[6]]);
        let total = 7 + body_len as usize;
        if buf.len() < total {
            return Err(DecodeError::Truncated);
        }
        Ok((
            Self {
                flag,
                txid,
                msg_id,
                body_len,
            },
            &buf[7..total],
        ))
    }
}

/// Failure variants from [`QmiHeader::parse`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DecodeError {
    Truncated,
}

impl fmt::Display for DecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Truncated => f.write_str("qmi message truncated"),
        }
    }
}

impl Error for DecodeError {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_request_layout() {
        let bytes = encode_request(0x1234, 0x0024, &[0xAA, 0xBB]);
        assert_eq!(bytes, [0x00, 0x34, 0x12, 0x24, 0x00, 0x02, 0x00, 0xAA, 0xBB]);
    }

    #[test]
    fn header_round_trip() {
        let bytes = encode_request(0x1234, 0x0024, &[0xAA, 0xBB]);
        let (hdr, body) = QmiHeader::parse(&bytes).unwrap();
        assert_eq!(hdr.flag, QMI_FLAG_REQUEST);
        assert_eq!(hdr.txid, 0x1234);
        assert_eq!(hdr.msg_id, 0x0024);
        assert_eq!(hdr.body_len, 2);
        assert_eq!(body, [0xAA, 0xBB]);
    }

    #[test]
    fn header_rejects_truncated() {
        assert_eq!(QmiHeader::parse(&[0x00, 0x12]), Err(DecodeError::Truncated));
        let bytes = encode_request(0x0000, 0x0001, &[0; 4]);
        let truncated = &bytes[..bytes.len() - 1];
        assert_eq!(QmiHeader::parse(truncated), Err(DecodeError::Truncated));
    }

    #[test]
    fn ctrl_packet_parses_new_server() {
        let mut buf = [0u8; 20];
        buf[0..4].copy_from_slice(&ctrl::TYPE_NEW_SERVER.to_le_bytes());
        buf[4..8].copy_from_slice(&service::NAS.to_le_bytes());
        buf[8..12].copy_from_slice(&1u32.to_le_bytes());
        buf[12..16].copy_from_slice(&0u32.to_le_bytes());
        buf[16..20].copy_from_slice(&0xCAFEu32.to_le_bytes());
        let p = CtrlPacket::parse(&buf).unwrap();
        match p {
            CtrlPacket::NewServer(s) => {
                assert_eq!(s.service, service::NAS);
                assert_eq!(s.instance, 1);
                assert_eq!(s.node, 0);
                assert_eq!(s.port, 0xCAFE);
            }
            _ => panic!("expected NewServer, got {p:?}"),
        }
    }

    #[test]
    fn sockaddr_size_matches_kernel() {
        assert_eq!(mem::size_of::<SockAddrQrtr>(), 12);
    }
}
