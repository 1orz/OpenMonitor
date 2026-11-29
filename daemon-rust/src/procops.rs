//! Process / thread RPC handlers.
//!
//! These are the cold-path sibling of `collectors::proc_sampler`:
//! - `proc_list` / `proc_detail`: one-shot request/response queries for the
//!   in-app process manager and detail sheet. No CPU delta (cpu% is 0).
//! - `proc_threads`: synchronous 300 ms delta sample, same algorithm as the
//!   streaming thread sampler but blocking on the connection's handler
//!   thread.
//! - `proc_kill`: branch table is (daemon uid) × (target uid):
//!
//!     daemon=root, target=app     → SIGKILL (precise, single-pid)
//!     daemon=root, target=system  → SIGKILL
//!     daemon=shell, target=app    → `am force-stop <package>`
//!                                    (kernel blocks cross-uid signals from
//!                                    shell — even with Shizuku — so we route
//!                                    through ActivityManager which shell IS
//!                                    allowed to call via FORCE_STOP_PACKAGES)
//!     daemon=shell, target=system → SIGKILL (works only if target shares
//!                                    shell's uid, e.g. dumpsys subprocess);
//!                                    otherwise EPERM and we surface a clear
//!                                    "needs root" error
//!
//!   Root mode deliberately keeps raw SIGKILL for app processes too: it lets
//!   power users kill a single sub-process (`com.foo.bar:remote`) without
//!   tearing down the whole package, which `am force-stop` always does.

use std::collections::HashMap;
use std::fs;
use std::thread;
use std::time::Duration;

use serde::Serialize;

use crate::snapshot::ThreadEntry;

const THREAD_DELTA_INTERVAL: Duration = Duration::from_millis(300);

#[derive(Debug, Clone)]
pub struct ListParams {
    pub filter: String,
    pub sort: String,
    pub limit: usize,
}

#[derive(Debug, Serialize)]
pub struct ProcListEntry {
    pub pid: i32,
    pub ppid: i32,
    pub uid: i32,
    pub name: String,
    pub cmdline: String,
    pub rss_kb: i32,
    pub state: String,
    pub user: String,
}

#[derive(Debug, Serialize)]
pub struct ProcDetail {
    pub pid: i32,
    pub ppid: i32,
    pub uid: i32,
    pub name: String,
    pub cmdline: String,
    pub state: String,
    pub rss_kb: i32,
    pub vm_swap_kb: i32,
    pub cpus_allowed_list: String,
    pub voluntary_ctxt_switches: i64,
    pub nonvoluntary_ctxt_switches: i64,
    pub oom_adj: i32,
    pub oom_score: i32,
    pub oom_score_adj: i32,
    pub cgroup: String,
}

pub fn proc_list(params: &ListParams) -> Vec<ProcListEntry> {
    let mut out: Vec<ProcListEntry> = Vec::with_capacity(128);
    let Ok(rd) = fs::read_dir("/proc") else { return out };

    for entry in rd.flatten() {
        let Ok(name) = entry.file_name().into_string() else { continue };
        let Ok(pid) = name.parse::<i32>() else { continue };
        let Some(info) = read_proc_list_entry(pid) else { continue };

        // Android app uids start at 10000 (AID_APP_START).
        if params.filter == "app" && info.uid < 10_000 { continue; }
        out.push(info);
    }

    match params.sort.as_str() {
        "mem" => out.sort_by(|a, b| b.rss_kb.cmp(&a.rss_kb)),
        "name" => out.sort_by(|a, b| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase())),
        "pid" => out.sort_by_key(|p| p.pid),
        // "cpu" — we don't sample a delta in the cold path, so there's no
        // useful ordering; fall back to RSS so the result is deterministic.
        _ => out.sort_by(|a, b| b.rss_kb.cmp(&a.rss_kb)),
    }

    if params.limit > 0 && out.len() > params.limit {
        out.truncate(params.limit);
    }
    out
}

