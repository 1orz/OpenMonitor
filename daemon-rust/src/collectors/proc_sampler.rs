//! Process / thread sampler thread.
//!
//! Runs separately from the 500 ms `om-sampler` because `/proc` enumeration
//! is expensive (100+ pids × several small reads each). Stays parked while
//! both the `proc_top` and `threads_pid` topics are off — we only burn CPU
//! when a consumer is actually subscribed.
//!
//! Cadence: 1 Hz. The delta-based CPU percentage needs two samples over a
//! known interval, and 1 s is a reasonable balance between responsiveness
//! and cost. Thread sampling uses a tighter 300 ms delta because the thread
//! overlay is interactive and needs faster convergence.

use std::collections::HashMap;
use std::fs;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::activity::{interest, Activity};
use crate::snapshot::{ProcEntry, SnapshotStore, ThreadEntry, TopicStore};

/// Cap on the streamed `proc_top` list. This feeds BOTH the full process
/// manager screen (which shows the whole list with live CPU%) and the
/// overlays — so it must be sized for the manager, not the overlay. Each
/// overlay caps the list further on its own side (FloatMonitorService → 20,
/// Overview → top-5). Matches the `proc_list` RPC's default limit of 200.
/// The sampler already enumerates every pid; this only bounds how many rows
/// are serialised per tick.
const TOP_N: usize = 200;

const PROC_SAMPLE_INTERVAL: Duration = Duration::from_millis(1000);
const THREAD_DELTA_INTERVAL: Duration = Duration::from_millis(300);

pub fn run(store: SnapshotStore, topics: TopicStore, activity: Activity, exit_flag: Arc<AtomicBool>) {
    // Previous tick's CPU ticks per pid, so we can compute `cpu_pct_x10` as
    // a delta across the whole sampling interval rather than a raw count.
    let mut prev_cpu: HashMap<i32, u64> = HashMap::new();
    let mut prev_total_ticks: u64 = 0;
    let ncpu = num_online_cpus().max(1) as u64;

    while !exit_flag.load(Ordering::Acquire) {
        // Topics are daemon-global and outlive the connection that set
        // them, so also park while nobody is looking (no client / screen
        // off) or no client declared interest in process data.
        let gen = activity.generation();
        let looking = activity.view().active_for(interest::PROC);
        if !topics.any_active() || !looking {
            store.update(|snap| {
                snap.procs.top.clear();
                snap.procs.threads.clear();
                snap.procs.threads_of = 0;
            });
            if looking {
                // Park until a `set_topics` call wakes us. Worst case we miss
                // an exit signal by up to 2 s, which is fine for shutdown.
                let _ = topics.wait_for_change(Duration::from_secs(2));
            } else {
                // Client / screen / interest changes wake us; topic changes
                // are picked up on the next slice.
                let _ = activity.wait_since(gen, Duration::from_secs(2), &exit_flag);
            }
            // Fresh CPU deltas after a pause, not one spanning the gap.
            prev_cpu.clear();
            prev_total_ticks = 0;
            continue;
        }

        let total_now = read_total_cpu_ticks().unwrap_or(prev_total_ticks);
        let total_delta = total_now.saturating_sub(prev_total_ticks).max(1);

        let top_list = if topics.proc_top() {
            sample_top_n(TOP_N, &mut prev_cpu, total_delta, ncpu)
        } else {
            prev_cpu.clear();
            Vec::new()
        };

        let threads_pid = topics.threads_pid();
        let threads_list = if threads_pid > 0 {
            sample_threads(threads_pid)
        } else {
            Vec::new()
        };

        store.update(|snap| {
            snap.procs.top = top_list;
            snap.procs.threads_of = threads_pid;
            snap.procs.threads = threads_list;
        });

        prev_total_ticks = total_now;
        thread::sleep(PROC_SAMPLE_INTERVAL);
    }
}

// ---- process enumeration ----

