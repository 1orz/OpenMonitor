//! Listener + wire protocol — TCP-only.
//!
//! Daemon binds `127.0.0.1:9876`. The bind itself acts as a singleton guard:
//! a second daemon attempting to start fails with EADDRINUSE. The listener is
//! loopback-only; off-device debug clients reach it via `adb forward`.
//!
//! Wire format — length-prefixed JSON frames:
//!
//!   [u32 BE payload_len] [payload_len bytes UTF-8 JSON]
//!
//! Access control happens at `accept()`: the kernel-reported uid of the
//! client socket must be root, the daemon's own uid, or the OpenMonitor app
//! id after its installed APK passed the signing-certificate check (see
//! [`crate::auth`] / [`crate::peer_uid`]). There is no shared secret.
//!
//! Hello — protocol-version agreement before any data flows:
//!
//!   1. C → S    { "cmd": "hello", "proto_version": 7 }
//!   2. S → C    { "type": "auth_ok", "version": 7, ...daemon_info... }
//!         or    { "type": "auth_fail", "code": "...", "reason": "...",
//!                 "daemon_version": "...", "git_commit": "..." } + close()
//!
//! `code` is `"rejected"` when the peer's uid / app signature is not
//! trusted — sent straight after `accept()`, without waiting for `hello` —
//! or `"protocol"` when `hello` is missing, malformed or for another
//! protocol version (stale app or daemon: kill-and-respawn fixes it).
//!
//! After `auth_ok` the client may send the same command set as v5:
//!
//!   { "cmd": "ping" }
//!   { "cmd": "subscribe",   "interval_ms": 500 }
//!   { "cmd": "unsubscribe" }
//!   { "cmd": "watchdog_start" / "watchdog_stop" / "watchdog_status" }
//!   { "cmd": "set_topics",  "thermal_zones": bool?, "proc_top": bool?,
//!                            "threads_pid": N? }
//!   { "cmd": "set_interest", "subsystems": ["fps", "cpu", ...]? }
//!   { "cmd": "set_screen", "on": bool }
//!   { "cmd": "proc_list" / "proc_detail" / "proc_threads" / "proc_kill" }
//!   { "cmd": "set_battery_recording" / "get_battery_recording"
//!     / "clear_battery_history" }
//!   { "cmd": "refresh_rate_state" / "refresh_rate_lock" / "refresh_rate_unlock"
//!     / "refresh_rate_set_ltpo" }
//!   { "cmd": "perfetto_start" / "perfetto_stop" / "perfetto_status" / "perfetto_read" }
//!   { "cmd": "exit" }
//!
//! Daemon replies are unchanged: `pong`, `snapshot`, `watchdog_status`,
//! `response`, `error`.
//!
//! `set_interest` (optional, no reply) narrows which collectors this
//! connection needs: `cpu`, `gpu`, `mem`, `batt`, `thermal`, `fps`,
//! `focus`, `proc`. A connection that never sends it — or sends it without
//! `subsystems` — counts as interested in everything, as before; unknown
//! names are ignored. Subsystems no connected client wants are skipped, and
//! with no client or the screen off the collectors slow down or park (see
//! [`crate::activity`]).
//!
//! `set_screen` (optional, no reply) is the app forwarding its own
//! `ACTION_SCREEN_ON/OFF` broadcast. `om-fg` only probes `dumpsys power`
//! every few seconds while the screen is off, so without this hint the
//! collectors would stay in their idle cadence for up to that long after
//! the user turns the screen back on.

use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::activity::{self, Activity};
use crate::auth::{AuthConfig, FAIL_PROTOCOL, FAIL_REJECTED};
use crate::battery::BatteryController;
use crate::diag::json as diag_json;
use crate::diag::session::{DiagIndication, DiagSession};
use crate::peer_uid::{self, PeerPolicy};
use crate::procops;
use crate::snapshot::{SnapshotData, SnapshotStore, TopicStore};
use crate::watchdog::Watchdog;
use std::sync::{mpsc, Mutex, OnceLock};

/// Per-process DIAG state. Lazy-initialised on the first `diag_status`
/// or `diag_query` so daemons that never get a DIAG-capable App
/// connection don't pay the QRTR socket cost.
static DIAG_STATE: OnceLock<Mutex<Option<DiagSession>>> = OnceLock::new();

fn diag_state() -> &'static Mutex<Option<DiagSession>> {
    DIAG_STATE.get_or_init(|| Mutex::new(None))
}

/// Lazily initialise [`DIAG_STATE`] and run a closure with a borrow of
/// the live session. Returns `Err` if the session could not be opened
/// (no QRTR support, modem offline, sepolicy denial, …) — callers
/// forward the message to the App via `send_response`.
fn with_diag_session<F, R>(f: F) -> Result<R, String>
where
    F: FnOnce(&DiagSession) -> Result<R, String>,
{
    let mut guard = diag_state().lock().map_err(|e| format!("diag mutex poisoned: {e}"))?;
    if guard.is_none() {
        match DiagSession::open() {
            Ok(s) => *guard = Some(s),
            Err(e) => return Err(format!("diag init: {e}")),
        }
    }
    let session = guard.as_ref().expect("diag_state must be Some after open");
    f(session)
}

/// Mutable variant — needed by `subscribe_indications` which mutates
/// the session's reader-thread / subs state.
fn with_diag_session_mut<F, R>(f: F) -> Result<R, String>
where
    F: FnOnce(&mut DiagSession) -> Result<R, String>,
{
    let mut guard = diag_state().lock().map_err(|e| format!("diag mutex poisoned: {e}"))?;
    if guard.is_none() {
        match DiagSession::open() {
            Ok(s) => *guard = Some(s),
            Err(e) => return Err(format!("diag init: {e}")),
        }
    }
    let session = guard.as_mut().expect("diag_state must be Some after open");
    f(session)
}

fn handle_diag_query_dispatch(service: &str, message: &str) -> Result<serde_json::Value, String> {
    with_diag_session(|s| match (service, message) {
        ("nas", "signal_info") => s
            .query_signal_info()
            .map(|v| diag_json::signal_info_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "signal_strength") => s
            .query_legacy_signal_strength()
            .map(|v| diag_json::legacy_signal_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "ids") => s
            .query_ids()
            .map(|v| diag_json::ids_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "device_rev_id") => s
            .query_device_rev_id()
            .map(|v| diag_json::device_rev_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "software_version") => s
            .query_software_version()
            .map(|v| diag_json::software_version_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "operating_mode") => s
            .query_operating_mode()
            .map(|v| diag_json::operating_mode_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "band_capabilities") => s
            .query_band_capabilities()
            .map(|v| diag_json::band_capabilities_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "manufacturer") => s
            .query_manufacturer()
            .map(|v| diag_json::string_response_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "model") => s
            .query_model()
            .map(|v| diag_json::string_response_to_json(&v))
            .map_err(|e| e.to_string()),
        ("dms", "hardware_rev") => s
            .query_hardware_rev()
            .map(|v| diag_json::string_response_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "sys_info") => s
            .query_sys_info()
            .map(|v| diag_json::sys_info_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "cell_location") => s
            .query_cell_location()
            .map(|v| diag_json::cell_location_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "lte_cphy_ca") => s
            .query_lte_cphy_ca()
            .map(|v| diag_json::lte_cphy_ca_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "rf_band_info") => s
            .query_rf_band_info()
            .map(|v| diag_json::rf_band_info_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "home_network") => s
            .query_home_network()
            .map(|v| diag_json::home_network_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "operator_name") => s
            .query_operator_name()
            .map(|v| diag_json::operator_name_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "tx_rx_info_lte") => s
            .query_tx_rx_info(8)
            .map(|v| diag_json::tx_rx_info_to_json(&v))
            .map_err(|e| e.to_string()),
        ("nas", "tx_rx_info_nr5g") => s
            .query_tx_rx_info(9)
            .map(|v| diag_json::tx_rx_info_to_json(&v))
            .map_err(|e| e.to_string()),
        _ => Err(format!("unknown diag service/message: {service}/{message}")),
    })
}

/// v7: `hello` carries only the version (no HMAC); `auth_fail` has a `code`.
pub const PROTOCOL_VERSION: u32 = 7;

