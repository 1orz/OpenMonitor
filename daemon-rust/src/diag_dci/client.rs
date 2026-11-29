//! Self-hosted DCI client thread.
//!
//! Connects to `/vendor/bin/diag-router`'s abstract SEQPACKET socket and
//! plays the 7-step DCI subscription handshake (validated against the
//! Qualcomm-shipped `diag_callback_sample` on Mi 12 Pro X65). After
//! handshake, every USER_SPACE_DATA frame is unwrapped into a standard
//! DIAG log packet and pushed to [`crate::diag_log_stream::global()`],
//! from where the rest of the pipeline (LogRouter dispatch →
//! DiagLogRecord → IPC → App) picks it up.
//!
//! DCI is the supported parallel-client path, so it coexists with other
//! DIAG consumers on the device instead of contending for the MD session.
//!
//! Set `OPENMONITOR_DCI_DISABLE=1` to skip startup.

use std::os::raw::c_int;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use libc::c_void;

use crate::diag_dci::wire::{
    extract_diag_log_bytes, init_packets, split_log_packets, DCI_TYPE_USER_SPACE_DATA,
};
use crate::diag_log::{DiagSource, LogRouter};
use crate::diag_ims::ImsSipHandler;
use crate::diag_log_stream;
use crate::diag_nas::{
    LteNasEmmPlainHandler, LteNasEsmPlainHandler, Nr5gmmPlainHandler, Nr5gsmPlainHandler,
};
use crate::diag_rrc::{LteRrcOtaHandler, Nr5gRrcOtaHandler};

const ENV_DISABLE: &str = "OPENMONITOR_DCI_DISABLE";
const RETRY_BACKOFF_SECS: u64 = 3;
/// Sized for the largest captured DCI frame on Mi 12 Pro (~24 KB) plus
/// some head-room. `read()` on SOCK_SEQPACKET truncates if smaller, so a
/// generous buffer is cheap insurance.
const RECV_BUF_LEN: usize = 100_000;

pub fn start(exit: Arc<AtomicBool>) {
    if std::env::var(ENV_DISABLE).ok().as_deref() == Some("1") {
        log::info!("diag_dci: disabled by {ENV_DISABLE}=1");
        return;
    }
    std::thread::Builder::new()
        .name("diag-dci-client".into())
        .spawn(move || run(exit))
        .expect("spawn diag-dci-client");
}

fn run(exit: Arc<AtomicBool>) {
    let router = make_router();
    log::info!("diag_dci: starting (pid={})", std::process::id());
    while !exit.load(Ordering::Relaxed) {
        match attempt_session(&router, &exit) {
            Ok(reason) => log::info!("diag_dci: session ended: {reason}"),
            Err(e) => log::warn!("diag_dci: session failed: {e}"),
        }
        if exit.load(Ordering::Relaxed) {
            break;
        }
        std::thread::sleep(Duration::from_secs(RETRY_BACKOFF_SECS));
    }
    log::info!("diag_dci: shutdown");
}

/// One connect → handshake → read-loop attempt. Returns Ok on clean
/// shutdown (exit flag set), Err on socket/IO failure (caller retries).
fn attempt_session(router: &LogRouter, exit: &AtomicBool) -> Result<&'static str, String> {
    let fd = connect_router()?;
    log::info!("diag_dci: connected fd={fd}");

    let pid = std::process::id();
    for (i, pkt) in init_packets(pid).iter().enumerate() {
        let n = unsafe {
            libc::write(fd, pkt.as_ptr() as *const c_void, pkt.len())
        };
        if n != pkt.len() as isize {
            let errno = io_errno();
            close_fd(fd);
            return Err(format!("init[{i}] write {} bytes returned {n} (errno={errno})", pkt.len()));
        }
    }
    log::info!("diag_dci: handshake done, entering read loop");

    set_recv_timeout(fd, Duration::from_millis(500));

    let mut buf = vec![0u8; RECV_BUF_LEN];
    let mut stats = FrameStats::default();
    while !exit.load(Ordering::Relaxed) {
        // App-triggered "refresh" button asks for a clean re-handshake —
        // used to recover from MD-session hijacks (e.g. another DIAG tool
        // left the session dangling on exit). Drop the fd and bubble up to
        // the outer loop which will reconnect and re-run init_packets().
        if super::take_reinit() {
            log::info!("diag_dci: reinit requested, tearing down session");
            close_fd(fd);
            return Err("reinit requested".into());
        }
        let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut c_void, buf.len()) };
        if n > 0 {
            let n = n as usize;
            handle_frame(router, &buf[..n], &mut stats);
            if stats.elapsed(Duration::from_secs(5)) {
                let (types, codes) = stats.snapshot_and_reset();
                let types_str: String = types.iter()
                    .map(|(t, c)| format!("0x{t:x}={c}"))
                    .collect::<Vec<_>>()
                    .join(" ");
                let codes_top: String = codes.iter().take(10)
                    .map(|(c, n)| format!("0x{c:04X}={n}"))
                    .collect::<Vec<_>>()
                    .join(" ");
                log::info!("diag_dci: types[{types_str}] top_codes[{codes_top}] (5s)");
            }
        } else if n == 0 {
            close_fd(fd);
            return Err("router closed socket (EOF)".into());
        } else {
            let errno = io_errno();
            if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR {
                continue;
            }
            close_fd(fd);
            return Err(format!("read errno={errno}"));
        }
    }
    close_fd(fd);
    Ok("exit flag set")
}

