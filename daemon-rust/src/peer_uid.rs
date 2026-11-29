//! Peer-UID authorisation for the loopback TCP listener.
//!
//! The HMAC key in [`crate::auth`] ships inside a world-readable APK, so it
//! cannot tell the OpenMonitor app apart from any other installed app. The
//! kernel can: every TCP socket carries its owner uid in `/proc/net/tcp{,6}`.
//! After `accept()` we look up the *client's* socket row (local = peer
//! `ip:port`, remote = our `127.0.0.1:9876`), read its uid, and drop the
//! connection unless it belongs to us. HMAC still runs afterwards as a second
//! layer.
//!
//! Allowed peers:
//!
//! * the OpenMonitor app — compared by app id (`uid % 100000`) so secondary
//!   users / work profiles of the same install match. Resolved at start from
//!   `/data/system/packages.list` (root) or `pm list packages -U` (shell).
//!   There is no debug `applicationIdSuffix`, so one package name covers
//!   every build type.
//! * uid 0 — root already has more privilege than the daemon exposes;
//!   this is also adbd under `adb root`.
//! * the daemon's own uid — in shell mode this is 2000, which is what
//!   `adb forward` connections from `scripts/daemon-tail.py` /
//!   `scripts/smoke_phase2b.py` arrive as (adbd runs as shell). A *root*
//!   daemon deliberately does not accept shell: that would let any
//!   Shizuku-authorised app escalate to root. Use `adb root` or the shell
//!   daemon for host-side tooling against a root daemon.
//!
//! Lookups that fail (row gone, `/proc` unreadable) fail closed.

use std::net::{IpAddr, SocketAddr};
use std::time::{Duration, Instant};

pub const APP_PACKAGE: &str = "com.cloudorz.openmonitor";

/// Android multi-user stride: `uid = user_id * 100000 + app_id`.
const PER_USER_RANGE: u32 = 100_000;

/// Don't re-run package resolution (which may spawn `pm`) more often than
/// this when an unknown uid knocks — e.g. after the app was reinstalled and
/// got a new uid while the daemon kept running.
const RESOLVE_RETRY: Duration = Duration::from_secs(10);

/// Uid of the socket whose local endpoint is `peer` and remote endpoint is
/// `server`, read from `/proc/net/tcp6` then `/proc/net/tcp`.
pub fn peer_uid(peer: SocketAddr, server: SocketAddr) -> Option<u32> {
    ["/proc/net/tcp6", "/proc/net/tcp"].iter().find_map(|path| {
        let text = std::fs::read_to_string(path).ok()?;
        find_socket_uid(&text, peer, server)
    })
}

/// Pure parser for `/proc/net/tcp` / `/proc/net/tcp6` text, matching only
/// ESTABLISHED rows. Columns:
/// `sl local_address rem_address st tx:rx tr:tm retrnsmt uid ...`.
/// IPv4-mapped v6 addresses (Java sockets are dual-stack) are normalised
/// to v4 before comparing.
pub fn find_socket_uid(text: &str, local: SocketAddr, remote: SocketAddr) -> Option<u32> {
    let want_local = normalize(local);
    let want_remote = normalize(remote);
    text.lines().skip(1).find_map(|line| {
        let f: Vec<&str> = line.split_whitespace().collect();
        // Only ESTABLISHED (01) rows: time-wait / orphaned FIN_WAIT2
        // mini-sockets report uid 0, which would otherwise pass as root.
        if f.len() < 8 || f[3] != "01" {
            return None;
        }
        if parse_endpoint(f[1])? != want_local || parse_endpoint(f[2])? != want_remote {
            return None;
        }
        f[7].parse().ok()
    })
}

/// `0100007F:2694` or `0000000000000000FFFF00000100007F:2694`. The kernel
/// prints each 32-bit word of the address in host byte order and the port
/// in plain hex.
fn parse_endpoint(s: &str) -> Option<SocketAddr> {
    let (addr, port) = s.split_once(':')?;
    let port = u16::from_str_radix(port, 16).ok()?;
    let word = |chunk: &str| u32::from_str_radix(chunk, 16).ok().map(u32::to_ne_bytes);
    let ip = match addr.len() {
        8 => IpAddr::from(word(addr)?),
        32 => {
            let mut octets = [0u8; 16];
            for (i, out) in octets.chunks_mut(4).enumerate() {
                out.copy_from_slice(&word(addr.get(i * 8..i * 8 + 8)?)?);
            }
            IpAddr::from(octets)
        }
        _ => return None,
    };
    Some(normalize(SocketAddr::new(ip, port)))
}