/// TCP port the daemon binds (`127.0.0.1`). Singleton-guarded by EADDRINUSE.
pub const TCP_PORT: u16 = 9876;

/// Immutable per-process identity sent to clients in the `auth_ok` frame.
#[derive(Debug, Clone)]
pub struct DaemonInfo {
    pub daemon_version: &'static str,
    pub git_commit: &'static str,
    pub runner: &'static str, // "root" | "shell"
    pub launcher: &'static str, // see crate::launcher::classify
    pub pid: u32,
    pub start_time_ms: u64,
}

pub const MAX_FRAME_BYTES: usize = 1024 * 1024;
pub const MIN_SUBSCRIBE_INTERVAL_MS: u32 = 100;
pub const DEFAULT_SUBSCRIBE_INTERVAL_MS: u32 = 500;

/// Absolute deadline for the hello exchange (not per read), so a peer that
/// trickles one byte at a time can't hold a worker thread indefinitely.
/// Loopback should complete the 1-RTT exchange in milliseconds.
const HANDSHAKE_TIMEOUT_MS: u64 = 3_000;

/// `hello` is < 100 bytes; don't let a peer that hasn't said hello yet make
/// us allocate a full [`MAX_FRAME_BYTES`].
const HANDSHAKE_MAX_FRAME_BYTES: usize = 1024;

/// Cap on connections still in the hello exchange or being rejected. Each
/// slot frees within [`HANDSHAKE_TIMEOUT_MS`], so a flood can delay the real
/// app by at most that long instead of exhausting threads. Established
/// sessions don't count.
const MAX_PENDING_HANDSHAKES: usize = 16;

/// How long a rejected peer gets to read its `auth_fail` and hang up before
/// we close (see [`reject`]).
const REJECT_LINGER_MS: u64 = 1_000;

/// After auth a stalled reader (e.g. a frozen cached app) must not block the
/// connection thread forever in `write_all` while push queues keep growing.
const POST_AUTH_WRITE_TIMEOUT_MS: u64 = 5_000;

/// Bind `127.0.0.1:9876` and accept connections until `exit_flag` flips.
#[allow(clippy::too_many_arguments)]
pub fn serve(
    auth_cfg: AuthConfig,
    store: SnapshotStore,
    topics: TopicStore,
    activity: Activity,
    battery_ctrl: Option<Arc<BatteryController>>,
    data_dir: Option<std::path::PathBuf>,
    info: DaemonInfo,
    watchdog: Watchdog,
    exit_flag: Arc<AtomicBool>,
) -> io::Result<()> {
    if auth_cfg.is_unconfigured() {
        log::error!(
            "ipc: !!! no expected app signer compiled in (OPENMONITOR_SIGNER_SHA256 unset) — \
             the app will be rejected; only uid 0 / the daemon's own uid can connect"
        );
    }

    let addr = format!("127.0.0.1:{TCP_PORT}");
    let listener = TcpListener::bind(&addr)?;
    listener.set_nonblocking(true)?;
    log::info!(
        "ipc: listening on {addr} (auth: peer uid + app signer {})",
        if auth_cfg.is_unconfigured() { "UNCONFIGURED, app denied" } else { "enforced" },
    );

    let next_conn_id = Arc::new(AtomicU64::new(1));
    let pending_handshakes = Arc::new(AtomicUsize::new(0));
    let mut peer_policy = PeerPolicy::new(auth_cfg.expected_signers);

    while !exit_flag.load(Ordering::Acquire) {
        match listener.accept() {
            Ok((stream, addr)) => {
                let id = next_conn_id.fetch_add(1, Ordering::Relaxed);
                log::info!("conn#{id}: accepted from {addr}");
                // Access control: the kernel-reported owner of the client
                // socket, checked against the signature-verified app id
                // (see crate::peer_uid / crate::auth).
                let uid = stream
                    .local_addr()
                    .ok()
                    .and_then(|local| peer_uid::peer_uid(addr, local));
                let rejection = match uid {
                    Some(uid) => peer_policy.check(uid).err().map(|why| {
                        log::warn!("conn#{id}: rejecting peer uid {uid}: {why}");
                        why
                    }),
                    None => {
                        log::warn!("conn#{id}: rejecting — could not resolve peer uid for {addr}");
                        Some("could not resolve peer uid".to_string())
                    }
                };
                let Some(pending) = PendingHandshake::acquire(&pending_handshakes) else {
                    log::warn!("conn#{id}: dropped — {MAX_PENDING_HANDSHAKES} connections already pending");
                    continue;
                };
                // BSD-derived stacks hand out accepted sockets with the
                // listener's O_NONBLOCK; the per-connection code relies on
                // blocking reads with SO_RCVTIMEO.
                let _ = stream.set_nonblocking(false);
                let store = store.clone();
                let topics = topics.clone();
                let activity = activity.clone();
                let battery = battery_ctrl.clone();
                let data_dir = data_dir.clone();
                let exit = exit_flag.clone();
                let info = info.clone();
                let wd = watchdog.clone();
                if let Err(e) = thread::Builder::new()
                    .name(format!("om-conn-{id}"))
                    .spawn(move || handle_tcp(id, stream, pending, rejection, store, topics, activity, battery, data_dir, info, wd, exit))
                {
                    log::error!("conn#{id}: spawn connection thread failed: {e}");
                }
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
            Err(e) => {
                log::error!("tcp accept failed: {e}");
                thread::sleep(Duration::from_millis(500));
            }
        }

        thread::sleep(Duration::from_millis(200));
    }

    log::info!("ipc: exit flag set, stopping listener");
    // Wake parked collectors so they observe the exit flag promptly.
    activity.notify();
    Ok(())
}

/// RAII slot in the pending-handshake counter; released when the handshake
/// finishes (either way) or the connection thread never starts.
struct PendingHandshake(Arc<AtomicUsize>);

impl PendingHandshake {
    fn acquire(counter: &Arc<AtomicUsize>) -> Option<Self> {
        counter
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                (n < MAX_PENDING_HANDSHAKES).then_some(n + 1)
            })
            .ok()
            .map(|_| PendingHandshake(counter.clone()))
    }
}

