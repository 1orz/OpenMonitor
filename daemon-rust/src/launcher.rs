//! Best-effort detection of how the daemon was started.
//!
//! `getuid()` only tells us root vs shell — we want to distinguish
//! Shizuku / real `adb shell` / KernelSU `sui` / various root providers,
//! because the user-facing UI lies about it today (the App side only
//! remembers which button the user clicked, not the actual transport).
//!
//! We sample three signals, all readable while the daemon still has its
//! original parent (i.e. before `daemonize()`):
//!
//! 1. `/proc/<getppid()>/cmdline` — names the immediate launcher process
//! 2. `/proc/self/environ`        — Shizuku's UserService injects
//!                                   `SHIZUKU_VERSION` / `SHIZUKU_*` envs
//! 3. supplementary groups        — real `adb shell` carries 3009
//!                                   (readproc), `sui` strips it
//!
//! The classification is pragmatic, not exhaustive. If signals conflict
//! we prefer the most user-meaningful label (Shizuku-on-sui still reports
//! as `shizuku` because that's what the user installed; the underlying
//! sui transport will already show up in the supp-groups warning logged
//! from `main.rs`).
//!
//! Output values match the strings consumed by the App side
//! `DaemonStatus.launcher` field:
//!
//!   "libsu" | "kernelsu" | "magisk" | "root"
//!   "shizuku" | "adb" | "sui" | "shell"

use std::fs;

#[derive(Debug, Clone, Copy)]
pub struct LauncherSignals<'a> {
    pub uid: u32,
    pub ppid: i32,
    pub parent_cmdline: &'a str,
    pub environ: &'a str,
    pub supplementary_groups: &'a [u32],
}

/// Read all signals on the calling thread. Must run before `daemonize()`
/// because the double-fork reparents us to PID 1, destroying the parent
/// cmdline signal.
pub fn read_signals() -> OwnedSignals {
    let uid = unsafe { libc::getuid() };
    let ppid = unsafe { libc::getppid() };
    let parent_cmdline = fs::read_to_string(format!("/proc/{ppid}/cmdline"))
        .unwrap_or_default()
        .replace('\0', " ")
        .trim()
        .to_string();
    let environ = fs::read_to_string("/proc/self/environ")
        .unwrap_or_default()
        .replace('\0', "\n");
    let groups = read_supplementary_groups();
    OwnedSignals {
        uid,
        ppid,
        parent_cmdline,
        environ,
        supplementary_groups: groups,
    }
}

pub struct OwnedSignals {
    pub uid: u32,
    pub ppid: i32,
    pub parent_cmdline: String,
    pub environ: String,
    pub supplementary_groups: Vec<u32>,
}

impl OwnedSignals {
    pub fn as_view(&self) -> LauncherSignals<'_> {
        LauncherSignals {
            uid: self.uid,
            ppid: self.ppid,
            parent_cmdline: &self.parent_cmdline,
            environ: &self.environ,
            supplementary_groups: &self.supplementary_groups,
        }
    }
}

