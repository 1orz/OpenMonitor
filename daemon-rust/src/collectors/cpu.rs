//! CPU load, frequency, and per-core cycles/sec readers.
//!
//! Load: derived from /proc/stat differential (user+nice+system+irq+softirq vs
//!       idle+iowait), per core. First sample reports 0 (no previous to diff
//!       against).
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
    prev: Vec<CpuTicks>,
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
}

#[derive(Default, Clone, Copy)]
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
            freq_files.push(CachedSysFile::try_open(&format!(
                "/sys/devices/system/cpu/cpu{cpu}/cpufreq/scaling_cur_freq"
            )));
            tis_files.push(
                File::open(format!(
                    "/sys/devices/system/cpu/cpu{cpu}/cpufreq/stats/time_in_state"
                ))
                .ok(),
            );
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
            prev: Vec::new(),
            freq_files,
            tis_files,
            tis_buf: Vec::with_capacity(1024),
            prev_tis: vec![None; n],
            pmu,
            prev_pmu: vec![None; n],
            prev_instant: None,
        }
    }

    pub fn sample(&mut self) -> CpuSample {
        let now = read_cpu_ticks(self.stat.as_mut(), &mut self.stat_buf);
        let n_cores = now.len();

        // ── Load (busy fraction over the window) ──
        let have_prev_load = !self.prev.is_empty() && self.prev.len() == n_cores;
        let busy_frac: Vec<f64> = if !have_prev_load {
            vec![0.0; n_cores]
        } else {
            now.iter()
                .zip(self.prev.iter())
                .map(|(n, p)| {
                    let dt = n.total.saturating_sub(p.total);
                    let db = n.busy.saturating_sub(p.busy);
                    if dt == 0 { 0.0 } else { (db as f64 / dt as f64).clamp(0.0, 1.0) }
                })
                .collect()
        };
        let load_pct: Vec<i32> = busy_frac.iter().map(|f| (f * 100.0).round() as i32).collect();
        self.prev = now;

        // ── Frequency (instantaneous scaling_cur_freq) ──
        let freq_khz: Vec<i64> = self
            .freq_files
            .iter_mut()
            .map(|opt| opt.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1))
            .collect();
        let freq_mhz: Vec<i32> = freq_khz
            .iter()
            .map(|&khz| if khz <= 0 { -1 } else { (khz / 1000) as i32 })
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
                let reads = pmu.read();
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
            let Some(file) = self.tis_files.get_mut(i).and_then(|o| o.as_mut()) else { continue };
            let Some(now_tis) = read_time_in_state(file, &mut self.tis_buf) else { continue };
            let eff_khz = self.prev_tis[i]
                .as_ref()
                .and_then(|prev| weighted_eff_freq_khz(prev, &now_tis));
            self.prev_tis[i] = Some(now_tis);
            if let Some(khz) = eff_khz {
                // cycles/sec = busy_fraction × freq(Hz)
                cycles[i] = (busy_frac[i] * (khz as f64) * 1000.0).round() as i64;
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
                if khz <= 0 || !have_prev_load {
                    -1
                } else {
                    (busy_frac[i] * (khz as f64) * 1000.0).round() as i64
                }
            })
            .collect();
        CpuSample { load_pct, freq_mhz, cycles_per_sec: est, cycle_source: CYCLE_SOURCE_ESTIMATE }
    }
}

/// Parse per-cpu tick totals. Line format:
///   cpu0 user nice system idle iowait irq softirq steal guest guest_nice
/// We skip the aggregate "cpu " line and collect "cpuN " rows.
fn read_cpu_ticks(file: Option<&mut File>, buf: &mut Vec<u8>) -> Vec<CpuTicks> {
    let Some(f) = file else { return Vec::new() };
    buf.clear();
    if f.seek(SeekFrom::Start(0)).is_err() {
        return Vec::new();
    }
    // Read ~4KB is more than enough for /proc/stat's cpu lines.
    let mut scratch = [0u8; 4096];
    let Ok(n) = f.read(&mut scratch) else { return Vec::new() };
    buf.extend_from_slice(&scratch[..n]);

    let text = std::str::from_utf8(buf).unwrap_or("");
    let mut out = Vec::new();
    for line in text.lines() {
        if !line.starts_with("cpu") {
            break;
        } // cpu*, then softirq etc.
        if line.starts_with("cpu ") {
            continue;
        } // aggregate

        let mut it = line.split_ascii_whitespace();
        let label = it.next();
        if label.map(|l| !l.starts_with("cpu")).unwrap_or(true) {
            continue;
        }
        let nums: Vec<u64> = it.filter_map(|t| t.parse::<u64>().ok()).collect();
        if nums.len() < 4 {
            continue;
        }
        // user nice system idle iowait irq softirq steal guest guest_nice
        let idle = nums.get(3).copied().unwrap_or(0) + nums.get(4).copied().unwrap_or(0);
        let total: u64 = nums.iter().sum();
        out.push(CpuTicks { busy: total.saturating_sub(idle), total });
    }
    out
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
    }
}

// ── Tests ─────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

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