impl Drop for PendingHandshake {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

// ---- per-connection handler -----------------------------------------------

#[allow(clippy::too_many_arguments)]
fn handle_tcp(
    id: u64,
    mut stream: TcpStream,
    pending: PendingHandshake,
    rejection: Option<String>,
    store: SnapshotStore,
    topics: TopicStore,
    activity: Activity,
    battery_ctrl: Option<Arc<BatteryController>>,
    data_dir: Option<std::path::PathBuf>,
    info: DaemonInfo,
    watchdog: Watchdog,
    exit_flag: Arc<AtomicBool>,
) {
    if let Some(reason) = rejection {
        reject(&mut stream, &info, FAIL_REJECTED, reason);
        drop(pending);
        return;
    }

    // Bound the hello — a peer that opens a TCP socket and never speaks
    // would otherwise tie up a worker thread forever. perform_hello
    // narrows these to the remaining time before each read.
    let _ = stream.set_read_timeout(Some(Duration::from_millis(HANDSHAKE_TIMEOUT_MS)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(HANDSHAKE_TIMEOUT_MS)));

    let deadline = Instant::now() + Duration::from_millis(HANDSHAKE_TIMEOUT_MS);
    let result = perform_hello(&mut stream, deadline);
    if let Err(reason) = result {
        log::warn!("conn#{id}: hello rejected: {reason}");
        reject(&mut stream, &info, FAIL_PROTOCOL, reason);
        drop(pending);
        return;
    }
    drop(pending);

    let auth_ok = DaemonFrame::AuthOk {
        version: PROTOCOL_VERSION,
        daemon_version: info.daemon_version.to_string(),
        git_commit: info.git_commit.to_string(),
        runner: info.runner.to_string(),
        launcher: info.launcher.to_string(),
        pid: info.pid,
        start_time_ms: info.start_time_ms,
    };
    let _ = stream.set_write_timeout(Some(Duration::from_millis(POST_AUTH_WRITE_TIMEOUT_MS)));
    if let Err(e) = write_json(&mut stream, &auth_ok) {
        log::warn!("conn#{id}: write auth_ok failed: {e}");
        return;
    }

    // Switch to a short read timeout so the main loop can poll exit_flag /
    // pump scheduled snapshot pushes. Mirrors the v5 UDS code path.
    let _ = stream.set_read_timeout(Some(Duration::from_millis(50)));

    handle_connection_inner(id, stream, store, topics, activity, battery_ctrl, data_dir, info, watchdog, exit_flag);
}

/// Read the client's `hello` and check its protocol version. Returns a
/// human-readable reason on failure, which the caller forwards to the peer.
fn perform_hello(stream: &mut TcpStream, deadline: Instant) -> Result<(), String> {
    let payload = match read_handshake_frame(stream, deadline) {
        Ok(Some(p)) => p,
        Ok(None) => return Err("peer closed before hello".into()),
        Err(e) => return Err(format!("read hello failed: {e}")),
    };
    let hello: HelloFrame = serde_json::from_slice(&payload)
        .map_err(|e| format!("hello parse: {e}"))?;
    if hello.cmd != "hello" {
        return Err(format!("first frame cmd={:?}, expected hello", hello.cmd));
    }
    if hello.proto_version != PROTOCOL_VERSION {
        return Err(format!(
            "protocol version mismatch: peer={} daemon={PROTOCOL_VERSION}",
            hello.proto_version
        ));
    }
    Ok(())
}

/// Send `auth_fail` and close without losing it. Closing a socket that
/// still has unread input (e.g. the peer's `hello`) makes the kernel send
/// RST, which can discard the frame before the peer reads it. So: write,
/// half-close, then drain until the peer hangs up or [`REJECT_LINGER_MS`]
/// passes.
fn reject(stream: &mut TcpStream, info: &DaemonInfo, code: &str, reason: String) {
    let _ = stream.set_write_timeout(Some(Duration::from_millis(REJECT_LINGER_MS)));
    let frame = DaemonFrame::AuthFail {
        code: code.to_string(),
        reason,
        daemon_version: info.daemon_version.to_string(),
        git_commit: info.git_commit.to_string(),
    };
    if write_json(stream, &frame).is_err() {
        return;
    }
    let _ = stream.shutdown(Shutdown::Write);
    let deadline = Instant::now() + Duration::from_millis(REJECT_LINGER_MS);
    let mut sink = [0u8; 512];
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() || stream.set_read_timeout(Some(remaining)).is_err() {
            return;
        }
        match stream.read(&mut sink) {
            Ok(0) => return,
            Ok(_) => {}
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(_) => return,
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn handle_connection_inner<S: Read + Write>(
    id: u64,
    stream: S,
    store: SnapshotStore,
    topics: TopicStore,
    activity: Activity,
    battery_ctrl: Option<Arc<BatteryController>>,
    data_dir: Option<std::path::PathBuf>,
    info: DaemonInfo,
    watchdog: Watchdog,
    exit_flag: Arc<AtomicBool>,
) {
    let _ = info; // identity already sent in caller

    // Counts as a watching client (interested in everything) until it
    // disconnects or narrows its interest; dropping the guard wakes the
    // collectors so they can slow down again.
    let _client = activity.register(id);

    // Any write error (incl. the post-auth write timeout) may have left a
    // partial frame on the wire, so it is fatal for the whole connection;
    // returning drops every push receiver and the buses prune them.
    let mut stream = StickyWriteError::new(stream);
    let mut reader = FrameReader::new();
    let mut subscribe_interval: Option<u32> = None;
    let mut diag_indication_rx: Option<mpsc::Receiver<DiagIndication>> = None;
    let mut diag_log_rx: Option<mpsc::Receiver<crate::diag_log::DiagLogRecord>> = None;
    let mut events_rx: Option<mpsc::Receiver<crate::events::CellularEvent>> = None;
    let mut next_push = std::time::Instant::now();

    loop {
        if exit_flag.load(Ordering::Acquire) {
            break;
        }
        if stream.failed() {
            log::warn!("conn#{id}: write failed, closing");
            break;
        }

        match reader.next_frame(&mut stream) {
            Ok(Some(payload)) => {
                let cmd: ClientCmd = match serde_json::from_slice(&payload) {
                    Ok(c) => c,
                    Err(e) => {
                        let _ = write_json(&mut stream, &DaemonFrame::Error {
                            code: ErrorCode::BadRequest as i32,
                            msg: format!("parse: {e}"),
                        });
                        continue;
                    }
                };

                match cmd {
                    ClientCmd::Ping => {
                        let _ = write_json(&mut stream, &DaemonFrame::Pong);
                    }
                    ClientCmd::Subscribe { interval_ms } => {
                        let iv = interval_ms
                            .unwrap_or(DEFAULT_SUBSCRIBE_INTERVAL_MS)
                            .max(MIN_SUBSCRIBE_INTERVAL_MS);
                        subscribe_interval = Some(iv);
                        next_push = std::time::Instant::now();
                        log::info!("conn#{id}: subscribed interval={iv}ms");
                    }
                    ClientCmd::Unsubscribe => {
                        subscribe_interval = None;
                        log::info!("conn#{id}: unsubscribed");
                    }
                    ClientCmd::WatchdogStart => {
                        let changed = watchdog.start();
                        log::info!("conn#{id}: watchdog_start changed={changed}");
                        let _ = write_json(&mut stream, &DaemonFrame::WatchdogStatus {
                            running: watchdog.is_running(),
                        });
                    }
                    ClientCmd::WatchdogStop => {
                        let changed = watchdog.stop();
                        log::info!("conn#{id}: watchdog_stop changed={changed}");
                        let _ = write_json(&mut stream, &DaemonFrame::WatchdogStatus {
                            running: watchdog.is_running(),
                        });
                    }
                    ClientCmd::WatchdogStatus => {
                        let _ = write_json(&mut stream, &DaemonFrame::WatchdogStatus {
                            running: watchdog.is_running(),
                        });
                    }
                    ClientCmd::Exit => {
                        log::info!("conn#{id}: exit requested");
                        let _ = write_json(&mut stream, &DaemonFrame::Pong);
                        exit_flag.store(true, Ordering::Release);
                        activity.notify();
                        break;
                    }
                    ClientCmd::SetTopics { thermal_zones, proc_top, threads_pid } => {
                        if let Some(v) = thermal_zones {
                            let prev = topics.set_thermal_zones(v);
                            if prev != v {
                                log::info!("conn#{id}: topic thermal_zones {prev} → {v}");
                            }
                        }
                        if let Some(v) = proc_top {
                            let prev = topics.set_proc_top(v);
                            if prev != v {
                                log::info!("conn#{id}: topic proc_top {prev} → {v}");
                            }
                        }
                        if let Some(v) = threads_pid {
                            let prev = topics.set_threads_pid(v);
                            if prev != v {
                                log::info!("conn#{id}: topic threads_pid {prev} → {v}");
                            }
                        }
                    }
                    ClientCmd::SetInterest { subsystems } => {
                        let (mask, unknown) = activity::interest::parse(subsystems.as_deref());
                        if !unknown.is_empty() {
                            log::info!("conn#{id}: set_interest ignoring unknown {unknown:?}");
                        }
                        log::info!("conn#{id}: interest {subsystems:?} → {mask:#x}");
                        activity.set_interest(id, mask);
                    }
                    ClientCmd::SetScreen { on } => {
                        // Wakes the waiting collectors on a real transition;
                        // om-fg's next power probe confirms or corrects it.
                        if activity.set_screen_on(on) != on {
                            log::info!("conn#{id}: screen_on={on} (client hint)");
                        }
                    }
                    ClientCmd::ProcList { id: req_id, filter, sort, limit } => {
                        let params = procops::ListParams {
                            filter: filter.unwrap_or_else(|| "all".into()),
                            sort: sort.unwrap_or_else(|| "cpu".into()),
                            limit: limit.unwrap_or(200) as usize,
                        };
                        let result = procops::proc_list(&params);
                        send_response(&mut stream, req_id.unwrap_or(0), Ok(result));
                    }
                    ClientCmd::ProcDetail { id: req_id, pid } => {
                        let result = procops::proc_detail(pid)
                            .ok_or_else(|| "pid not found".to_string());
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::ProcThreads { id: req_id, pid } => {
                        let result = procops::proc_threads(pid);
                        send_response(&mut stream, req_id, Ok(result));
                    }
                    ClientCmd::ProcKill { id: req_id, pid } => {
                        let result = procops::proc_kill(pid);
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::SetBatteryRecording { enabled } => {
                        match &battery_ctrl {
                            Some(ctrl) => {
                                ctrl.set_enabled(enabled);
                                // om-fg keeps probing focus for the archiver.
                                activity.notify();
                            }
                            None => log::warn!(
                                "conn#{id}: set_battery_recording ignored — no data_dir"
                            ),
                        }
                    }
                    ClientCmd::GetBatteryRecording { id: req_id } => {
                        let enabled = battery_ctrl.as_ref().map(|c| c.is_enabled()).unwrap_or(false);
                        send_response::<_, serde_json::Value>(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({ "enabled": enabled })),
                        );
                    }
                    ClientCmd::ClearBatteryHistory { id: req_id } => {
                        let result = match &battery_ctrl {
                            Some(ctrl) => ctrl.clear_history()
                                .map(|removed| serde_json::json!({ "removed_files": removed }))
                                .map_err(|e| format!("clear failed: {e}")),
                            None => Err("no data_dir".to_string()),
                        };
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::ClearAllLogs { id: req_id } => {
                        let removed = clear_all_log_segments();
                        log::info!("conn#{id}: clear_all_logs removed={removed}");
                        send_response::<_, serde_json::Value>(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({ "removed_files": removed })),
                        );
                    }
                    ClientCmd::SetLogLevel { priority } => {
                        let clamped = priority.min(4);
                        crate::logtap::MIN_PRIORITY
                            .store(clamped, std::sync::atomic::Ordering::Release);
                        log::info!("conn#{id}: set_log_level priority={clamped}");
                    }
                    ClientCmd::DiagStatus { id: req_id } => {
                        let result = with_diag_session(|s| {
                            Ok(diag_json::session_status_to_json(&s.status()))
                        });
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::DiagQuery { id: req_id, service, message } => {
                        let result = handle_diag_query_dispatch(&service, &message);
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::DiagSubscribe { id: req_id } => {
                        let result = with_diag_session_mut(|s| {
                            s.subscribe_indications().map_err(|e| e.to_string())
                        });
                        match result {
                            Ok(rx) => {
                                diag_indication_rx = Some(rx);
                                send_response(
                                    &mut stream,
                                    req_id,
                                    Ok(serde_json::json!({"subscribed": true})),
                                );
                            }
                            Err(e) => send_response::<_, serde_json::Value>(
                                &mut stream,
                                req_id,
                                Err(e),
                            ),
                        }
                    }
                    ClientCmd::DiagUnsubscribe { id: req_id } => {
                        diag_indication_rx = None;
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"subscribed": false})),
                        );
                    }
                    ClientCmd::DiagRefresh { id: req_id } => {
                        let result = with_diag_session_mut(|s| {
                            s.refresh().map_err(|e| e.to_string())
                        });
                        match result {
                            Ok(()) => {
                                // Drop our local subscription receiver too —
                                // the daemon-side senders just got cleared.
                                diag_indication_rx = None;
                                send_response(
                                    &mut stream,
                                    req_id,
                                    Ok(serde_json::json!({"refreshed": true})),
                                );
                            }
                            Err(e) => send_response::<_, serde_json::Value>(
                                &mut stream,
                                req_id,
                                Err(e),
                            ),
                        }
                    }
                    ClientCmd::DiagLogStreamSubscribe { id: req_id, live } => {
                        let bus = crate::diag_log_stream::global();
                        diag_log_rx = Some(if live {
                            bus.subscribe_live()
                        } else {
                            bus.subscribe()
                        });
                        log::info!(
                            "conn#{id}: diag_log_stream subscribed (live={live})",
                        );
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"subscribed": true, "live": live})),
                        );
                    }
                    ClientCmd::DiagLogStreamUnsubscribe { id: req_id } => {
                        diag_log_rx = None;
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"subscribed": false})),
                        );
                    }
                    ClientCmd::DiagLogStreamReinit { id: req_id } => {
                        crate::diag_dci::request_reinit();
                        log::info!(
                            "conn#{id}: diag_log_stream reinit requested — DCI session will re-handshake",
                        );
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"reinit": true})),
                        );
                    }
                    ClientCmd::PcapExportStart { id: req_id } => {
                        let result = match data_dir.as_ref() {
                            Some(dir) => {
                                let path = crate::pcap_writer::default_path(dir);
                                crate::pcap_writer::start(path)
                                    .map(|p| serde_json::json!({"path": p.to_string_lossy()}))
                                    .map_err(|e| e.to_string())
                            }
                            None => Err("no data_dir; pcap capture unavailable".to_string()),
                        };
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::PcapExportStop { id: req_id } => {
                        let result = crate::pcap_writer::stop()
                            .map(|s| serde_json::json!({
                                "path": s.path.to_string_lossy(),
                                "bytes": s.bytes,
                                "records": s.records,
                            }))
                            .map_err(|e| e.to_string());
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::PcapExportRead { id: req_id, path, offset, len } => {
                        let result = read_capture_for_export(data_dir.as_deref(), &path, offset, len);
                        send_response(&mut stream, req_id, result);
                    }
                    ClientCmd::RefreshRateState { id: req_id } => {
                        send_response(&mut stream, req_id, crate::refresh::state());
                    }
                    ClientCmd::RefreshRateLock { id: req_id, hz } => {
                        send_response(&mut stream, req_id, crate::refresh::lock(hz));
                    }
                    ClientCmd::RefreshRateUnlock { id: req_id } => {
                        send_response(&mut stream, req_id, crate::refresh::unlock());
                    }
                    ClientCmd::RefreshRateSetLtpo { id: req_id, enabled } => {
                        send_response(&mut stream, req_id, crate::refresh::set_ltpo(enabled));
                    }
                    ClientCmd::PerfettoStart { id: req_id } => {
                        send_response(&mut stream, req_id, crate::perfetto::start());
                    }
                    ClientCmd::PerfettoStop { id: req_id } => {
                        send_response(&mut stream, req_id, crate::perfetto::stop());
                    }
                    ClientCmd::PerfettoStatus { id: req_id } => {
                        send_response(&mut stream, req_id, Ok::<_, String>(crate::perfetto::status()));
                    }
                    ClientCmd::PerfettoRead { id: req_id, path, offset, len } => {
                        send_response(&mut stream, req_id, read_trace_for_export(&path, offset, len));
                    }
                    ClientCmd::EventsSubscribe { id: req_id } => {
                        events_rx = Some(crate::events::global().subscribe());
                        log::info!("conn#{id}: events subscribed");
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"subscribed": true})),
                        );
                    }
                    ClientCmd::EventsUnsubscribe { id: req_id } => {
                        events_rx = None;
                        send_response(
                            &mut stream,
                            req_id,
                            Ok(serde_json::json!({"subscribed": false})),
                        );
                    }
                }
            }
            Ok(None) => {
                log::info!("conn#{id}: peer closed");
                break;
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::TimedOut => {
                // no frame ready — fall through to push
            }
            Err(e) => {
                log::warn!("conn#{id}: read error: {e}");
                break;
            }
        }

        if let Some(iv_ms) = subscribe_interval {
            let now = std::time::Instant::now();
            if now >= next_push {
                let snap = store.read();
                if let Err(e) = write_json(&mut stream, &SnapshotFrame::from(&snap)) {
                    log::warn!("conn#{id}: push failed: {e}");
                    break;
                }
                next_push = now + Duration::from_millis(iv_ms as u64);
            }
        }

        // Drain any pending DIAG indications and push them as separate
        // frames. Each indication is bounded payload (≲1 KB) so we
        // can flush them all in one tick without starving anything else.
        if let Some(ref rx) = diag_indication_rx {
            let mut should_drop = false;
            loop {
                match rx.try_recv() {
                    Ok(ind) => {
                        let frame = DaemonFrame::DiagIndication {
                            source: ind.source.to_string(),
                            ts_us: ind.ts_us,
                            payload: ind.payload,
                        };
                        if write_json(&mut stream, &frame).is_err() {
                            log::warn!("conn#{id}: diag indication push failed");
                            should_drop = true;
                            break;
                        }
                    }
                    Err(mpsc::TryRecvError::Empty) => break,
                    Err(mpsc::TryRecvError::Disconnected) => {
                        should_drop = true;
                        break;
                    }
                }
            }
            if should_drop {
                diag_indication_rx = None;
            }
        }

        // Drain pending DiagLogRecord pushes (signaling tab). Same fan-out
        // pattern as DiagIndication: per-connection mpsc; we walk it once
        // per tick. Records are small (decoded variant + raw payload), so
        // a flush-all-at-once is fine.
        if let Some(ref rx) = diag_log_rx {
            let mut should_drop = false;
            loop {
                match rx.try_recv() {
                    Ok(record) => {
                        let frame = DaemonFrame::DiagLogRecord { record };
                        if write_json(&mut stream, &frame).is_err() {
                            log::warn!("conn#{id}: diag_log_record push failed");
                            should_drop = true;
                            break;
                        }
                    }
                    Err(mpsc::TryRecvError::Empty) => break,
                    Err(mpsc::TryRecvError::Disconnected) => {
                        should_drop = true;
                        break;
                    }
                }
            }
            if should_drop {
                diag_log_rx = None;
            }
        }

        // Drain pending CellularEvent pushes (events tab). Same pattern
        // as DiagLogRecord — bounded payload, per-connection mpsc, flush
        // all queued events per tick.
        if let Some(ref rx) = events_rx {
            let mut should_drop = false;
            loop {
                match rx.try_recv() {
                    Ok(event) => {
                        let frame = DaemonFrame::CellularEvent { event };
                        if write_json(&mut stream, &frame).is_err() {
                            log::warn!("conn#{id}: cellular_event push failed");
                            should_drop = true;
                            break;
                        }
                    }
                    Err(mpsc::TryRecvError::Empty) => break,
                    Err(mpsc::TryRecvError::Disconnected) => {
                        should_drop = true;
                        break;
                    }
                }
            }
            if should_drop {
                events_rx = None;
            }
        }
    }

    log::info!("conn#{id}: done");
}

