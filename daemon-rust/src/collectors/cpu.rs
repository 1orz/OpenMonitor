//! CPU load, frequency, and per-core cycles/sec readers.
//!
//! Load: derived from /proc/stat differential (user+nice+system+irq+softirq vs
//!       idle+iowait), per core, indexed by the `cpuN` id (/proc/stat only
//!       lists online CPUs, so position != id under hotplug). First sample
//!       reports 0 (no previous to diff against). A present-but-offline core
//!       reports 0 (it does no work, and the app reads the per-core array up
//!       to the first -1); -1 = not present.
//! Freq: /sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq (kHz → MHz).
//!
//! Cycles/sec (per core) — the honest "how hard is the silicon driven" number,
//! computed by the best method the platform allows, in priority order:
//!   2 = PMU     — hardware `CPU_CYCLES` counter via perf_event_open. True
//!                 measured cycles. Needs root/CAP_PERFMON + perf_event access
//!                 (paranoid ≤ 0, SELinux, `security.perf_harden=0`); probed
//!                 once and disabled cleanly if unavailable.
//!   1 = RESIDENCY — cpufreq `stats/time_in_state` delta integrated over the
//!                 window → cycle-weighted mean frequency (aliasing-free,
//!                 unlike a single `scaling_cur_freq` sample), gated by the
//!                 /proc/stat busy fraction to strip idle-at-frequency.
//!   0 = ESTIMATE — legacy fallback: busy_fraction × scaling_cur_freq. Only
//!                 used when the kernel lacks CONFIG_CPU_FREQ_STAT.
//!
//! All three collapse to a per-core `cycles_per_sec` array; `cycle_source`
//! tells the app which method produced it so the UI can label it honestly.

use super::cached_file::CachedSysFile;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::time::Instant;

pub const CYCLE_SOURCE_ESTIMATE: i32 = 0;
pub const CYCLE_SOURCE_RESIDENCY: i32 = 1;
pub const CYCLE_SOURCE_PMU: i32 = 2;

pub struct CpuSample {
    pub load_pct: Vec<i32>,
    pub freq_mhz: Vec<i32>,
    /// Per-core cycles/sec. `-1` = unavailable (offline core / first sample).
    pub cycles_per_sec: Vec<i64>,
    /// Which method produced `cycles_per_sec` (see module docs).
    pub cycle_source: i32,
}

pub struct CpuReader {
    stat: Option<File>,
    stat_buf: Vec<u8>,
    /// Previous ticks per cpu id; `None` = offline (or not yet sampled).
    prev: Vec<Option<CpuTicks>>,
    freq_files: Vec<Option<CachedSysFile>>,
    /// Per-core cpufreq `stats/time_in_state` (residency counters). The file is
    /// per-policy; cores sharing a clock read identical data (harmless).
    tis_files: Vec<Option<File>>,
    tis_buf: Vec<u8>,
    /// Previous residency table per core, for delta integration. `None` until
    /// the first successful read establishes a baseline.
    prev_tis: Vec<Option<Vec<(u64, u64)>>>,
    /// Hardware cycle counters (PMU). `None` when unavailable/unpermitted.
    pmu: Option<pmu::Pmu>,
    prev_pmu: Vec<Option<u64>>,
    prev_instant: Option<Instant>,
    /// Sample counter, used to rate-limit re-opening per-core handles for
    /// cores that were offline when we opened them.
    samples: u32,
    /// Number of present cpus (`/sys/devices/system/cpu/present` max id + 1),
    /// so an offline-but-present core can be told apart from a missing one.
    n_present: usize,
}

/// Every this many samples, retry opening missing per-core sysfs/PMU handles.
const REOPEN_EVERY: u32 = 10;

#[derive(Default, Clone, Copy, Debug, PartialEq)]
struct CpuTicks {
    busy: u64,
    total: u64,
}