/// Classify by signals. Pure function — easy to unit-test.
pub fn classify(s: LauncherSignals<'_>) -> &'static str {
    if s.uid == 0 {
        return classify_root(&s);
    }
    if s.uid == 2000 {
        return classify_shell(&s);
    }
    "unknown"
}

fn classify_root(s: &LauncherSignals<'_>) -> &'static str {
    let p = s.parent_cmdline.to_ascii_lowercase();
    // Magisk's daemon is `magiskd`. libsu spawns through it on Magisk.
    if p.contains("magiskd") || s.environ.contains("MAGISK_") {
        return "magisk";
    }
    // KernelSU root: `ksud` daemon, or env keyword.
    if p.contains("ksud") || p.contains("kernelsu") || s.environ.contains("KSU_") {
        return "kernelsu";
    }
    // libsu commonly spawns via `app_process` started from system_server
    // or directly from the App's libsu init helper. Hard to fingerprint
    // reliably without a positive marker — fall back to the bucket name.
    if p.contains("libsu") {
        return "libsu";
    }
    "root"
}

fn classify_shell(s: &LauncherSignals<'_>) -> &'static str {
    // Shizuku UserService injects env vars into spawned child processes —
    // most reliable signal we have for Shizuku, even when Shizuku itself
    // is running on top of sui.
    if s.environ.contains("SHIZUKU_") {
        return "shizuku";
    }
    let p = s.parent_cmdline.to_ascii_lowercase();
    if p.contains("shizuku") {
        return "shizuku";
    }

    // KernelSU's `sui` shell shim leaves either `sui` or `ksud` in the
    // parent cmdline AND strips supplementary groups (so 3009/readproc
    // is missing). Either signal alone is suggestive; together they're
    // conclusive.
    let has_readproc = s.supplementary_groups.contains(&3009);
    if p.contains("sui") || p.contains("ksud") {
        return "sui";
    }

    // Real `adb shell` keeps the full Android shell group set, which
    // includes 3009 (readproc). Empty groups under uid 2000 with no
    // matched parent cmdline is the canonical "sui-like wrapper" pattern.
    if has_readproc {
        return "adb";
    }
    if s.supplementary_groups.is_empty() {
        // Stripped groups but no specific signal — most likely a sui-style
        // wrapper we don't recognize.
        return "sui";
    }
    "shell"
}

fn read_supplementary_groups() -> Vec<u32> {
    let n = unsafe { libc::getgroups(0, std::ptr::null_mut()) };
    if n <= 0 {
        return Vec::new();
    }
    let mut buf = vec![0 as libc::gid_t; n as usize];
    let n2 = unsafe { libc::getgroups(n, buf.as_mut_ptr()) };
    if n2 < 0 {
        return Vec::new();
    }
    buf.truncate(n2 as usize);
    buf.iter().map(|&g| g as u32).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn signals(
        uid: u32,
        parent_cmdline: &'static str,
        environ: &'static str,
        groups: &'static [u32],
    ) -> LauncherSignals<'static> {
        LauncherSignals {
            uid,
            ppid: 1,
            parent_cmdline,
            environ,
            supplementary_groups: groups,
        }
    }

    #[test]
    fn classifies_root_flavors() {
        assert_eq!(classify(signals(0, "magiskd", "", &[])), "magisk");
        assert_eq!(classify(signals(0, "ksud daemon", "", &[])), "kernelsu");
        assert_eq!(classify(signals(0, "system_server", "MAGISK_VER=27", &[])), "magisk");
        assert_eq!(classify(signals(0, "system_server", "", &[])), "root");
    }

    #[test]
    fn classifies_shell_flavors() {
        // Shizuku via env
        assert_eq!(
            classify(signals(2000, "app_process64 /system/bin", "SHIZUKU_VERSION=13", &[])),
            "shizuku",
        );
        // Shizuku via parent cmdline
        assert_eq!(
            classify(signals(2000, "shizuku_server", "", &[])),
            "shizuku",
        );
        // Real adb shell: full groups including readproc
        assert_eq!(
            classify(signals(2000, "/system/bin/sh", "", &[1004, 3009])),
            "adb",
        );
        // sui via parent cmdline
        assert_eq!(classify(signals(2000, "sui", "", &[])), "sui");
        assert_eq!(classify(signals(2000, "ksud su", "", &[])), "sui");
        // Mystery launcher with stripped groups: assume sui-like
        assert_eq!(classify(signals(2000, "/some/wrapper", "", &[])), "sui");
        // Mystery launcher with non-empty groups but no readproc
        assert_eq!(classify(signals(2000, "/some/wrapper", "", &[1004])), "shell");
    }

    #[test]
    fn unknown_uid_is_unknown() {
        assert_eq!(classify(signals(10240, "", "", &[])), "unknown");
    }
}