/// Wipe every `*.log` entry under both candidate logtap dirs.
///
/// The app drives the "Clear all logs" UI button, but it can only unlink
/// inside its own filesDir. Files left under `/data/local/tmp/openmonitor`
/// from a previous shell-mode run carry the `shell_data_file` SELinux type
/// and `untrusted_app` is denied unlink against them. This handler runs in
/// the daemon (root in libsu mode, shell uid in adb mode); both contexts
/// can finish the cleanup that the app started.
fn clear_all_log_segments() -> u32 {
    let candidates = [
        std::path::PathBuf::from("/data/data/com.cloudorz.openmonitor/files/logs"),
        std::path::PathBuf::from("/data/local/tmp/openmonitor/logs"),
    ];
    let mut removed = 0u32;
    for dir in candidates {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) == Some("log") {
                if std::fs::remove_file(&path).is_ok() {
                    removed += 1;
                }
            }
        }
    }
    removed
}

/// Per-chunk read cap (256 KiB raw). Hex-encoding doubles this to 512 KiB,
/// which leaves comfortable headroom under the 1 MiB [`MAX_FRAME_BYTES`]
/// frame limit for the JSON envelope. The App requests successive chunks.
const MAX_EXPORT_CHUNK_BYTES: u32 = 256 * 1024;

