//! Peer-UID authorisation for the loopback TCP listener.
//!
//! The kernel attributes every TCP socket to its owner uid in
//! `/proc/net/tcp{,6}`. After `accept()` we look up the *client's* socket
//! row (local = peer `ip:port`, remote = our `127.0.0.1:9876`), read its
//! uid, and only let the connection proceed when [`PeerPolicy`] trusts it.
//! Rejected peers are told why (`auth_fail`, see `ipc::serve`).
//!
//! Allowed peers:
//!
//! * the OpenMonitor app — compared by app id (`uid % 100000`) so secondary
//!   users / work profiles of the same install match. The app id is only
//!   trusted ("crowned") after the APK that PackageManager installed for
//!   `com.cloudorz.openmonitor` proved to be signed by the certificate baked
//!   into the daemon ([`crate::auth`], [`crate::apk_sign`]). A different app
//!   that took over the package name (ours uninstalled, theirs installed with
//!   another key) is rejected. There is no debug `applicationIdSuffix`, so
//!   one package name covers every build type; debug and release builds
//!   differ in the expected certificate instead.
//! * uid 0 — root already has more privilege than the daemon exposes;
//!   this is also adbd under `adb root`.
//! * the daemon's own uid — in shell mode this is 2000, which is what
//!   `adb forward` connections from `scripts/daemon-tail.py` /
//!   `scripts/smoke_phase2b.py` arrive as (adbd runs as shell). A *root*
//!   daemon deliberately does not accept shell: that would let any
//!   Shizuku-authorised app escalate to root. Use `adb root` or the shell
//!   daemon for host-side tooling against a root daemon.
//!
//! Crowning runs at startup, again (rate limited) when an unknown uid
//! connects — e.g. the app was reinstalled and got a new uid — and whenever
//! the crowned APK file has disappeared (app updated or uninstalled). An
//! update keeps the uid and the signing certificate, so it simply re-crowns.
//!
//! Lookups that fail (row gone, `/proc` unreadable, `pm` failing, APK
//! unreadable or unsigned) fail closed.

use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::time::{Duration, Instant};

use crate::apk_sign;

pub const APP_PACKAGE: &str = "com.cloudorz.openmonitor";

/// Android multi-user stride: `uid = user_id * 100000 + app_id`.
const PER_USER_RANGE: u32 = 100_000;

/// Don't re-run crowning (which spawns `pm`) more often than this when an
/// unknown uid knocks — e.g. after the app was reinstalled and got a new uid
/// while the daemon kept running.
const RESOLVE_RETRY: Duration = Duration::from_secs(10);

/// Shorter retry while nothing is crowned at all (e.g. `pm` was not ready
/// when the daemon started), so the app isn't locked out for long.
const UNCROWNED_RETRY: Duration = Duration::from_secs(2);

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

/// App id and base APK path of `pkg` from `pm list packages -f -U <pkg>`
/// output: `package:<apk path>=<pkg> uid:<uid>[,<uid>...]`. The path may
/// itself contain `=` (`/data/app/~~AbC==/<pkg>-XyZ==/base.apk`), but a
/// package name can't, so split at the last one. `pm` filters by substring,
/// so the name must be matched exactly here.
pub fn parse_pm_list_entry(text: &str, pkg: &str) -> Option<(u32, PathBuf)> {
    text.lines().find_map(|line| {
        let mut f = line.split_whitespace();
        let (path, name) = f.next()?.strip_prefix("package:")?.rsplit_once('=')?;
        if name != pkg || !path.starts_with('/') {
            return None;
        }
        let uids = f.find_map(|t| t.strip_prefix("uid:"))?;
        let uid = uids.split(',').next()?.trim().parse::<u32>().ok()?;
        Some((uid % PER_USER_RANGE, PathBuf::from(path)))
    })
}

fn resolve_package() -> Result<(u32, PathBuf), String> {
    // One `pm` call yields uid and path together, so they describe the same
    // install. Works as root and as shell.
    let (out, _) = crate::subproc::run(
        &["pm", "list", "packages", "-f", "-U", APP_PACKAGE],
        Duration::from_secs(5),
    );
    parse_pm_list_entry(&String::from_utf8_lossy(&out), APP_PACKAGE)
        .ok_or_else(|| format!("{APP_PACKAGE} is not installed (or `pm` failed)"))
}

/// The app id we trust, and the APK whose signature earned that trust.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Crown {
    app_id: u32,
    apk: PathBuf,
}

/// Resolve the package and verify its installed APK against `expected`.
fn crown(expected: &[[u8; 32]]) -> Result<Crown, String> {
    if expected.is_empty() {
        return Err("daemon was built without OPENMONITOR_SIGNER_SHA256 and cannot verify the app".into());
    }
    let (app_id, apk) = resolve_package()?;
    let signers = apk_sign::read_signers_from_path(&apk)
        .map_err(|e| format!("{}: {e}", apk.display()))?;
    apk_sign::verify(&signers, expected).map_err(|e| format!("signature mismatch: {e}"))?;
    Ok(Crown { app_id, apk })
}

/// Accept-loop policy. Owned by the single listener thread, so no locking.
pub struct PeerPolicy {
    own_uid: u32,
    expected: &'static [[u8; 32]],
    crown: Option<Crown>,
    /// Why the last crowning attempt failed (reported to rejected peers).
    crown_error: String,
    last_attempt: Instant,
}