fn normalize(a: SocketAddr) -> SocketAddr {
    match a.ip() {
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => SocketAddr::new(IpAddr::V4(v4), a.port()),
            None => a,
        },
        IpAddr::V4(_) => a,
    }
}

/// App id of `pkg` from `/data/system/packages.list`
/// (`<pkg> <uid> <debuggable> <data_dir> ...`). Exact name match.
pub fn parse_packages_list(text: &str, pkg: &str) -> Option<u32> {
    text.lines().find_map(|line| {
        let mut f = line.split_whitespace();
        if f.next()? != pkg {
            return None;
        }
        f.next()?.parse::<u32>().ok().map(|uid| uid % PER_USER_RANGE)
    })
}

/// App id of `pkg` from `pm list packages -U <pkg>` output
/// (`package:<pkg> uid:10234` or `uid:10234,1010234` on multi-user).
/// `pm` filters by substring, so the name must be matched exactly here.
pub fn parse_pm_list_uid(text: &str, pkg: &str) -> Option<u32> {
    text.lines().find_map(|line| {
        let mut f = line.split_whitespace();
        if f.next()?.strip_prefix("package:")? != pkg {
            return None;
        }
        let uids = f.find_map(|t| t.strip_prefix("uid:"))?;
        uids.split(',').next()?.trim().parse::<u32>().ok().map(|uid| uid % PER_USER_RANGE)
    })
}

fn resolve_app_id() -> Option<u32> {
    if let Some(id) = std::fs::read_to_string("/data/system/packages.list")
        .ok()
        .and_then(|t| parse_packages_list(&t, APP_PACKAGE))
    {
        return Some(id);
    }
    let (out, _) = crate::subproc::run(
        &["pm", "list", "packages", "-U", APP_PACKAGE],
        Duration::from_secs(5),
    );
    parse_pm_list_uid(&String::from_utf8_lossy(&out), APP_PACKAGE)
}

/// Accept-loop policy. Owned by the single listener thread, so no locking.
pub struct PeerPolicy {
    own_uid: u32,
    app_id: Option<u32>,
    last_resolve: Instant,
}

impl PeerPolicy {
    pub fn new() -> Self {
        let own_uid = unsafe { libc::getuid() };
        let app_id = resolve_app_id();
        match app_id {
            Some(id) => log::info!("peer_uid: {APP_PACKAGE} app_id={id}, own uid={own_uid}"),
            None => log::error!(
                "peer_uid: could not resolve uid of {APP_PACKAGE}; only uid 0 / {own_uid} \
                 may connect until it resolves"
            ),
        }
        Self { own_uid, app_id, last_resolve: Instant::now() }
    }

    /// Check a connecting socket's uid. Retries package resolution (rate
    /// limited) on a miss so an app reinstall doesn't lock the app out.
    pub fn allows(&mut self, uid: u32) -> bool {
        if is_allowed(uid, self.own_uid, self.app_id) {
            return true;
        }
        if self.last_resolve.elapsed() >= RESOLVE_RETRY {
            self.last_resolve = Instant::now();
            let fresh = resolve_app_id();
            if fresh.is_some() && fresh != self.app_id {
                log::info!("peer_uid: {APP_PACKAGE} app_id re-resolved {:?} → {fresh:?}", self.app_id);
                self.app_id = fresh;
            }
        }
        is_allowed(uid, self.own_uid, self.app_id)
    }
}

impl Default for PeerPolicy {
    fn default() -> Self {
        Self::new()
    }
}

pub fn is_allowed(uid: u32, own_uid: u32, app_id: Option<u32>) -> bool {
    uid == 0 || uid == own_uid || app_id == Some(uid % PER_USER_RANGE)
}

#[cfg(test)]
mod tests {
    use super::*;

    // Little-endian host (arm64 / x86_64) rendering, as the kernel prints it.
    const TCP6: &str = "\
  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0000000000000000FFFF00000100007F:2694 0000000000000000FFFF00000100007F:C350 01 00000000:00000000 00:00000000 00000000  2000        0 1111 1 0000000000000000 20 4 30 10 -1
   1: 0000000000000000FFFF00000100007F:C350 0000000000000000FFFF00000100007F:2694 01 00000000:00000000 00:00000000 00000000 10234        0 2222 1 0000000000000000 20 4 30 10 -1
   2: 00000000000000000000000001000000:1F90 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 3333 1 0000000000000000 100 0 0 10 0
";