/// Read one chunk of a finished `.pcap` for [`ClientCmd::PcapExportRead`].
///
/// Security: only files directly under `<data_dir>/captures/` with a
/// `.pcap` extension are readable. Without this an App (talking to a
/// root-launched daemon) could read any file on the device. We compare
/// canonicalized paths so `..` traversal can't escape the captures dir.
///
/// Returns the slice `[offset, offset+len)` (clamped to EOF) plus the total
/// file `size` so the caller knows when to stop.
fn read_capture_for_export(
    data_dir: Option<&std::path::Path>,
    path: &str,
    offset: u64,
    len: u32,
) -> Result<serde_json::Value, String> {
    let data_dir = data_dir.ok_or_else(|| "no data_dir; pcap read unavailable".to_string())?;
    let captures_dir = data_dir.join("captures");
    let canon_captures = std::fs::canonicalize(&captures_dir)
        .map_err(|e| format!("captures dir unavailable: {e}"))?;

    let requested = std::path::Path::new(path);
    if requested.extension().and_then(|s| s.to_str()) != Some("pcap") {
        return Err("refused: not a .pcap file".to_string());
    }
    let canon_req = std::fs::canonicalize(requested)
        .map_err(|e| format!("capture not found: {e}"))?;
    if !canon_req.starts_with(&canon_captures) {
        return Err("refused: path outside captures dir".to_string());
    }
    read_export_chunk(&canon_req, offset, len)
}

/// Read one chunk of a finished Perfetto trace for [`ClientCmd::PerfettoRead`].
/// Same arbitrary-file-read guard as [`read_capture_for_export`]: only
/// `openmonitor-*.perfetto-trace` directly under the perfetto trace dir.
fn read_trace_for_export(path: &str, offset: u64, len: u32) -> Result<serde_json::Value, String> {
    let canon = std::fs::canonicalize(path).map_err(|e| format!("trace not found: {e}"))?;
    if !crate::perfetto::is_our_trace(&canon) {
        return Err("refused: not an OpenMonitor perfetto trace".to_string());
    }
    read_export_chunk(&canon, offset, len)
}

/// Slice `[offset, offset+len)` of an already-validated file, hex-encoded.
fn read_export_chunk(canon_req: &std::path::Path, offset: u64, len: u32) -> Result<serde_json::Value, String> {
    use std::io::{Read, Seek, SeekFrom};

    let total = std::fs::metadata(canon_req)
        .map_err(|e| format!("stat failed: {e}"))?
        .len();

    let want = len.min(MAX_EXPORT_CHUNK_BYTES) as usize;
    let mut file = std::fs::File::open(canon_req).map_err(|e| format!("open failed: {e}"))?;
    let mut buf = vec![0u8; want];
    let read = if offset >= total {
        0
    } else {
        file.seek(SeekFrom::Start(offset)).map_err(|e| format!("seek failed: {e}"))?;
        let mut filled = 0usize;
        // read_exact can short-read at EOF; loop until buffer full or EOF.
        while filled < want {
            match file.read(&mut buf[filled..]) {
                Ok(0) => break,
                Ok(n) => filled += n,
                Err(e) => return Err(format!("read failed: {e}")),
            }
        }
        filled
    };

    Ok(serde_json::json!({
        "path": canon_req.to_string_lossy(),
        "size": total,
        "offset": offset,
        "data_hex": encode_hex_lower(&buf[..read]),
    }))
}

/// Continuous lowercase hex (no separators) for byte transport over IPC.
/// `hex` is only a dev-dependency, and the existing `hex()` helper inserts
/// spaces — neither fits a compact file dump, so we encode inline.
fn encode_hex_lower(bytes: &[u8]) -> String {
    const LUT: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(LUT[(b >> 4) as usize] as char);
        out.push(LUT[(b & 0x0f) as usize] as char);
    }
    out
}

// ---- framing ---------------------------------------------------------------

/// Read one hello frame, capped at [`HANDSHAKE_MAX_FRAME_BYTES`] and
/// bounded by the absolute `deadline`. A timeout here aborts the
/// connection, so losing a partial frame doesn't matter.
fn read_handshake_frame(stream: &mut TcpStream, deadline: Instant) -> io::Result<Option<Vec<u8>>> {
    let mut len_buf = [0u8; 4];
    match read_exact_until(stream, &mut len_buf, deadline) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e),
    }
    let len = u32::from_be_bytes(len_buf) as usize;
    if len > HANDSHAKE_MAX_FRAME_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("handshake frame too large: {len} > {HANDSHAKE_MAX_FRAME_BYTES}"),
        ));
    }
    let mut buf = vec![0u8; len];
    read_exact_until(stream, &mut buf, deadline)?;
    Ok(Some(buf))
}

/// `read_exact` whose total wait is bounded by `deadline` rather than by a
/// per-`recv` timeout.
fn read_exact_until(stream: &mut TcpStream, buf: &mut [u8], deadline: Instant) -> io::Result<()> {
    let mut filled = 0;
    while filled < buf.len() {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(io::Error::new(io::ErrorKind::TimedOut, "handshake deadline exceeded"));
        }
        stream.set_read_timeout(Some(remaining))?;
        match stream.read(&mut buf[filled..]) {
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(n) => filled += n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => return Err(e),
        }
    }
    Ok(())
}