fn sample_top_n(
    n: usize,
    prev_cpu: &mut HashMap<i32, u64>,
    total_delta: u64,
    ncpu: u64,
) -> Vec<ProcEntry> {
    let mut entries: Vec<ProcEntry> = Vec::with_capacity(64);
    let Ok(rd) = fs::read_dir("/proc") else { return Vec::new(); };
    let mut seen: HashMap<i32, u64> = HashMap::with_capacity(prev_cpu.len());

    for entry in rd.flatten() {
        let Ok(name) = entry.file_name().into_string() else { continue };
        let Ok(pid) = name.parse::<i32>() else { continue };
        let Some(proc) = read_proc_entry(pid, prev_cpu, total_delta, ncpu, &mut seen) else { continue };
        entries.push(proc);
    }

    // Replace prev table with what we saw this round so dead pids don't linger.
    prev_cpu.clear();
    prev_cpu.extend(seen);

    entries.sort_by(|a, b| b.cpu_pct_x10.cmp(&a.cpu_pct_x10).then(b.rss_kb.cmp(&a.rss_kb)));
    entries.truncate(n);
    entries
}

fn read_proc_entry(
    pid: i32,
    prev_cpu: &HashMap<i32, u64>,
    total_delta: u64,
    ncpu: u64,
    seen: &mut HashMap<i32, u64>,
) -> Option<ProcEntry> {
    let stat_text = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let parsed = parse_stat(&stat_text)?;
    seen.insert(pid, parsed.ticks);

    let prev = prev_cpu.get(&pid).copied().unwrap_or(parsed.ticks);
    let delta = parsed.ticks.saturating_sub(prev);
    // cpu_pct_x10 normalised to one core: (delta / total_delta) × 100 × 10
    // × ncpu — total_delta is aggregated across all cores in /proc/stat.
    let cpu_pct_x10 = if total_delta == 0 { 0 } else {
        ((delta * 1000 * ncpu) / total_delta).min(i32::MAX as u64) as i32
    };

    let status_text = fs::read_to_string(format!("/proc/{pid}/status")).ok().unwrap_or_default();
    let (uid, rss_kb) = parse_status_uid_rss(&status_text);
    let cmdline = read_cmdline(pid);

    Some(ProcEntry {
        pid,
        ppid: parsed.ppid,
        uid,
        name: parsed.comm,
        cmdline,
        cpu_pct_x10,
        rss_kb,
        state: parsed.state.to_string(),
    })
}

/// Reads `/proc/[pid]/cmdline` and returns the concatenated arguments.
/// `\0` separators are replaced with spaces and trailing `\0` trimmed, so
/// the result is a regular display string.
fn read_cmdline(pid: i32) -> String {
    fs::read_to_string(format!("/proc/{pid}/cmdline"))
        .map(|s| s.replace('\0', " ").trim().to_string())
        .unwrap_or_default()
}

struct StatFields {
    comm: String,
    state: char,
    ppid: i32,
    ticks: u64,
}

/// Parses `/proc/[pid]/stat`. The format is whitespace-delimited except
/// `comm` which is parenthesised and may contain spaces, so we split around
/// the final `)`.
fn parse_stat(text: &str) -> Option<StatFields> {
    let lparen = text.find('(')?;
    let rparen = text.rfind(')')?;
    let comm = text.get(lparen + 1..rparen)?.to_string();
    let rest = text.get(rparen + 1..)?.trim_start();
    let mut it = rest.split_ascii_whitespace();
    let state_s = it.next()?;
    let state = state_s.chars().next().unwrap_or('?');
    let ppid: i32 = it.next()?.parse().ok()?;
    // Skip pgrp (3), session (4), tty_nr (5), tpgid (6), flags (7),
    // minflt (8), cminflt (9), majflt (10), cmajflt (11) — that's 9 fields.
    for _ in 0..9 { it.next()?; }
    let utime: u64 = it.next()?.parse().ok()?;
    let stime: u64 = it.next()?.parse().ok()?;
    Some(StatFields { comm, state, ppid, ticks: utime + stime })
}