pub fn proc_detail(pid: i32) -> Option<ProcDetail> {
    let stat_text = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let stat = parse_stat(&stat_text)?;
    let status_text = fs::read_to_string(format!("/proc/{pid}/status")).ok().unwrap_or_default();
    let parsed = parse_status(&status_text);
    let cmdline = fs::read_to_string(format!("/proc/{pid}/cmdline"))
        .unwrap_or_default()
        .replace('\0', " ")
        .trim()
        .to_string();
    let cgroup = fs::read_to_string(format!("/proc/{pid}/cgroup"))
        .unwrap_or_default()
        .trim()
        .to_string();
    let oom_adj = read_i32_file(&format!("/proc/{pid}/oom_adj"));
    let oom_score = read_i32_file(&format!("/proc/{pid}/oom_score"));
    let oom_score_adj = read_i32_file(&format!("/proc/{pid}/oom_score_adj"));

    Some(ProcDetail {
        pid,
        ppid: stat.ppid,
        uid: parsed.uid,
        name: stat.comm,
        cmdline,
        state: stat.state.to_string(),
        rss_kb: parsed.rss_kb,
        vm_swap_kb: parsed.vm_swap_kb,
        cpus_allowed_list: parsed.cpus_allowed_list,
        voluntary_ctxt_switches: parsed.voluntary_ctxt_switches,
        nonvoluntary_ctxt_switches: parsed.nonvoluntary_ctxt_switches,
        oom_adj,
        oom_score,
        oom_score_adj,
        cgroup,
    })
}

pub fn proc_threads(pid: i32) -> Vec<ThreadEntry> {
    let before = read_all_thread_ticks(pid);
    if before.is_empty() { return Vec::new(); }
    thread::sleep(THREAD_DELTA_INTERVAL);
    let after = read_all_thread_ticks(pid);
    let delta_interval_ticks = clock_ticks_per_interval(THREAD_DELTA_INTERVAL);

    let mut out = Vec::with_capacity(after.len());
    for (tid, (comm, ticks_after, last_cpu)) in &after {
        let before_ticks = before.get(tid).map(|v| v.1).unwrap_or(*ticks_after);
        let delta = ticks_after.saturating_sub(before_ticks);
        let cpu_pct_x10 = if delta_interval_ticks == 0 { 0 } else {
            ((delta * 1000) / delta_interval_ticks).min(i32::MAX as u64) as i32
        };
        let affinity = read_affinity(pid, *tid);
        out.push(ThreadEntry {
            tid: *tid,
            name: comm.clone(),
            cpu_pct_x10,
            last_cpu: *last_cpu,
            affinity,
        });
    }
    out.sort_by(|a, b| b.cpu_pct_x10.cmp(&a.cpu_pct_x10));
    out
}

/// Linux/Android FIRST_APPLICATION_UID — anything at or above this is an
/// installed app, anything below is a system / native uid (root, system,
/// shell, radio, ...).
const FIRST_APP_UID: i32 = 10_000;
/// `am force-stop` returns immediately. The actual process death happens
/// asynchronously through ActivityManager; this is the longest we wait
/// before declaring failure.
const AM_KILL_VERIFY_DELAY: Duration = Duration::from_millis(200);
const AM_TIMEOUT: Duration = Duration::from_secs(3);

pub fn proc_kill(pid: i32) -> Result<serde_json::Value, String> {
    // Root mode keeps raw SIGKILL even for app processes — preserves the
    // surgical "kill this exact pid, leave the package's other processes
    // alone" behavior some power users rely on. Shell mode has no choice
    // but to route apps through `am force-stop` because the kernel won't
    // let it signal across uid boundaries.
    let daemon_is_root = unsafe { libc::geteuid() } == 0;

    let status_text = fs::read_to_string(format!("/proc/{pid}/status"))
        .map_err(|e| format!("read /proc/{pid}/status: {e}"))?;
    let uid = parse_status(&status_text).uid;
    if uid < 0 {
        return Err(format!("could not parse uid for pid {pid}"));
    }

    if uid >= FIRST_APP_UID && !daemon_is_root {
        kill_app_process(pid)
    } else {
        kill_system_process(pid)
    }
}