/// Resumable post-auth frame reader. The connection runs with a 50 ms read
/// timeout; with plain `read_exact` a timeout mid-frame would discard the
/// bytes already consumed and desynchronise the stream. Here partial frames
/// stay buffered until the rest arrives.
struct FrameReader {
    buf: Vec<u8>,
    scratch: Vec<u8>,
}

impl FrameReader {
    fn new() -> Self {
        Self { buf: Vec::new(), scratch: vec![0u8; 64 * 1024] }
    }

    /// Next complete frame. Returns a buffered one without touching the
    /// stream; otherwise does at most one `read`. `Ok(None)` = clean EOF
    /// between frames; `WouldBlock` / `TimedOut` = no complete frame yet.
    fn next_frame<S: Read>(&mut self, stream: &mut S) -> io::Result<Option<Vec<u8>>> {
        if let Some(frame) = self.take()? {
            return Ok(Some(frame));
        }
        match stream.read(&mut self.scratch) {
            Ok(0) if self.buf.is_empty() => Ok(None),
            Ok(0) => Err(io::Error::new(io::ErrorKind::UnexpectedEof, "peer closed mid-frame")),
            Ok(n) => {
                self.buf.extend_from_slice(&self.scratch[..n]);
                match self.take()? {
                    Some(frame) => Ok(Some(frame)),
                    None => Err(io::ErrorKind::WouldBlock.into()),
                }
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => Err(io::ErrorKind::WouldBlock.into()),
            Err(e) => Err(e),
        }
    }

    /// Pop one complete frame from the buffer, if any.
    fn take(&mut self) -> io::Result<Option<Vec<u8>>> {
        if self.buf.len() < 4 {
            return Ok(None);
        }
        let len = u32::from_be_bytes([self.buf[0], self.buf[1], self.buf[2], self.buf[3]]) as usize;
        if len > MAX_FRAME_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("frame too large: {len} > {MAX_FRAME_BYTES}"),
            ));
        }
        if self.buf.len() < 4 + len {
            return Ok(None);
        }
        let frame = self.buf[4..4 + len].to_vec();
        self.buf.drain(..4 + len);
        Ok(Some(frame))
    }
}

/// Stream wrapper that latches the first write error and fails every later
/// write immediately, so the many fire-and-forget `write_json` /
/// `send_response` call sites can't keep writing into a desynchronised
/// stream; the main loop checks [`StickyWriteError::failed`] and closes.
struct StickyWriteError<S> {
    inner: S,
    failed: bool,
}

impl<S> StickyWriteError<S> {
    fn new(inner: S) -> Self {
        Self { inner, failed: false }
    }

    fn failed(&self) -> bool {
        self.failed
    }

    fn latch<T>(&mut self, r: io::Result<T>) -> io::Result<T> {
        if let Err(e) = &r {
            if e.kind() != io::ErrorKind::Interrupted {
                self.failed = true;
            }
        }
        r
    }
}

impl<S: Read> Read for StickyWriteError<S> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.inner.read(buf)
    }
}

impl<S: Write> Write for StickyWriteError<S> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if self.failed {
            return Err(io::Error::new(io::ErrorKind::BrokenPipe, "earlier write failed"));
        }
        let r = self.inner.write(buf);
        self.latch(r)
    }

    fn flush(&mut self) -> io::Result<()> {
        if self.failed {
            return Err(io::Error::new(io::ErrorKind::BrokenPipe, "earlier write failed"));
        }
        let r = self.inner.flush();
        self.latch(r)
    }
}

fn write_frame<S: Write>(stream: &mut S, payload: &[u8]) -> io::Result<()> {
    if payload.len() > MAX_FRAME_BYTES {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "outbound frame too large"));
    }
    let len = (payload.len() as u32).to_be_bytes();
    stream.write_all(&len)?;
    stream.write_all(payload)?;
    stream.flush()
}

fn write_json<S: Write, T: Serialize>(stream: &mut S, value: &T) -> io::Result<()> {
    let bytes = serde_json::to_vec(value).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    write_frame(stream, &bytes)
}

// ---- wire types ------------------------------------------------------------