fn parse_status_uid_rss(text: &str) -> (i32, i32) {
    let mut uid = -1i32;
    let mut rss_kb = 0i32;
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("Uid:") {
            // "Real Eff SavedSet FS" — first is the real uid.
            if let Some(tok) = rest.split_ascii_whitespace().next() {
                uid = tok.parse().unwrap_or(-1);
            }
        } else if let Some(rest) = line.strip_prefix("VmRSS:") {
            if let Some(tok) = rest.split_ascii_whitespace().next() {
                rss_kb = tok.parse().unwrap_or(0);
            }
        }
    }
    (uid, rss_kb)
}

fn read_total_cpu_ticks() -> Option<u64> {
    let text = fs::read_to_string("/proc/stat").ok()?;
    let first = text.lines().next()?;
    // "cpu  user nice system idle iowait irq softirq steal guest guest_nice"
    let mut it = first.split_ascii_whitespace();
    if it.next()? != "cpu" { return None; }
    let sum: u64 = it.take(10).filter_map(|t| t.parse::<u64>().ok()).sum();
    Some(sum)
}

fn num_online_cpus() -> usize {
    fs::read_to_string("/sys/devices/system/cpu/online")
        .ok()
        .and_then(|s| parse_cpu_online(s.trim()))
        .unwrap_or(1)
}

fn parse_cpu_online(spec: &str) -> Option<usize> {
    // Format: "0-7" or "0,2,4-7" etc.
    let mut total = 0usize;
    for part in spec.split(',') {
        if let Some((a, b)) = part.split_once('-') {
            let (a, b) = (a.parse::<usize>().ok()?, b.parse::<usize>().ok()?);
            total += b.saturating_sub(a) + 1;
        } else if part.parse::<usize>().is_ok() {
            total += 1;
        }
    }
    if total == 0 { None } else { Some(total) }
}

// ---- thread enumeration ----

fn sample_threads(pid: i32) -> Vec<ThreadEntry> {
    let before = read_all_thread_ticks(pid);
    if before.is_empty() { return Vec::new(); }
    thread::sleep(THREAD_DELTA_INTERVAL);
    let after = read_all_thread_ticks(pid);
    let delta_interval_ticks = clock_ticks_per_interval(THREAD_DELTA_INTERVAL);

    let mut out = Vec::with_capacity(before.len().min(after.len()));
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
    // Field layout after `comm`:
    //   0: state, 1: ppid, ..., 11: utime, 12: stime, ..., 36: processor
    // (indices are 0-based post-comm; absolute positions are 2 higher.)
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
    // sysconf(_SC_CLK_TCK) is almost always 100 on Android.
    let hz: i64 = unsafe { libc::sysconf(libc::_SC_CLK_TCK) };
    let hz = if hz <= 0 { 100 } else { hz as u64 };
    (hz * interval.as_millis() as u64 + 500) / 1000
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_stat_with_parens_in_comm() {
        let line = "1234 (weird ) name) S 1 1234 1234 0 -1 4194304 42 0 0 0 100 50 0 0 20 0 1 0 12345 67890 100 18446744073709551615 1 1 0 0 0 0 0 0 0 0 0 0 0 0 0 4";
        let p = parse_stat(line).expect("parses");
        assert_eq!(p.comm, "weird ) name");
        assert_eq!(p.state, 'S');
        assert_eq!(p.ppid, 1);
        assert_eq!(p.ticks, 150);
    }

    #[test]
    fn parses_status_uid_and_rss() {
        let text = "Name:\tfoo\nState:\tS\nUid:\t10100\t10100\t10100\t10100\nVmRSS:\t  12345 kB\n";
        let (uid, rss) = parse_status_uid_rss(text);
        assert_eq!(uid, 10100);
        assert_eq!(rss, 12345);
    }

    #[test]
    fn parses_cpu_online_ranges() {
        assert_eq!(parse_cpu_online("0-7"), Some(8));
        assert_eq!(parse_cpu_online("0,2,4-7"), Some(6));
        assert_eq!(parse_cpu_online("3"), Some(1));
        assert_eq!(parse_cpu_online(""), None);
    }
}