impl CpuReader {
    pub fn open() -> Self {
        let stat = File::open("/proc/stat").ok();
        let n = crate::snapshot::CPU_CORES_MAX;
        let mut freq_files = Vec::with_capacity(n);
        let mut tis_files = Vec::with_capacity(n);
        for cpu in 0..n {
            freq_files.push(open_freq_file(cpu));
            tis_files.push(open_tis_file(cpu));
        }
        let pmu = pmu::Pmu::open(n);
        if pmu.is_some() {
            log::info!("cpu: PMU CPU_CYCLES counters active (measured cycles)");
        } else {
            log::info!("cpu: PMU unavailable, using cpufreq time_in_state residency");
        }
        Self {
            stat,
            stat_buf: Vec::with_capacity(4096),
            prev: vec![None; n],
            freq_files,
            tis_files,
            tis_buf: Vec::with_capacity(1024),
            prev_tis: vec![None; n],
            pmu,
            prev_pmu: vec![None; n],
            prev_instant: None,
            samples: 0,
            n_present: read_present_cpus().unwrap_or(0).min(n),
        }
    }

    /// Re-open per-core handles that are still missing for cores that are
    /// online now. Some kernels drop an offline core's cpufreq node / refuse
    /// perf_event_open on it, so a core offline at startup would otherwise
    /// stay at -1 forever.
    fn reopen_missing(&mut self, now: &[Option<CpuTicks>]) {
        for (cpu, t) in now.iter().enumerate() {
            if t.is_none() {
                continue;
            }
            if self.freq_files[cpu].is_none() {
                self.freq_files[cpu] = open_freq_file(cpu);
            }
            if self.tis_files[cpu].is_none() {
                self.tis_files[cpu] = open_tis_file(cpu);
            }
        }
        if let Some(pmu) = self.pmu.as_mut() {
            pmu.reopen_missing(|cpu| now.get(cpu).is_some_and(|t| t.is_some()));
        }
    }

    /// Forget every delta baseline (/proc/stat ticks, time_in_state, PMU
    /// counters), so the next [`CpuReader::sample`] behaves like the first
    /// one (load 0, cycles -1) instead of averaging over however long the
    /// reader was skipped — possibly hours, mostly suspended.
    pub fn reset_baseline(&mut self) {
        self.prev.iter_mut().for_each(|p| *p = None);
        self.prev_tis.iter_mut().for_each(|p| *p = None);
        self.prev_pmu.iter_mut().for_each(|p| *p = None);
        self.prev_instant = None;
    }

    pub fn sample(&mut self) -> CpuSample {
        let n_cores = crate::snapshot::CPU_CORES_MAX;
        let now = read_cpu_ticks(self.stat.as_mut(), &mut self.stat_buf, n_cores);
        // A core is offline when /proc/stat was readable but lacks its row. If
        // /proc/stat itself failed, don't treat every core as offline.
        let stat_ok = now.iter().any(Option::is_some);
        let offline = |i: usize| stat_ok && now[i].is_none();

        self.samples = self.samples.wrapping_add(1);
        if self.samples % REOPEN_EVERY == 0 {
            self.reopen_missing(&now);
        }

        // ── Load (busy fraction over the window) ──
        // `None` unless the core was online both last tick and now, so a
        // hotplug only invalidates the affected core.
        let busy_frac: Vec<Option<f64>> = now
            .iter()
            .zip(self.prev.iter())
            .map(|(n, p)| {
                let (n, p) = (n.as_ref()?, p.as_ref()?);
                let dt = n.total.saturating_sub(p.total);
                let db = n.busy.saturating_sub(p.busy);
                Some(if dt == 0 { 0.0 } else { (db as f64 / dt as f64).clamp(0.0, 1.0) })
            })
            .collect();
        let load_pct: Vec<i32> = now
            .iter()
            .zip(busy_frac.iter())
            .enumerate()
            .map(|(i, (n, f))| match (n, f) {
                (None, _) if stat_ok && i < self.n_present => 0, // offline core: idle
                (None, _) => -1,
                (Some(_), None) => 0, // first sample since (re)online
                (Some(_), Some(f)) => (f * 100.0).round() as i32,
            })
            .collect();
        self.prev = now.clone();

        // ── Frequency (instantaneous scaling_cur_freq) ──
        let freq_khz: Vec<i64> = self
            .freq_files
            .iter_mut()
            .map(|opt| opt.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1))
            .collect();
        // A present-but-offline core reports 0 (like load) rather than -1: the
        // app reads the per-core freq array up to the first -1 too, so a -1
        // there would hide every online core after it.
        let n_present = self.n_present;
        let freq_mhz: Vec<i32> = freq_khz
            .iter()
            .enumerate()
            .map(|(i, &khz)| {
                if khz > 0 {
                    (khz / 1000) as i32
                } else if offline(i) && i < n_present {
                    0
                } else {
                    -1
                }
            })
            .collect();

