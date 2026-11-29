//! /proc/meminfo reader + DDR freq probe + zram mm_stat.
//!
//! meminfo lines of interest (all in kB):
//!   MemTotal, MemAvailable, MemFree, Buffers, Cached,
//!   SwapTotal, SwapFree, SwapCached
//!
//! DDR freq is vendor-specific. We try common devfreq paths at startup and
//! fall back to -1 if none exist.
//!
//! zram mm_stat format (bytes, whitespace-delimited):
//!   orig_data_size compr_data_size mem_used_total mem_limit mem_used_max ...
//! We report the first five in kB; `-1` when the file is absent.

use super::cached_file::CachedSysFile;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};

pub struct MemorySample {
    pub total_mb: i32,
    pub avail_mb: i32,
    pub ddr_freq_mbps: i32,
    // /proc/meminfo breakdown (-1 when unavailable)
    pub free_kb: i32,
    pub buffers_kb: i32,
    pub cached_kb: i32,
    pub swap_total_kb: i32,
    pub swap_free_kb: i32,
    pub swap_cached_kb: i32,
    // zram mm_stat (-1 when unavailable)
    pub zram_orig_kb: i32,
    pub zram_compr_kb: i32,
    pub zram_used_kb: i32,
    pub zram_limit_kb: i32,
    pub zram_max_kb: i32,
}

#[derive(Default)]
struct MeminfoValues {
    total_kb: i64,
    avail_kb: i64,
    free_kb: i64,
    buffers_kb: i64,
    cached_kb: i64,
    swap_total_kb: i64,
    swap_free_kb: i64,
    swap_cached_kb: i64,
}

pub struct MemoryReader {
    meminfo: Option<File>,
    buf: [u8; 4096],
    ddr: Option<CachedSysFile>,
    /// Divisor to convert raw sysfs value → MHz.
    ddr_divisor: i64,
    zram: Option<CachedSysFile>,
}

impl MemoryReader {
    pub fn open() -> Self {
        let meminfo = File::open("/proc/meminfo").ok();
        // (path, divisor_to_mhz):
        //   1_000_000 → raw is Hz   (devfreq cur_freq)
        //       1_000 → raw is KHz  (Qualcomm bus_dcvs)
        //           1 → raw is MHz  (direct)
        let candidates: &[(&str, i64)] = &[
            // Qualcomm Snapdragon 8 Gen 3 / 8 Elite — bus_dcvs (KHz, world-readable)
            ("/sys/devices/system/cpu/bus_dcvs/DDR/cur_freq", 1_000),
            // Qualcomm older — devfreq bandwidth (Hz)
            ("/sys/class/devfreq/soc:qcom,cpu-cpu-llcc-bw/cur_freq", 1_000_000),
            // MediaTek — DVFSRC devfreq (Hz)
            ("/sys/class/devfreq/mtk-dvfsrc-devfreq/cur_freq", 1_000_000),
            // Samsung / other — DSU devfreq (Hz)
            ("/sys/class/devfreq/dsu-devfreq/cur_freq", 1_000_000),
            // Misc
            ("/sys/kernel/ddr_boost/ddr_freq", 1),
        ];
        let mut ddr = None;
        let mut ddr_divisor = 1i64;
        for &(path, divisor) in candidates {
            if let Some(f) = CachedSysFile::try_open(path) {
                ddr = Some(f);
                ddr_divisor = divisor;
                break;
            }
        }
        let zram = CachedSysFile::try_open("/sys/block/zram0/mm_stat");
        Self { meminfo, buf: [0u8; 4096], ddr, ddr_divisor, zram }
    }

    pub fn sample(&mut self) -> MemorySample {
        let mut mi = MeminfoValues::default();
        read_meminfo(self.meminfo.as_mut(), &mut self.buf, &mut mi);

        let ddr_raw = self.ddr.as_mut().map(|f| f.read_i64_or_minus1()).unwrap_or(-1);
        let ddr_freq_mbps = if ddr_raw < 0 { -1 } else { (ddr_raw / self.ddr_divisor) as i32 };

        let (z_orig, z_compr, z_used, z_limit, z_max) = match self.zram.as_mut() {
            Some(f) => read_mm_stat_kb(f),
            None => (-1, -1, -1, -1, -1),
        };

        MemorySample {
            total_mb: mb_or_minus1(mi.total_kb),
            avail_mb: mb_or_minus1(mi.avail_kb),
            ddr_freq_mbps,
            free_kb: kb_i32_or_minus1(mi.free_kb),
            buffers_kb: kb_i32_or_minus1(mi.buffers_kb),
            cached_kb: kb_i32_or_minus1(mi.cached_kb),
            swap_total_kb: kb_i32_or_minus1(mi.swap_total_kb),
            swap_free_kb: kb_i32_or_minus1(mi.swap_free_kb),
            swap_cached_kb: kb_i32_or_minus1(mi.swap_cached_kb),
            zram_orig_kb: z_orig,
            zram_compr_kb: z_compr,
            zram_used_kb: z_used,
            zram_limit_kb: z_limit,
            zram_max_kb: z_max,
        }
    }
}