/// Raw JSON wrapper for the client's first frame, captured before we know
/// whether it's a `hello` or anything else. Unknown fields (e.g. a v6
/// client's `client_nonce`) are ignored so the version check can answer.
#[derive(Debug, Deserialize)]
struct HelloFrame {
    cmd: String,
    proto_version: u32,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
enum ClientCmd {
    Ping,
    Subscribe {
        #[serde(default)]
        interval_ms: Option<u32>,
    },
    Unsubscribe,
    WatchdogStart,
    WatchdogStop,
    WatchdogStatus,
    Exit,
    SetTopics {
        #[serde(default)]
        thermal_zones: Option<bool>,
        #[serde(default)]
        proc_top: Option<bool>,
        #[serde(default)]
        threads_pid: Option<i32>,
    },
    /// Which collectors this connection needs (see [`crate::activity`]).
    /// Absent `subsystems` resets to "everything".
    SetInterest {
        #[serde(default)]
        subsystems: Option<Vec<String>>,
    },
    /// Screen interactivity as seen by the app (see module docs).
    SetScreen {
        on: bool,
    },
    ProcList {
        #[serde(default)]
        id: Option<u64>,
        #[serde(default)]
        filter: Option<String>,
        #[serde(default)]
        sort: Option<String>,
        #[serde(default)]
        limit: Option<u32>,
    },
    ProcDetail { id: u64, pid: i32 },
    ProcThreads { id: u64, pid: i32 },
    ProcKill { id: u64, pid: i32 },
    SetBatteryRecording { enabled: bool },
    GetBatteryRecording { id: u64 },
    ClearBatteryHistory { id: u64 },
    /// Wipe every log segment on disk across both candidate dirs (root
    /// `<filesDir>/logs` and shell `/data/local/tmp/openmonitor/logs`).
    /// The app cannot do this itself: even when unix permissions allow it,
    /// SELinux blocks `untrusted_app` from unlinking `shell_data_file`
    /// entries left over from a previous shell-mode run. Daemon is root
    /// (or shell, in which case the shell-path entries match its own
    /// fcontext) so it can finish the job.
    ClearAllLogs { id: u64 },
    /// Update the daemon-side logtap minimum priority. Scale: 0=V, 1=D,
    /// 2=I, 3=W, 4=E. The app pushes its persisted preference here on
    /// every successful connect so a daemon restart re-syncs from the
    /// app's source of truth instead of starting at the hard-coded WARN
    /// default.
    SetLogLevel { priority: u8 },
    /// Probe whether the cellular DIAG subsystem is reachable. Lazy-
    /// initialises the QRTR session on first call and caches the
    /// result for subsequent IPC clients. Reply payload describes
    /// which QMI services (NAS / DMS / …) the modem currently
    /// announces.
    DiagStatus { id: u64 },
    /// Issue a one-shot QMI query. `service` is one of `nas` / `dms`;
    /// `message` is a daemon-side mnemonic (e.g. `signal_info`,
    /// `ids`, `band_capabilities`). See `diag::json` for the schema.
    DiagQuery { id: u64, service: String, message: String },
    /// Subscribe to NAS indication push frames. After a successful
    /// reply this connection will start receiving `diag_indication`
    /// frames pushed asynchronously by the daemon (sig_info /
    /// sys_info / serving_system / rf_band). Idempotent —
    /// re-subscribing replaces the existing receiver.
    DiagSubscribe { id: u64 },
    /// Stop pushing indications to this connection. Pending in-flight
    /// frames may still arrive briefly after the response.
    DiagUnsubscribe { id: u64 },
    /// Tear down DIAG sockets and re-bind to whatever NAS/DMS ports
    /// the kernel name service currently announces. Use after the
    /// modem resets (App detects via repeated query failures).
    /// Subscribers need to re-issue `diag_subscribe` afterwards.
    DiagRefresh { id: u64 },
    /// Subscribe to the `DiagLogRecord` push stream (signaling tab).
    /// On success the daemon starts pushing `diag_log_record` frames
    /// onto this connection from the global
    /// [`crate::diag_log_stream`] bus. Idempotent — re-subscribing
    /// replaces the existing receiver.
    ///
    /// `live`: when true (default), skip the 256-frame replay buffer so
    /// the client only receives frames that arrive *after* the subscribe.
    /// Used by the App so opening the Signaling tab doesn't backfill
    /// records from "before the user got there".
    DiagLogStreamSubscribe {
        id: u64,
        #[serde(default = "default_live_true")]
        live: bool,
    },
    /// Stop pushing `diag_log_record` frames to this connection.
    DiagLogStreamUnsubscribe { id: u64 },
    /// Ask the DCI client to tear down its current diag-router session
    /// and re-run the full init handshake (clear-mask → SWITCH_LOGGING
    /// → DCI register → SET_MASK). Used by the App's "refresh" button
    /// when another DIAG consumer has hijacked the
    /// MD session and the modem stops pushing frames to us.
    DiagLogStreamReinit { id: u64 },
    /// Begin capturing every `DiagLogRecord` published on the global
    /// bus into a libpcap classic file (LINKTYPE_RAW, GSMTAP-over-UDP/4729).
    /// Daemon-side singleton — Start while a previous capture is still
    /// running returns an error. Reply payload: `{ "path": "<absolute path>" }`.
    PcapExportStart { id: u64 },
    /// Stop the active capture, flush, and return totals. Reply payload:
    /// `{ "path": "...", "bytes": N, "records": M }`.
    PcapExportStop { id: u64 },
    /// Read a finished capture file back over the socket so the App can
    /// re-home it into public Downloads. The daemon writes captures under
    /// its own `data_dir`, which the unprivileged App can't reach in ADB
    /// mode (SELinux) — streaming the bytes through the existing IPC
    /// channel is the only transport that works in both root and shell
    /// modes. The path is validated to live under `<data_dir>/captures/`
    /// and end in `.pcap` so a compromised App can't turn the (possibly
    /// root) daemon into an arbitrary-file-read oracle.
    ///
    /// Chunked: each call returns the slice `[offset, offset+len)` because
    /// the IPC frame layer caps a single frame at 1 MiB and hex doubles the
    /// payload — the App loops until `offset + chunk.len()` reaches `size`.
    /// Reply payload: `{ "path": "...", "size": <total>, "offset": N,
    /// "data_hex": "<this chunk>" }`.
    PcapExportRead { id: u64, path: String, offset: u64, len: u32 },
    /// Refresh-rate panel state. Reply: `{ "vendor": "oplus"|"vivo"|"generic",
    /// "current_hz_x100": N, "rates": [60, 120], "locked_hz": N|null,
    /// "ltpo": bool|null }` (`ltpo` null = no vendor LTPO control).
    RefreshRateState { id: u64 },
    /// Pin the display to `hz` (settings + SF backdoor / vivo rms). Replies
    /// with the new state.
    RefreshRateLock { id: u64, hz: u32 },
    /// Undo [`ClientCmd::RefreshRateLock`]. Replies with the new state.
    RefreshRateUnlock { id: u64 },
    /// OPlus / vivo LTPO (adaptive refresh) on/off. Replies with the new state.
    RefreshRateSetLtpo { id: u64, enabled: bool },
    /// Start a `/system/bin/perfetto` system trace. Reply: `{ "path": "..." }`.
    PerfettoStart { id: u64 },
    /// Stop and finalize the trace. Reply: `{ "path": "...", "bytes": N }`.
    /// Blocks until perfetto flushes (bounded at 15 s).
    PerfettoStop { id: u64 },
    /// Reply: `{ "recording": bool, "elapsed_ms": N? }`.
    PerfettoStatus { id: u64 },
    /// Chunked read-back of a finished trace, same reply shape as
    /// [`ClientCmd::PcapExportRead`]. Only `openmonitor-*.perfetto-trace`
    /// under the perfetto trace dir is readable.
    PerfettoRead { id: u64, path: String, offset: u64, len: u32 },
    /// Subscribe to the `CellularEvent` push stream (events tab). On
    /// success the daemon starts pushing `cellular_event` frames onto
    /// this connection from [`crate::events`]. Idempotent.
    EventsSubscribe { id: u64 },
    /// Stop pushing `cellular_event` frames to this connection.
    EventsUnsubscribe { id: u64 },
}

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum DaemonFrame {
    AuthOk {
        version: u32,
        daemon_version: String,
        git_commit: String,
        runner: String,
        launcher: String,
        pid: u32,
        start_time_ms: u64,
    },
    /// `code` is [`FAIL_REJECTED`] or [`FAIL_PROTOCOL`]; version / commit
    /// let the app tell a stale daemon from a current one that refuses it.
    AuthFail {
        code: String,
        reason: String,
        daemon_version: String,
        git_commit: String,
    },
    Pong,
    WatchdogStatus { running: bool },
    Error { code: i32, msg: String },
    Response {
        id: u64,
        ok: bool,
        #[serde(skip_serializing_if = "Option::is_none")]
        data: Option<serde_json::Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        err: Option<String>,
    },
    DiagIndication {
        source: String,
        ts_us: u64,
        payload: serde_json::Value,
    },
    /// Push frame for one decoded DIAG log packet (signaling tab).
    /// `record` is the full canonical [`crate::diag_log::DiagLogRecord`]
    /// shape — the app deserializes it directly.
    DiagLogRecord {
        record: crate::diag_log::DiagLogRecord,
    },
    /// Push frame for one high-level cellular event (events tab).
    /// `event` is the full [`crate::events::CellularEvent`] shape.
    CellularEvent {
        event: crate::events::CellularEvent,
    },
}

#[derive(Debug, Serialize)]
struct SnapshotFrame<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    #[serde(flatten)]
    data: &'a SnapshotData,
}

impl<'a> From<&'a SnapshotData> for SnapshotFrame<'a> {
    fn from(data: &'a SnapshotData) -> Self {
        SnapshotFrame { kind: "snapshot", data }
    }
}

#[repr(i32)]
enum ErrorCode {
    BadRequest = 400,
}

fn send_response<S: Write, T: Serialize>(
    stream: &mut S,
    id: u64,
    result: Result<T, String>,
) {
    let frame = match result {
        Ok(data) => {
            let data_value = serde_json::to_value(&data).unwrap_or(serde_json::Value::Null);
            DaemonFrame::Response { id, ok: true, data: Some(data_value), err: None }
        }
        Err(msg) => DaemonFrame::Response { id, ok: false, data: None, err: Some(msg) },
    };
    if let Err(e) = write_json(stream, &frame) {
        log::warn!("response id={id} write failed: {e}");
    }
}

/// Default for [`ClientCmd::DiagLogStreamSubscribe::live`] — true so older
/// app builds (which don't yet send the field) keep getting replay; the
/// modern App opts in to live-only by sending `live: true` explicitly.
fn default_live_true() -> bool {
    true
}