        // ── Cycles/sec, best available method ──
        let now_instant = Instant::now();
        let dt_secs = self
            .prev_instant
            .map(|p| now_instant.duration_since(p).as_secs_f64())
            .filter(|&d| d > 0.0);
        self.prev_instant = Some(now_instant);

        // (2) PMU — true measured cycles.
        if let Some(pmu) = self.pmu.as_ref() {
            if let Some(dt) = dt_secs {
                let mut reads = pmu.read();
                // Don't let a delta span an offline period.
                for (i, r) in reads.iter_mut().enumerate() {
                    if i < n_cores && offline(i) {
                        *r = None;
                    }
                }
                let mut cycles = vec![-1i64; n_cores.max(reads.len())];
                let mut any = false;
                for (i, r) in reads.iter().enumerate() {
                    let prev = self.prev_pmu.get(i).copied().flatten();
                    match (r, prev) {
                        (Some(nowc), Some(prevc)) if *nowc >= prevc => {
                            cycles[i] = (((nowc - prevc) as f64) / dt).round() as i64;
                            any = true;
                        }
                        _ => cycles[i] = -1, // first sample / wrap / offline
                    }
                }
                // Update baselines regardless (so a wrap re-baselines).
                self.prev_pmu = (0..self.prev_pmu.len().max(reads.len()))
                    .map(|i| reads.get(i).copied().flatten())
                    .collect();
                if any {
                    cycles.truncate(n_cores.max(reads.len()));
                    return CpuSample { load_pct, freq_mhz, cycles_per_sec: cycles, cycle_source: CYCLE_SOURCE_PMU };
                }
            } else {
                // First sample: establish PMU baseline, no delta yet.
                self.prev_pmu = pmu.read();
            }
        }

        // (1) RESIDENCY — cycle-weighted mean freq from time_in_state deltas.
        let mut cycles = vec![-1i64; n_cores];
        let mut residency_any = false;
        for i in 0..n_cores {
            if offline(i) {
                // Re-baseline once it comes back rather than spanning hotplug.
                self.prev_tis[i] = None;
                continue;
            }
            let Some(file) = self.tis_files.get_mut(i).and_then(|o| o.as_mut()) else { continue };
            let Some(now_tis) = read_time_in_state(file, &mut self.tis_buf) else { continue };
            let eff_khz = self.prev_tis[i]
                .as_ref()
                .and_then(|prev| weighted_eff_freq_khz(prev, &now_tis));
            self.prev_tis[i] = Some(now_tis);
            if let (Some(khz), Some(bf)) = (eff_khz, busy_frac[i]) {
                // cycles/sec = busy_fraction × freq(Hz)
                cycles[i] = (bf * (khz as f64) * 1000.0).round() as i64;
                residency_any = true;
            }
        }
        if residency_any {
            return CpuSample { load_pct, freq_mhz, cycles_per_sec: cycles, cycle_source: CYCLE_SOURCE_RESIDENCY };
        }

        // (0) ESTIMATE — legacy busy × instantaneous scaling_cur_freq.
        let est: Vec<i64> = (0..n_cores)
            .map(|i| {
                let khz = freq_khz.get(i).copied().unwrap_or(-1);
                match busy_frac[i] {
                    Some(bf) if khz > 0 => (bf * (khz as f64) * 1000.0).round() as i64,
                    _ => -1,
                }
            })
            .collect();
        CpuSample { load_pct, freq_mhz, cycles_per_sec: est, cycle_source: CYCLE_SOURCE_ESTIMATE }
    }
}

/// Parse per-cpu tick totals. Line format:
///   cpu0 user nice system idle iowait irq softirq steal guest guest_nice
/// We skip the aggregate "cpu " line and collect "cpuN " rows into slot N of
/// an `n_cores`-long vec; slots of offline (unlisted) cpus stay `None`.
fn read_cpu_ticks(file: Option<&mut File>, buf: &mut Vec<u8>, n_cores: usize) -> Vec<Option<CpuTicks>> {
    let Some(f) = file else { return vec![None; n_cores] };
    buf.clear();
    if f.seek(SeekFrom::Start(0)).is_err() {
        return vec![None; n_cores];
    }
    // Read ~4KB is more than enough for /proc/stat's cpu lines.
    let mut scratch = [0u8; 4096];
    let Ok(n) = f.read(&mut scratch) else { return vec![None; n_cores] };
    buf.extend_from_slice(&scratch[..n]);

    parse_cpu_ticks(std::str::from_utf8(buf).unwrap_or(""), n_cores)
}