/// App process branch: route through `am force-stop` so shell uid can kill
/// across uid boundaries, and so we get full ActivityManager teardown.
fn kill_app_process(pid: i32) -> Result<serde_json::Value, String> {
    let cmdline = fs::read_to_string(format!("/proc/{pid}/cmdline"))
        .map_err(|e| format!("read /proc/{pid}/cmdline: {e}"))?;
    // /proc/<pid>/cmdline is NUL-separated; first segment is the process name.
    // App service processes look like "com.foo.bar:remote" — strip the suffix
    // because `am force-stop` operates on packages, not process names. This
    // also means killing one process of an app kills *all* of its processes,
    // which matches the user's expectation when they hit "kill" on a process
    // they recognize as belonging to a known app.
    let process_name = cmdline.split('\0').next().unwrap_or("").trim();
    let pkg = process_name.split(':').next().unwrap_or("").trim();
    if pkg.is_empty() || !pkg.contains('.') {
        return Err(format!(
            "pid {pid} has app uid but cmdline {process_name:?} is not a package; \
             cannot route through am force-stop"
        ));
    }

    let (out, _) = crate::subproc::run(&["am", "force-stop", pkg], AM_TIMEOUT);
    // `am force-stop` exits 0 even on bogus input, so we verify by waiting
    // briefly and re-checking /proc.
    thread::sleep(AM_KILL_VERIFY_DELAY);
    if std::path::Path::new(&format!("/proc/{pid}")).exists() {
        return Err(format!(
            "am force-stop {pkg} did not terminate pid {pid}: {}",
            String::from_utf8_lossy(&out).trim()
        ));
    }
    Ok(serde_json::json!({
        "pid": pid,
        "method": "am force-stop",
        "package": pkg,
    }))
}

/// System / native process branch: `am` doesn't apply, only signals work.
/// Succeeds as root or when the target shares the daemon's uid.
fn kill_system_process(pid: i32) -> Result<serde_json::Value, String> {
    let rc = unsafe { libc::kill(pid as libc::pid_t, libc::SIGKILL) };
    if rc == 0 {
        return Ok(serde_json::json!({ "pid": pid, "method": "SIGKILL" }));
    }
    let err = std::io::Error::last_os_error();
    let errno = err.raw_os_error().unwrap_or(-1);
    if errno == libc::EPERM {
        Err(format!(
            "kill(pid={pid}, SIGKILL) denied (EPERM) — daemon needs root mode \
             to terminate system / native processes"
        ))
    } else {
        Err(format!("kill(pid={pid}, SIGKILL) failed errno={errno} ({err})"))
    }
}

// ---- helpers ----

fn read_proc_list_entry(pid: i32) -> Option<ProcListEntry> {
    let stat_text = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let stat = parse_stat(&stat_text)?;
    let status_text = fs::read_to_string(format!("/proc/{pid}/status")).ok().unwrap_or_default();
    let parsed = parse_status(&status_text);
    let user = android_user_label(parsed.uid);
    let cmdline = fs::read_to_string(format!("/proc/{pid}/cmdline"))
        .map(|s| s.replace('\0', " ").trim().to_string())
        .unwrap_or_default();
    Some(ProcListEntry {
        pid,
        ppid: stat.ppid,
        uid: parsed.uid,
        name: stat.comm,
        cmdline,
        rss_kb: parsed.rss_kb,
        state: stat.state.to_string(),
        user,
    })
}

fn android_user_label(uid: i32) -> String {
    if uid < 0 { return String::new(); }
    match uid {
        0 => "root".into(),
        1000 => "system".into(),
        1001 => "radio".into(),
        1002 => "bluetooth".into(),
        1003 => "graphics".into(),
        2000 => "shell".into(),
        _ if uid >= 10_000 => format!("u0_a{}", uid - 10_000),
        _ => format!("uid{uid}"),
    }
}

struct StatFields {
    comm: String,
    state: char,
    ppid: i32,
}