#[cfg(test)]
mod contract_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    /// Yields its chunks one `read` at a time, then `WouldBlock` once
    /// drained — like the 50 ms post-auth read timeout firing mid-frame.
    struct Trickle {
        chunks: Vec<Vec<u8>>,
        eof: bool,
    }

    impl Read for Trickle {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if self.chunks.is_empty() {
                return if self.eof { Ok(0) } else { Err(io::ErrorKind::WouldBlock.into()) };
            }
            let chunk = self.chunks.remove(0);
            buf[..chunk.len()].copy_from_slice(&chunk);
            Ok(chunk.len())
        }
    }

    fn framed(payload: &[u8]) -> Vec<u8> {
        let mut v = (payload.len() as u32).to_be_bytes().to_vec();
        v.extend_from_slice(payload);
        v
    }

    fn is_pending(r: &io::Result<Option<Vec<u8>>>) -> bool {
        matches!(r, Err(e) if e.kind() == io::ErrorKind::WouldBlock)
    }

    #[test]
    fn frame_reader_survives_timeouts_mid_frame() {
        let a = framed(br#"{"cmd":"ping"}"#);
        let b = framed(br#"{"cmd":"unsubscribe"}"#);
        let mut both = a.clone();
        both.extend_from_slice(&b);
        // Split inside the header, inside the payload, and across frames.
        let mut s = Trickle {
            chunks: vec![both[..2].to_vec(), both[2..9].to_vec(), both[9..].to_vec()],
            eof: false,
        };
        let mut r = FrameReader::new();
        assert!(is_pending(&r.next_frame(&mut s)));
        assert!(is_pending(&r.next_frame(&mut s)));
        assert_eq!(r.next_frame(&mut s).unwrap().unwrap(), &a[4..]);
        // Second frame was already buffered by the same read.
        assert_eq!(r.next_frame(&mut s).unwrap().unwrap(), &b[4..]);
        assert!(is_pending(&r.next_frame(&mut s)));
    }

    #[test]
    fn set_interest_parses_with_and_without_subsystems() {
        let cmd: ClientCmd =
            serde_json::from_str(r#"{"cmd":"set_interest","subsystems":["fps","cpu"]}"#).unwrap();
        match cmd {
            ClientCmd::SetInterest { subsystems } => {
                let (mask, _) = activity::interest::parse(subsystems.as_deref());
                assert_eq!(mask, activity::interest::FPS | activity::interest::CPU);
            }
            other => panic!("unexpected {other:?}"),
        }
        // No field → everything (backward-compatible default).
        let cmd: ClientCmd = serde_json::from_str(r#"{"cmd":"set_interest"}"#).unwrap();
        match cmd {
            ClientCmd::SetInterest { subsystems } => {
                assert_eq!(activity::interest::parse(subsystems.as_deref()).0, activity::interest::ALL);
            }
            other => panic!("unexpected {other:?}"),
        }
    }

    #[test]
    fn set_screen_parses() {
        let cmd: ClientCmd = serde_json::from_str(r#"{"cmd":"set_screen","on":false}"#).unwrap();
        assert!(matches!(cmd, ClientCmd::SetScreen { on: false }));
        let cmd: ClientCmd = serde_json::from_str(r#"{"cmd":"set_screen","on":true}"#).unwrap();
        assert!(matches!(cmd, ClientCmd::SetScreen { on: true }));
    }

    #[test]
    fn frame_reader_eof_and_oversize() {
        let mut s = Trickle { chunks: vec![], eof: true };
        assert_eq!(FrameReader::new().next_frame(&mut s).unwrap(), None);

        let mut s = Trickle { chunks: vec![vec![0, 0, 0, 5, b'x']], eof: true };
        let mut r = FrameReader::new();
        assert!(is_pending(&r.next_frame(&mut s)));
        assert_eq!(r.next_frame(&mut s).unwrap_err().kind(), io::ErrorKind::UnexpectedEof);

        let too_big = ((MAX_FRAME_BYTES + 1) as u32).to_be_bytes().to_vec();
        let mut s = Trickle { chunks: vec![too_big], eof: false };
        assert_eq!(FrameReader::new().next_frame(&mut s).unwrap_err().kind(), io::ErrorKind::InvalidData);
    }

    struct FailingWriter {
        writes: usize,
    }

    impl Write for FailingWriter {
        fn write(&mut self, _buf: &[u8]) -> io::Result<usize> {
            self.writes += 1;
            Err(io::ErrorKind::WouldBlock.into())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn sticky_write_error_latches() {
        let mut s = StickyWriteError::new(FailingWriter { writes: 0 });
        assert!(!s.failed());
        assert!(write_json(&mut s, &DaemonFrame::Pong).is_err());
        assert!(s.failed());
        assert!(write_json(&mut s, &DaemonFrame::Pong).is_err());
        // The second write never reached the (possibly blocking) socket.
        assert_eq!(s.inner.writes, 1);
    }

    fn loopback_pair() -> (TcpStream, TcpStream) {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        let (server, _) = l.accept().unwrap();
        (client, server)
    }

    #[test]
    fn handshake_frame_size_capped() {
        let (mut client, mut server) = loopback_pair();
        client.write_all(&((HANDSHAKE_MAX_FRAME_BYTES + 1) as u32).to_be_bytes()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        let err = read_handshake_frame(&mut server, deadline).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    }

    #[test]
    fn handshake_deadline_is_absolute() {
        let (mut client, mut server) = loopback_pair();
        // Trickle bytes faster than any per-read timeout would catch.
        let writer = thread::spawn(move || {
            let _ = client.write_all(&100u32.to_be_bytes());
            for _ in 0..20 {
                thread::sleep(Duration::from_millis(50));
                if client.write_all(b"x").is_err() {
                    break;
                }
            }
        });
        let start = Instant::now();
        let deadline = start + Duration::from_millis(300);
        let err = read_handshake_frame(&mut server, deadline).unwrap_err();
        assert!(matches!(err.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock));
        assert!(start.elapsed() < Duration::from_millis(600));
        drop(server);
        writer.join().unwrap();
    }

    fn test_info() -> DaemonInfo {
        DaemonInfo {
            daemon_version: "1.2.3",
            git_commit: "abc1234",
            runner: "shell",
            launcher: "adb",
            pid: 1,
            start_time_ms: 0,
        }
    }

    fn hello_frame(version: u32) -> Vec<u8> {
        let body = format!(r#"{{"cmd":"hello","proto_version":{version}}}"#);
        let mut v = (body.len() as u32).to_be_bytes().to_vec();
        v.extend_from_slice(body.as_bytes());
        v
    }

    fn read_client_frame(client: &mut TcpStream) -> serde_json::Value {
        let mut len = [0u8; 4];
        client.read_exact(&mut len).unwrap();
        let mut body = vec![0u8; u32::from_be_bytes(len) as usize];
        client.read_exact(&mut body).unwrap();
        serde_json::from_slice(&body).unwrap()
    }

    #[test]
    fn hello_accepts_current_version_only() {
        let deadline = || Instant::now() + Duration::from_secs(2);
        let (mut client, mut server) = loopback_pair();
        client.write_all(&hello_frame(PROTOCOL_VERSION)).unwrap();
        assert_eq!(perform_hello(&mut server, deadline()), Ok(()));

        let (mut client, mut server) = loopback_pair();
        client.write_all(&hello_frame(PROTOCOL_VERSION - 1)).unwrap();
        assert!(perform_hello(&mut server, deadline()).unwrap_err().contains("mismatch"));

        // A v6 client's hello (extra client_nonce) still gets a version answer.
        let (mut client, mut server) = loopback_pair();
        let body = br#"{"cmd":"hello","proto_version":6,"client_nonce":"00"}"#;
        client.write_all(&(body.len() as u32).to_be_bytes()).unwrap();
        client.write_all(body).unwrap();
        assert!(perform_hello(&mut server, deadline()).unwrap_err().contains("mismatch"));

        let (mut client, mut server) = loopback_pair();
        let body = br#"{"cmd":"ping"}"#;
        client.write_all(&(body.len() as u32).to_be_bytes()).unwrap();
        client.write_all(body).unwrap();
        assert!(perform_hello(&mut server, deadline()).is_err());
    }

    #[test]
    fn reject_delivers_auth_fail_despite_unread_hello() {
        let (mut client, mut server) = loopback_pair();
        // The client's hello sits unread in the server's receive queue.
        client.write_all(&hello_frame(PROTOCOL_VERSION)).unwrap();
        let t = thread::spawn(move || {
            reject(&mut server, &test_info(), FAIL_REJECTED, "uid 10555 is not the app".into());
        });
        let v = read_client_frame(&mut client);
        assert_eq!(v["type"], "auth_fail");
        assert_eq!(v["code"], FAIL_REJECTED);
        assert_eq!(v["reason"], "uid 10555 is not the app");
        assert_eq!(v["git_commit"], "abc1234");
        // Then a clean EOF, not a reset.
        let mut rest = Vec::new();
        assert_eq!(client.read_to_end(&mut rest).unwrap(), 0);
        drop(client);
        t.join().unwrap();
    }

    #[test]
    fn pending_handshake_cap() {
        let counter = Arc::new(AtomicUsize::new(0));
        let slots: Vec<_> = (0..MAX_PENDING_HANDSHAKES)
            .map(|_| PendingHandshake::acquire(&counter).unwrap())
            .collect();
        assert!(PendingHandshake::acquire(&counter).is_none());
        drop(slots);
        assert_eq!(counter.load(Ordering::Acquire), 0);
        assert!(PendingHandshake::acquire(&counter).is_some());
    }
}