/// Dispatch one DCI frame: strip the wrapper for USER_SPACE_DATA frames
/// and feed the inner DIAG log packet to the router. Bulk dumps, control
/// frames and other types are logged at TRACE and otherwise ignored.
///
/// `stats` is a per-second tally of frame types and log codes — when the
/// 1s window rolls over the caller dumps it to logcat so we can see live
/// what coverage DCI gives us.
fn handle_frame(router: &LogRouter, frame: &[u8], stats: &mut FrameStats) {
    if frame.len() < 4 {
        return;
    }
    let typ = u32::from_le_bytes([frame[0], frame[1], frame[2], frame[3]]);
    stats.note_type(typ);

    if typ != DCI_TYPE_USER_SPACE_DATA {
        return;
    }
    let Some(inner) = extract_diag_log_bytes(frame) else {
        log::trace!("diag_dci: USER_SPACE_DATA frame too short: len={}", frame.len());
        return;
    };
    // A frame may batch several log packets (and/or trailing padding):
    // dispatch each one bounded by its own declared length.
    let (packets, rest) = split_log_packets(inner);
    if packets.is_empty() {
        log::debug!(
            "diag_dci: USER_SPACE_DATA without a LOG_F packet: len={}",
            inner.len()
        );
        return;
    }
    if !rest.is_empty() {
        log::trace!("diag_dci: {} unparsed trailing bytes after {} packet(s)", rest.len(), packets.len());
    }
    for pkt in packets {
        stats.note_log_code(u16::from_le_bytes([pkt[6], pkt[7]]));
        match router.dispatch(pkt, DiagSource::DiagRouterSeqpacket, now_ms()) {
            Ok(record) => diag_log_stream::global().publish(record),
            Err(e) => log::debug!("diag_dci: LogPacket parse failed: {e:?}"),
        }
    }
}

/// 1-second sliding tally — what's coming back from DCI by frame type and
/// by inner DIAG log-code. Dumped to logcat once per second so we can
/// confirm IMS / RRC / NAS coverage without instrumenting the App side.
#[derive(Default)]
struct FrameStats {
    by_type: std::collections::HashMap<u32, u32>,
    by_log_code: std::collections::HashMap<u16, u32>,
    window_start: Option<std::time::Instant>,
}

impl FrameStats {
    fn note_type(&mut self, typ: u32) {
        *self.by_type.entry(typ).or_insert(0) += 1;
    }
    fn note_log_code(&mut self, code: u16) {
        *self.by_log_code.entry(code).or_insert(0) += 1;
    }
    /// Returns true once `dur` has elapsed since the window opened —
    /// caller is expected to log the tally then call [`Self::reset`].
    fn elapsed(&mut self, dur: std::time::Duration) -> bool {
        let start = *self.window_start.get_or_insert_with(std::time::Instant::now);
        start.elapsed() >= dur
    }
    fn snapshot_and_reset(&mut self) -> (Vec<(u32, u32)>, Vec<(u16, u32)>) {
        let mut types: Vec<_> = self.by_type.drain().collect();
        let mut codes: Vec<_> = self.by_log_code.drain().collect();
        types.sort_by(|a, b| b.1.cmp(&a.1));
        codes.sort_by(|a, b| b.1.cmp(&a.1));
        self.window_start = Some(std::time::Instant::now());
        (types, codes)
    }
}

#[repr(C)]
struct SockaddrUn {
    sun_family: u16,
    sun_path: [u8; 108],
}

/// Open SOCK_SEQPACKET and connect to the abstract `\0` + 107 NULs socket
/// — our handshake (cmd 25/33/40/7 with mode=6) registers us as a DCI
/// client rather than an MD bridge.
fn connect_router() -> Result<c_int, String> {
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_SEQPACKET, 0) };
    if fd < 0 {
        return Err(format!("socket() errno={}", io_errno()));
    }
    let addr = SockaddrUn {
        sun_family: libc::AF_UNIX as u16,
        sun_path: [0u8; 108],
    };
    let rc = unsafe {
        libc::connect(fd, &addr as *const _ as *const libc::sockaddr, 110)
    };
    if rc != 0 {
        let errno = io_errno();
        close_fd(fd);
        return Err(format!("connect() errno={errno}"));
    }
    Ok(fd)
}

fn set_recv_timeout(fd: c_int, dur: Duration) {
    let tv = libc::timeval {
        tv_sec: dur.as_secs() as libc::time_t,
        tv_usec: dur.subsec_micros() as libc::suseconds_t,
    };
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_RCVTIMEO,
            &tv as *const _ as *const c_void,
            std::mem::size_of_val(&tv) as u32,
        );
    }
}

fn close_fd(fd: c_int) {
    unsafe { libc::close(fd); }
}

fn io_errno() -> i32 {
    unsafe { *libc::__errno() }
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Handler set for every log code we subscribe to. Kept in sync with
/// `log_mask` when new log codes are wired up.
fn make_router() -> LogRouter {
    let mut router = LogRouter::new().with_default_fallback();
    router.register(0x1568, Arc::new(ImsSipHandler));
    router.register(0x156E, Arc::new(ImsSipHandler));
    router.register(0xB0C0, Arc::new(LteRrcOtaHandler));
    router.register(0xB821, Arc::new(Nr5gRrcOtaHandler));
    router.register(0xB0EC, Arc::new(LteNasEmmPlainHandler));
    router.register(0xB0ED, Arc::new(LteNasEmmPlainHandler));
    router.register(0xB0E2, Arc::new(LteNasEsmPlainHandler)); // IN
    router.register(0xB0E3, Arc::new(LteNasEsmPlainHandler)); // OUT
    router.register(0xB97F, Arc::new(Nr5gmmPlainHandler));
    router.register(0xB980, Arc::new(Nr5gmmPlainHandler));
    router.register(0xB981, Arc::new(Nr5gsmPlainHandler));
    router.register(0xB982, Arc::new(Nr5gsmPlainHandler));
    router
}