fn parse_cpu_ticks(text: &str, n_cores: usize) -> Vec<Option<CpuTicks>> {
    let mut out = vec![None; n_cores];
    for line in text.lines() {
        if !line.starts_with("cpu") {
            break;
        } // cpu*, then softirq etc.
        if line.starts_with("cpu ") {
            continue;
        } // aggregate

        let mut it = line.split_ascii_whitespace();
        let Some(id) = it
            .next()
            .and_then(|l| l.strip_prefix("cpu"))
            .and_then(|s| s.parse::<usize>().ok())
        else {
            continue;
        };
        if id >= n_cores {
            continue;
        }
        let nums: Vec<u64> = it.filter_map(|t| t.parse::<u64>().ok()).collect();
        if nums.len() < 4 {
            continue;
        }
        // user nice system idle iowait irq softirq steal guest guest_nice
        let idle = nums.get(3).copied().unwrap_or(0) + nums.get(4).copied().unwrap_or(0);
        let total: u64 = nums.iter().sum();
        out[id] = Some(CpuTicks { busy: total.saturating_sub(idle), total });
    }
    out
}

/// Max cpu id + 1 from `/sys/devices/system/cpu/present` (e.g. "0-7" → 8).
fn read_present_cpus() -> Option<usize> {
    parse_cpu_list_max(&std::fs::read_to_string("/sys/devices/system/cpu/present").ok()?).map(|m| m + 1)
}

/// Highest id in a kernel cpu list like "0-3,6,8-11".
fn parse_cpu_list_max(s: &str) -> Option<usize> {
    s.trim()
        .split(',')
        .filter_map(|part| part.rsplit('-').next()?.trim().parse::<usize>().ok())
        .max()
}

fn open_freq_file(cpu: usize) -> Option<CachedSysFile> {
    CachedSysFile::try_open(&format!("/sys/devices/system/cpu/cpu{cpu}/cpufreq/scaling_cur_freq"))
}

fn open_tis_file(cpu: usize) -> Option<File> {
    File::open(format!("/sys/devices/system/cpu/cpu{cpu}/cpufreq/stats/time_in_state")).ok()
}

/// Read + parse `stats/time_in_state`: lines `"<freq_kHz> <time_10ms>"`,
/// cumulative since boot. Returns `(freq_kHz, time)` pairs, or `None` on read
/// failure.
fn read_time_in_state(file: &mut File, buf: &mut Vec<u8>) -> Option<Vec<(u64, u64)>> {
    buf.clear();
    file.seek(SeekFrom::Start(0)).ok()?;
    let mut scratch = [0u8; 1024];
    loop {
        let n = file.read(&mut scratch).ok()?;
        if n == 0 {
            break;
        }
        buf.extend_from_slice(&scratch[..n]);
        if buf.len() > 16 * 1024 {
            break; // sanity cap
        }
    }
    let text = std::str::from_utf8(buf).ok()?;
    Some(parse_time_in_state(text))
}

fn parse_time_in_state(text: &str) -> Vec<(u64, u64)> {
    let mut out = Vec::new();
    for line in text.lines() {
        let mut it = line.split_ascii_whitespace();
        if let (Some(f), Some(t)) = (it.next(), it.next()) {
            if let (Ok(f), Ok(t)) = (f.parse::<u64>(), t.parse::<u64>()) {
                out.push((f, t));
            }
        }
    }
    out
}

/// Cycle-weighted mean frequency (kHz) over a window, from two cumulative
/// `time_in_state` snapshots: `Σ(f_i · Δt_i) / Σ(Δt_i)`. This integrates every
/// DVFS transition exactly (a counter delta, not a point sample), so it does
/// not alias. Returns `None` when the window had no residency change, or when
/// any counter went backwards (governor change / hotplug / stats reset).
fn weighted_eff_freq_khz(prev: &[(u64, u64)], now: &[(u64, u64)]) -> Option<u64> {
    let mut num: u128 = 0;
    let mut den: u128 = 0;
    for &(freq, t_now) in now {
        let t_prev = prev.iter().find(|&&(f, _)| f == freq).map(|&(_, t)| t).unwrap_or(0);
        if t_now < t_prev {
            return None; // counter reset — window invalid
        }
        let dt = (t_now - t_prev) as u128;
        num += freq as u128 * dt;
        den += dt;
    }
    if den == 0 {
        None
    } else {
        Some((num / den) as u64)
    }
}