impl PeerPolicy {
    pub fn new(expected: &'static [[u8; 32]]) -> Self {
        let own_uid = unsafe { libc::getuid() };
        if expected.is_empty() {
            log::error!(
                "peer_uid: !!! built without OPENMONITOR_SIGNER_SHA256 — the {APP_PACKAGE} \
                 app can NOT be verified and will be rejected; only uid 0 / {own_uid} may connect"
            );
        } else {
            let list: Vec<String> = expected.iter().map(|d| apk_sign::hex(d)).collect();
            log::info!("peer_uid: expected signer sha256 {}", list.join(","));
        }
        let mut p = Self {
            own_uid,
            expected,
            crown: None,
            crown_error: String::new(),
            last_attempt: Instant::now(),
        };
        p.recrown();
        p
    }

    fn recrown(&mut self) {
        self.last_attempt = Instant::now();
        match crown(self.expected) {
            Ok(c) => {
                if self.crown.as_ref() != Some(&c) {
                    log::info!(
                        "peer_uid: {APP_PACKAGE} verified — app_id={} apk={} (own uid={})",
                        c.app_id,
                        c.apk.display(),
                        self.own_uid
                    );
                }
                self.crown = Some(c);
                self.crown_error.clear();
            }
            Err(e) => {
                log::error!("peer_uid: not trusting {APP_PACKAGE}: {e}");
                self.crown = None;
                self.crown_error = e;
            }
        }
    }

    /// Decide whether a connection from `uid` may proceed. `Err` carries the
    /// reason reported to the peer.
    pub fn check(&mut self, uid: u32) -> Result<(), String> {
        if uid == 0 || uid == self.own_uid {
            return Ok(());
        }
        let app_id = uid % PER_USER_RANGE;
        // Some(still installed?) when `uid` is the crowned app.
        let crowned = self.crown.as_ref().filter(|c| c.app_id == app_id).map(|c| c.apk.is_file());
        match crowned {
            Some(true) => return Ok(()),
            Some(false) => {
                // Updated (new install dir) or uninstalled since we verified.
                // Re-verify before trusting the uid again. Not rate limited:
                // only the uid trusted a moment ago gets here.
                log::info!("peer_uid: verified APK is gone (update/uninstall?) — re-verifying");
                self.recrown();
            }
            None => {
                let retry = if self.crown.is_some() { RESOLVE_RETRY } else { UNCROWNED_RETRY };
                if self.last_attempt.elapsed() >= retry {
                    self.recrown();
                }
            }
        }
        verdict(uid, self.crown.as_ref().map(|c| c.app_id), &self.crown_error)
    }
}

/// Decision for a uid other than 0 / our own, given the crowned app id (if
/// any) and the reason the last crowning failed.
pub fn verdict(uid: u32, crowned_app_id: Option<u32>, crown_error: &str) -> Result<(), String> {
    match crowned_app_id {
        Some(id) if id == uid % PER_USER_RANGE => Ok(()),
        Some(_) => Err(format!("uid {uid} is not the {APP_PACKAGE} app")),
        None => Err(format!("{APP_PACKAGE} not verified: {crown_error}")),
    }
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
    fn pm_list_entry_exact_match_and_multi_user() {
        let text = "package:/data/app/~~x==/com.cloudorz.openmonitor.evil-y==/base.apk=com.cloudorz.openmonitor.evil uid:10555\n\
                    package:/data/app/~~AbC==/com.cloudorz.openmonitor-XyZ==/base.apk=com.cloudorz.openmonitor uid:10234,1010234\n";
        assert_eq!(
            parse_pm_list_entry(text, APP_PACKAGE),
            Some((
                10234,
                PathBuf::from("/data/app/~~AbC==/com.cloudorz.openmonitor-XyZ==/base.apk")
            ))
        );
        assert_eq!(
            parse_pm_list_entry("package:/data/app/a/base.apk=com.cloudorz.openmonitor uid:1010042\n", APP_PACKAGE),
            Some((10042, PathBuf::from("/data/app/a/base.apk")))
        );
        // No uid, no path, relative path, or `pm` error text.
        assert_eq!(parse_pm_list_entry("package:/data/app/a/base.apk=com.cloudorz.openmonitor\n", APP_PACKAGE), None);
        assert_eq!(parse_pm_list_entry("package:com.cloudorz.openmonitor uid:10042\n", APP_PACKAGE), None);
        assert_eq!(parse_pm_list_entry("package:base.apk=com.cloudorz.openmonitor uid:10042\n", APP_PACKAGE), None);
        assert_eq!(parse_pm_list_entry("Error: something\n", APP_PACKAGE), None);
    }

    #[test]
    fn verdict_policy() {
        // Crowned app id, any user.
        assert!(verdict(10234, Some(10234), "").is_ok());
        assert!(verdict(1010234, Some(10234), "").is_ok());
        // Other apps (and shell, for a root daemon) are rejected.
        assert!(verdict(10555, Some(10234), "").is_err());
        assert!(verdict(2000, Some(10234), "").is_err());
        // Nothing crowned (unverified / wrong signer) fails closed, with the reason.
        let err = verdict(10234, None, "signature mismatch").unwrap_err();
        assert!(err.contains("signature mismatch"));
    }
}