    const TCP4: &str = "\
  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0100007F:2694 00000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 100 1 0000000000000000 100 0 0 10 0
   1: 0100007F:2694 0100007F:D431 01 00000000:00000000 00:00000000 00000000  2000        0 101 1 0000000000000000 20 4 30 10 -1
   2: 0100007F:D431 0100007F:2694 01 00000000:00000000 00:00000000 00000000 1010777        0 102 1 0000000000000000 20 4 30 10 -1
   3: 0100007F:D431 08080808:2694 01 00000000:00000000 00:00000000 00000000 10666        0 103 1 0000000000000000 20 4 30 10 -1
";

    fn sa(s: &str) -> SocketAddr {
        s.parse().unwrap()
    }

    #[cfg(target_endian = "little")]
    #[test]
    fn finds_client_row_in_tcp6_v4_mapped() {
        // Client 127.0.0.1:50000 → daemon 127.0.0.1:9876. The daemon's own
        // accepted row (local port 9876) must not match.
        assert_eq!(find_socket_uid(TCP6, sa("127.0.0.1:50000"), sa("127.0.0.1:9876")), Some(10234));
    }

    #[cfg(target_endian = "little")]
    #[test]
    fn finds_client_row_in_tcp4() {
        assert_eq!(find_socket_uid(TCP4, sa("127.0.0.1:54321"), sa("127.0.0.1:9876")), Some(1010777));
    }

    #[cfg(target_endian = "little")]
    #[test]
    fn ignores_rows_with_other_endpoints() {
        // Same local port but a different remote host must not match.
        assert_eq!(find_socket_uid(TCP4, sa("127.0.0.1:54321"), sa("8.8.8.8:9999")), None);
        assert_eq!(find_socket_uid(TCP4, sa("127.0.0.1:1"), sa("127.0.0.1:9876")), None);
        assert_eq!(find_socket_uid("", sa("127.0.0.1:1"), sa("127.0.0.1:9876")), None);
    }

    #[cfg(target_endian = "little")]
    #[test]
    fn ignores_non_established_rows() {
        // Orphaned FIN_WAIT2 / TIME_WAIT mini-sockets print uid 0.
        let text = "header\n   0: 0100007F:D431 0100007F:2694 05 00000000:00000000 00:00000000 00000000     0        0 0 3 0000000000000000\n";
        assert_eq!(find_socket_uid(text, sa("127.0.0.1:54321"), sa("127.0.0.1:9876")), None);
    }

    #[test]
    fn tolerates_garbage_rows() {
        let text = "header\n 0: zz:zz yy:yy 01 a b c 10000\n 1: 0100007F short\n";
        assert_eq!(find_socket_uid(text, sa("127.0.0.1:1"), sa("127.0.0.1:2")), None);
    }

    #[test]
    fn packages_list_exact_match() {
        let text = "com.cloudorz.openmonitor.evil 10555 0 /data/user/0/x default:targetSdkVersion=34 3003\n\
                    com.cloudorz.openmonitor 1010234 1 /data/user/10/com.cloudorz.openmonitor default 3003\n";
        assert_eq!(parse_packages_list(text, APP_PACKAGE), Some(10234));
        assert_eq!(parse_packages_list("other 10001 0 /x\n", APP_PACKAGE), None);
    }

    #[test]
    fn pm_list_exact_match_and_multi_user() {
        let text = "package:com.cloudorz.openmonitor.evil uid:10555\n\
                    package:com.cloudorz.openmonitor uid:10234,1010234\n";
        assert_eq!(parse_pm_list_uid(text, APP_PACKAGE), Some(10234));
        assert_eq!(parse_pm_list_uid("package:com.cloudorz.openmonitor uid:10042\n", APP_PACKAGE), Some(10042));
        assert_eq!(parse_pm_list_uid("package:com.cloudorz.openmonitor\n", APP_PACKAGE), None);
    }

    #[test]
    fn policy() {
        // Root daemon: app (any user), root; not shell, not other apps.
        assert!(is_allowed(10234, 0, Some(10234)));
        assert!(is_allowed(1010234, 0, Some(10234)));
        assert!(is_allowed(0, 0, Some(10234)));
        assert!(!is_allowed(2000, 0, Some(10234)));
        assert!(!is_allowed(10555, 0, Some(10234)));
        // Shell daemon: adb-forward peers (shell) are accepted.
        assert!(is_allowed(2000, 2000, Some(10234)));
        // Unresolved app id fails closed for apps.
        assert!(!is_allowed(10234, 2000, None));
    }
}