// ── PMU (hardware cycle counters) ────────────────────────────────────────────
//
// perf_event_open is Linux-only; the daemon is developed/tested on the host
// (macOS) and cross-compiled for Android, so the real implementation is gated
// and a no-op stub keeps host `cargo test` compiling.

#[cfg(any(target_os = "linux", target_os = "android"))]
mod pmu {
    use std::os::unix::io::RawFd;

    const PERF_TYPE_HARDWARE: u32 = 0;
    const PERF_COUNT_HW_CPU_CYCLES: u64 = 0;
    /// PERF_ATTR_SIZE_VER0 — accepted by every kernel; covers the fields we set.
    const PERF_ATTR_SIZE_VER0: u32 = 64;

    pub struct Pmu {
        fds: Vec<RawFd>, // per cpu; -1 for cores that failed to open
    }

    impl Pmu {
        /// Probe cpu 0 first; if perf is unavailable (paranoid/SELinux/
        /// perf_harden), give up entirely so we fall back to residency without
        /// spamming failures per core.
        pub fn open(n_cpus: usize) -> Option<Pmu> {
            let probe = perf_open_cpu(0)?;
            let mut fds = vec![probe];
            for cpu in 1..n_cpus {
                fds.push(perf_open_cpu(cpu as i32).unwrap_or(-1));
            }
            Some(Pmu { fds })
        }

        pub fn read(&self) -> Vec<Option<u64>> {
            self.fds
                .iter()
                .map(|&fd| if fd < 0 { None } else { read_counter(fd) })
                .collect()
        }

        /// Retry opening counters for cpus that failed (e.g. were offline at
        /// startup) and are now online.
        pub fn reopen_missing(&mut self, online: impl Fn(usize) -> bool) {
            for (cpu, fd) in self.fds.iter_mut().enumerate() {
                if *fd < 0 && online(cpu) {
                    *fd = perf_open_cpu(cpu as i32).unwrap_or(-1);
                }
            }
        }
    }

    impl Drop for Pmu {
        fn drop(&mut self) {
            for &fd in &self.fds {
                if fd >= 0 {
                    unsafe { libc::close(fd) };
                }
            }
        }
    }

    /// System-wide (pid=-1) hardware CPU_CYCLES counter pinned to `cpu`.
    fn perf_open_cpu(cpu: i32) -> Option<RawFd> {
        // A fully-zeroed attr with type=HARDWARE(0), config=CPU_CYCLES(0) and a
        // valid `size` is a plain enabled cycle counter (disabled/inherit bits
        // all 0). Build it as a zeroed byte buffer to avoid struct-layout risk.
        let mut attr = [0u8; PERF_ATTR_SIZE_VER0 as usize];
        attr[0..4].copy_from_slice(&PERF_TYPE_HARDWARE.to_ne_bytes());
        attr[4..8].copy_from_slice(&PERF_ATTR_SIZE_VER0.to_ne_bytes());
        attr[8..16].copy_from_slice(&PERF_COUNT_HW_CPU_CYCLES.to_ne_bytes());

        let ret = unsafe {
            libc::syscall(
                libc::SYS_perf_event_open,
                attr.as_ptr(),
                -1i32, // pid = -1 → all processes on this cpu
                cpu,   // cpu = N → this core only
                -1i32, // group_fd
                0u64,  // flags
            )
        };
        if ret < 0 {
            None
        } else {
            Some(ret as RawFd)
        }
    }

    /// read_format = 0 → the counter is a single u64.
    fn read_counter(fd: RawFd) -> Option<u64> {
        let mut buf = [0u8; 8];
        let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut libc::c_void, 8) };
        if n == 8 {
            Some(u64::from_ne_bytes(buf))
        } else {
            None
        }
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
mod pmu {
    pub struct Pmu;
    impl Pmu {
        pub fn open(_n_cpus: usize) -> Option<Pmu> {
            None
        }
        pub fn read(&self) -> Vec<Option<u64>> {
            Vec::new()
        }
        pub fn reopen_missing(&mut self, _online: impl Fn(usize) -> bool) {}
    }
}