fn parse_stat(text: &str) -> Option<StatFields> {
    let lparen = text.find('(')?;
    let rparen = text.rfind(')')?;
    let comm = text.get(lparen + 1..rparen)?.to_string();
    let rest = text.get(rparen + 1..)?.trim_start();
    let mut it = rest.split_ascii_whitespace();
    let state_s = it.next()?;
    let state = state_s.chars().next().unwrap_or('?');
    let ppid: i32 = it.next()?.parse().ok()?;
    Some(StatFields { comm, state, ppid })
}

#[derive(Default)]
struct StatusFields {
    uid: i32,
    rss_kb: i32,
    vm_swap_kb: i32,
    cpus_allowed_list: String,
    voluntary_ctxt_switches: i64,
    nonvoluntary_ctxt_switches: i64,
}

fn parse_status(text: &str) -> StatusFields {
    let mut out = StatusFields { uid: -1, ..Default::default() };
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("Uid:") {
            if let Some(tok) = rest.split_ascii_whitespace().next() {
                out.uid = tok.parse().unwrap_or(-1);
            }
        } else if let Some(rest) = line.strip_prefix("VmRSS:") {
            if let Some(tok) = rest.split_ascii_whitespace().next() {
                out.rss_kb = tok.parse().unwrap_or(0);
            }
        } else if let Some(rest) = line.strip_prefix("VmSwap:") {
            if let Some(tok) = rest.split_ascii_whitespace().next() {
                out.vm_swap_kb = tok.parse().unwrap_or(0);
            }
        } else if let Some(rest) = line.strip_prefix("Cpus_allowed_list:") {
            out.cpus_allowed_list = rest.trim().to_string();
        } else if let Some(rest) = line.strip_prefix("voluntary_ctxt_switches:") {
            out.voluntary_ctxt_switches = rest.trim().parse().unwrap_or(0);
        } else if let Some(rest) = line.strip_prefix("nonvoluntary_ctxt_switches:") {
            out.nonvoluntary_ctxt_switches = rest.trim().parse().unwrap_or(0);
        }
    }
    out
}

fn read_i32_file(path: &str) -> i32 {
    fs::read_to_string(path)
        .ok()
        .and_then(|s| s.trim().parse().ok())
        .unwrap_or(0)
}

fn read_all_thread_ticks(pid: i32) -> HashMap<i32, (String, u64, i32)> {
    let mut out = HashMap::new();
    let Ok(rd) = fs::read_dir(format!("/proc/{pid}/task")) else { return out };
    for entry in rd.flatten() {
        let Ok(name) = entry.file_name().into_string() else { continue };
        let Ok(tid) = name.parse::<i32>() else { continue };
        let Ok(stat_text) = fs::read_to_string(format!("/proc/{pid}/task/{tid}/stat")) else { continue };
        let Some(parsed) = parse_thread_stat(&stat_text) else { continue };
        out.insert(tid, parsed);
    }
    out
}

fn parse_thread_stat(text: &str) -> Option<(String, u64, i32)> {
    let lparen = text.find('(')?;
    let rparen = text.rfind(')')?;
    let comm = text.get(lparen + 1..rparen)?.to_string();
    let rest = text.get(rparen + 1..)?.trim_start();
    let parts: Vec<&str> = rest.split_ascii_whitespace().collect();
    let utime: u64 = parts.get(11)?.parse().ok()?;
    let stime: u64 = parts.get(12)?.parse().ok()?;
    let last_cpu: i32 = parts.get(36).and_then(|s| s.parse().ok()).unwrap_or(-1);
    Some((comm, utime + stime, last_cpu))
}

fn read_affinity(pid: i32, tid: i32) -> String {
    let Ok(text) = fs::read_to_string(format!("/proc/{pid}/task/{tid}/status")) else {
        return String::new();
    };
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("Cpus_allowed_list:") {
            return rest.trim().to_string();
        }
    }
    String::new()
}

fn clock_ticks_per_interval(interval: Duration) -> u64 {
    let hz: i64 = unsafe { libc::sysconf(libc::_SC_CLK_TCK) };
    let hz = if hz <= 0 { 100 } else { hz as u64 };
    (hz * interval.as_millis() as u64 + 500) / 1000
}