fn mb_or_minus1(kb: i64) -> i32 {
    if kb < 0 { -1 } else { (kb / 1024) as i32 }
}

fn kb_i32_or_minus1(kb: i64) -> i32 {
    if kb < 0 { -1 } else { kb.min(i32::MAX as i64) as i32 }
}

fn read_meminfo(file: Option<&mut File>, buf: &mut [u8], out: &mut MeminfoValues) {
    *out = MeminfoValues {
        total_kb: -1,
        avail_kb: -1,
        free_kb: -1,
        buffers_kb: -1,
        cached_kb: -1,
        swap_total_kb: -1,
        swap_free_kb: -1,
        swap_cached_kb: -1,
    };
    let Some(f) = file else { return; };
    if f.seek(SeekFrom::Start(0)).is_err() { return; }
    let n = f.read(buf).unwrap_or(0);
    let text = std::str::from_utf8(&buf[..n]).unwrap_or("");
    parse_meminfo_text(text, out);
}

fn parse_meminfo_text(text: &str, out: &mut MeminfoValues) {
    for line in text.lines() {
        if let Some(v) = strip_prefix_kb(line, "MemTotal:") { out.total_kb = v; }
        else if let Some(v) = strip_prefix_kb(line, "MemAvailable:") { out.avail_kb = v; }
        else if let Some(v) = strip_prefix_kb(line, "MemFree:") { out.free_kb = v; }
        else if let Some(v) = strip_prefix_kb(line, "Buffers:") { out.buffers_kb = v; }
        // `Cached:` must not match `SwapCached:` — anchor via prefix-then-check.
        else if line.starts_with("Cached:") {
            if let Some(v) = strip_prefix_kb(line, "Cached:") { out.cached_kb = v; }
        }
        else if let Some(v) = strip_prefix_kb(line, "SwapTotal:") { out.swap_total_kb = v; }
        else if let Some(v) = strip_prefix_kb(line, "SwapFree:") { out.swap_free_kb = v; }
        else if let Some(v) = strip_prefix_kb(line, "SwapCached:") { out.swap_cached_kb = v; }
    }
}

fn strip_prefix_kb(line: &str, prefix: &str) -> Option<i64> {
    let rest = line.strip_prefix(prefix)?.trim();
    let num: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    num.parse().ok()
}

/// Read /sys/block/zram0/mm_stat and return (orig_kb, compr_kb, used_kb,
/// limit_kb, used_max_kb). Any field we cannot parse comes back as -1.
fn read_mm_stat_kb(file: &mut CachedSysFile) -> (i32, i32, i32, i32, i32) {
    let Ok(text) = file.read_str() else {
        return (-1, -1, -1, -1, -1);
    };
    let mut it = text.split_ascii_whitespace().take(5);
    let a = parse_u64_to_kb_i32(it.next());
    let b = parse_u64_to_kb_i32(it.next());
    let c = parse_u64_to_kb_i32(it.next());
    let d = parse_u64_to_kb_i32(it.next());
    let e = parse_u64_to_kb_i32(it.next());
    (a, b, c, d, e)
}

fn parse_u64_to_kb_i32(tok: Option<&str>) -> i32 {
    match tok.and_then(|s| s.parse::<u64>().ok()) {
        Some(bytes) => ((bytes / 1024).min(i32::MAX as u64)) as i32,
        None => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn meminfo_picks_swap_and_cached_separately() {
        let sample = "\
MemTotal:        7932232 kB
MemFree:          124680 kB
MemAvailable:    3012456 kB
Buffers:           17644 kB
Cached:          2840112 kB
SwapCached:          420 kB
SwapTotal:       4194304 kB
SwapFree:        4194300 kB
";
        let mut got = MeminfoValues {
            total_kb: -1, avail_kb: -1, free_kb: -1, buffers_kb: -1,
            cached_kb: -1, swap_total_kb: -1, swap_free_kb: -1, swap_cached_kb: -1,
        };
        parse_meminfo_text(sample, &mut got);
        assert_eq!(got.total_kb, 7_932_232);
        assert_eq!(got.avail_kb, 3_012_456);
        assert_eq!(got.free_kb, 124_680);
        assert_eq!(got.cached_kb, 2_840_112, "Cached must not match SwapCached");
        assert_eq!(got.swap_cached_kb, 420);
        assert_eq!(got.swap_total_kb, 4_194_304);
    }

    #[test]
    fn mm_stat_parses_first_five_bytes_to_kb() {
        // Synthetic mm_stat: 10 MB orig, 2 MB compr, 2 MB used, 100 MB limit, 3 MB max.
        let tok = Some("10485760");
        assert_eq!(parse_u64_to_kb_i32(tok), 10_240);
        assert_eq!(parse_u64_to_kb_i32(Some("garbage")), -1);
        assert_eq!(parse_u64_to_kb_i32(None), -1);
    }
}