// ── Tests ─────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reset_baseline_forgets_every_delta() {
        let mut r = CpuReader::open();
        r.sample();
        r.sample();
        r.reset_baseline();
        assert!(r.prev.iter().all(Option::is_none));
        assert!(r.prev_tis.iter().all(Option::is_none));
        assert!(r.prev_pmu.iter().all(Option::is_none));
        assert!(r.prev_instant.is_none());
        // The next sample is a first sample: no cycles delta for any core.
        let s = r.sample();
        assert!(s.cycles_per_sec.iter().all(|&c| c == -1));
    }

    #[test]
    fn test_parse_cpu_ticks_indexed_by_id() {
        // cpu4 offline: /proc/stat omits its row.
        let txt = "cpu  10 0 10 80 0 0 0 0 0 0\n\
                   cpu0 1 0 1 8 0 0 0 0 0 0\n\
                   cpu3 2 0 2 6 0 0 0 0 0 0\n\
                   cpu5 5 0 0 4 1 0 0 0 0 0\n\
                   cpu9 1 0 0 1 0 0 0 0 0 0\n\
                   intr 123\n";
        let t = parse_cpu_ticks(txt, 8);
        assert_eq!(t.len(), 8);
        assert_eq!(t[0], Some(CpuTicks { busy: 2, total: 10 }));
        assert_eq!(t[3], Some(CpuTicks { busy: 4, total: 10 }));
        assert_eq!(t[4], None);
        assert_eq!(t[5], Some(CpuTicks { busy: 5, total: 10 })); // idle+iowait = 5
        assert!(t[1].is_none() && t[2].is_none() && t[6].is_none() && t[7].is_none());
        // cpu9 >= n_cores is dropped.
    }

    #[test]
    fn test_parse_cpu_list_max() {
        assert_eq!(parse_cpu_list_max("0-7\n"), Some(7));
        assert_eq!(parse_cpu_list_max("0"), Some(0));
        assert_eq!(parse_cpu_list_max("0-3,6,8-11"), Some(11));
        assert_eq!(parse_cpu_list_max(""), None);
    }

    #[test]
    fn test_parse_time_in_state() {
        let txt = "300000 1200\n1000000 340\n1800000 55\n";
        assert_eq!(parse_time_in_state(txt), vec![(300000, 1200), (1000000, 340), (1800000, 55)]);
        assert_eq!(parse_time_in_state(""), Vec::<(u64, u64)>::new());
        // Garbage lines are skipped.
        assert_eq!(parse_time_in_state("garbage\n900000 10\n"), vec![(900000, 10)]);
    }

    #[test]
    fn test_weighted_eff_freq_khz_basic() {
        // Over the window: 10 ticks at 300 MHz, 10 ticks at 1.8 GHz.
        // Weighted mean = (300000·10 + 1800000·10) / 20 = 1_050_000 kHz.
        let prev = vec![(300000u64, 100u64), (1800000, 50)];
        let now = vec![(300000u64, 110u64), (1800000, 60)];
        assert_eq!(weighted_eff_freq_khz(&prev, &now), Some(1_050_000));
    }

    #[test]
    fn test_weighted_eff_freq_khz_all_time_at_one_freq() {
        let prev = vec![(300000u64, 100u64), (1800000, 50)];
        let now = vec![(300000u64, 100u64), (1800000, 90)]; // only the 1.8 GHz bin moved
        assert_eq!(weighted_eff_freq_khz(&prev, &now), Some(1_800_000));
    }

    #[test]
    fn test_weighted_eff_freq_khz_no_change() {
        let same = vec![(300000u64, 100u64), (1800000, 50)];
        assert_eq!(weighted_eff_freq_khz(&same, &same), None); // den == 0
    }

    #[test]
    fn test_weighted_eff_freq_khz_reset() {
        let prev = vec![(300000u64, 500u64)];
        let now = vec![(300000u64, 10u64)]; // counter went backwards → reset
        assert_eq!(weighted_eff_freq_khz(&prev, &now), None);
    }
}
