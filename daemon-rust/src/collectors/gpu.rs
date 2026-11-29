//! GPU freq + load. Vendor-specific paths are tried at startup; the first one
//! that yields a sane read wins.
//!
//!   Qualcomm Adreno (kgsl):
//!     /sys/class/kgsl/kgsl-3d0/gpuclk        freq (Hz)
//!     /sys/class/kgsl/kgsl-3d0/gpubusy       "busy total" — %ratio = busy/total*100
//!
//!   MediaTek (gpufreqv2 + GED):
//!     /proc/gpufreqv2/gpufreq_status          multi-line, parse [GPU REALOPP] OutFreq (KHz)
//!     /sys/kernel/ged/hal/gpu_utilization      "busy block idle"
//!     /sys/module/ged/parameters/gpu_loading   simple integer (world-readable)
//!
//!   ARM Mali (Exynos / Tensor):
//!     /sys/class/misc/mali0/device/clock          or /cur_freq (MHz, kHz on Tensor, or Hz)
//!     /sys/class/misc/mali0/device/utilization    int 0-100
//!
//!   Mali via devfreq (HiSilicon Kirin, some Mali platforms):
//!     /sys/class/devfreq/gpufreq/cur_freq          freq (Hz)
//!     (no shell-readable load source — Kirin puts trans_stat behind SELinux)
//!
//! On unknown SoCs we report -1 for both fields.

use std::fs::File;
use std::io::{Read, Seek, SeekFrom};

use super::cached_file::CachedSysFile;

pub struct GpuSample {
    pub freq_mhz: i32,
    pub load_pct: i32,
}

pub struct GpuReader {
    impl_: GpuImpl,
}

enum GpuImpl {
    /// Qualcomm Adreno — /sys/class/kgsl/kgsl-3d0/
    Adreno { gpuclk: CachedSysFile, gpubusy: CachedSysFile },
    /// MediaTek Dimensity — /proc/gpufreqv2/ + GED
    MtkMali { status: File, buf: Vec<u8>, load: Option<CachedSysFile> },
    /// ARM Mali (Exynos / Tensor) — /sys/class/misc/mali0/
    Mali { freq: CachedSysFile, util: CachedSysFile },
    /// Mali exposed only through devfreq — HiSilicon Kirin and similar
    /// platforms whose Mali driver doesn't ship the `mali0/device/clock|
    /// utilization` ABI. Frequency only; load is unavailable to shell uid
    /// because `trans_stat` is SELinux-restricted on every device we've
    /// observed using this path.
    MaliDevfreq { freq: CachedSysFile },
    Unknown,
}

impl GpuReader {
    pub fn open() -> Self {
        // ── Qualcomm Adreno ──
        if let (Some(clk), Some(busy)) = (
            CachedSysFile::try_open("/sys/class/kgsl/kgsl-3d0/gpuclk"),
            CachedSysFile::try_open("/sys/class/kgsl/kgsl-3d0/gpubusy"),
        ) {
            return Self { impl_: GpuImpl::Adreno { gpuclk: clk, gpubusy: busy } };
        }

        // ── MediaTek (gpufreqv2) ──
        if let Ok(status) = File::open("/proc/gpufreqv2/gpufreq_status") {
            let load = CachedSysFile::try_open("/sys/kernel/ged/hal/gpu_utilization")
                .or_else(|| CachedSysFile::try_open("/sys/module/ged/parameters/gpu_loading"));
            return Self {
                impl_: GpuImpl::MtkMali { status, buf: vec![0u8; 1024], load },
            };
        }

        // ── Standard Mali (Exynos / Tensor) ──
        if let (Some(freq), Some(util)) = (
            CachedSysFile::try_open("/sys/class/misc/mali0/device/clock")
                .or_else(|| CachedSysFile::try_open("/sys/class/misc/mali0/device/cur_freq")),
            CachedSysFile::try_open("/sys/class/misc/mali0/device/utilization"),
        ) {
            return Self { impl_: GpuImpl::Mali { freq, util } };
        }

        // ── Mali via devfreq (Kirin) ──
        if let Some(freq) = CachedSysFile::try_open("/sys/class/devfreq/gpufreq/cur_freq") {
            return Self { impl_: GpuImpl::MaliDevfreq { freq } };
        }

        Self { impl_: GpuImpl::Unknown }
    }

    pub fn sample(&mut self) -> GpuSample {
        match &mut self.impl_ {
            GpuImpl::Adreno { gpuclk, gpubusy } => {
                let hz = gpuclk.read_i64_or_minus1();
                let freq_mhz = if hz <= 0 { -1 } else { (hz / 1_000_000) as i32 };
                let load_pct = parse_adreno_busy(gpubusy.read_str().ok().unwrap_or(""));
                GpuSample { freq_mhz, load_pct }
            }
            GpuImpl::MtkMali { status, buf, load } => {
                let freq_mhz = read_mtk_gpu_freq(status, buf);
                let load_pct = load.as_mut()
                    .map(|f| {
                        let v = f.read_i64_or_minus1();
                        if v < 0 { -1 } else { v.clamp(0, 100) as i32 }
                    })
                    .unwrap_or(-1);
                GpuSample { freq_mhz, load_pct }
            }
            GpuImpl::Mali { freq, util } => {
                let freq_mhz = mali_freq_to_mhz(freq.read_i64_or_minus1());
                let u = util.read_i64_or_minus1();
                let load_pct = if u < 0 { -1 } else { u.clamp(0, 100) as i32 };
                GpuSample { freq_mhz, load_pct }
            }
            GpuImpl::MaliDevfreq { freq } => {
                // devfreq cur_freq is always in Hz on every platform we've
                // seen using this node — Kirin reports e.g. 166000000 idle.
                let hz = freq.read_i64_or_minus1();
                let freq_mhz = if hz <= 0 { -1 } else { (hz / 1_000_000) as i32 };
                GpuSample { freq_mhz, load_pct: -1 }
            }
            GpuImpl::Unknown => GpuSample { freq_mhz: -1, load_pct: -1 },
        }
    }
}

// ── Mali helpers ──

/// Mali `clock` / `cur_freq` units vary by driver: MHz (Exynos `clock`), kHz
/// (Tensor pixel_gpu_sysfs `cur_freq`), or Hz. Real GPU clocks (~100-2000 MHz)
/// are unambiguous in each unit, so classify by magnitude.
fn mali_freq_to_mhz(raw: i64) -> i32 {
    match raw {
        n if n <= 0 => -1,
        n if n >= 10_000_000 => (n / 1_000_000) as i32, // Hz
        n if n >= 10_000 => (n / 1_000) as i32,         // kHz
        n => n as i32,                                   // MHz
    }
}

// ── Qualcomm helpers ──

/// Adreno `gpubusy` file format: "<busy> <total>\n". Compute busy/total*100.
/// `total == 0` means no activity in the sampling window (GPU fully idle);
/// treat as 0%, not missing — otherwise the mini float window flickers the
/// GPU metric out whenever the GPU clock-gates between reads.
fn parse_adreno_busy(s: &str) -> i32 {
    let mut it = s.split_ascii_whitespace();
    let busy: i64 = it.next().and_then(|t| t.parse().ok()).unwrap_or(-1);
    let total: i64 = it.next().and_then(|t| t.parse().ok()).unwrap_or(-1);
    if busy < 0 || total < 0 { return -1; }
    if total == 0 { return 0; }
    ((busy as f64 / total as f64) * 100.0).round().clamp(0.0, 100.0) as i32
}

// ── MediaTek helpers ──

/// Read GPU frequency from /proc/gpufreqv2/gpufreq_status.
/// Prefers [GPU REALOPP] OutFreq (actual measured), falls back to [GPU OPP] Freq.
/// Values in the file are KHz, returned as MHz.
fn read_mtk_gpu_freq(file: &mut File, buf: &mut [u8]) -> i32 {
    if file.seek(SeekFrom::Start(0)).is_err() { return -1; }
    let n = match file.read(buf) {
        Ok(n) if n > 0 => n,
        _ => return -1,
    };
    let content = match std::str::from_utf8(&buf[..n]) {
        Ok(s) => s,
        Err(_) => return -1,
    };

    let mut opp_freq_khz: i64 = -1;
    for line in content.lines() {
        if line.starts_with("[GPU   OPP]") {
            if let Some(f) = parse_mtk_field(line, "Freq:") {
                opp_freq_khz = f;
            }
        }
        if line.starts_with("[GPU   REALOPP]") {
            if let Some(f) = parse_mtk_field(line, "OutFreq:") {
                return (f / 1000) as i32;
            }
            break;
        }
    }
    if opp_freq_khz > 0 { (opp_freq_khz / 1000) as i32 } else { -1 }
}

/// Extract a numeric value after `key` in a gpufreqv2 status line.
/// e.g. "Freq:  338000, Volt:  51250" with key "Freq:" → 338000
fn parse_mtk_field(line: &str, key: &str) -> Option<i64> {
    let idx = line.find(key)?;
    let rest = line[idx + key.len()..].trim_start();
    let num_str = rest.split(',').next()?.trim();
    num_str.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_mali_freq_to_mhz_units() {
        assert_eq!(mali_freq_to_mhz(848), 848); // MHz
        assert_eq!(mali_freq_to_mhz(848_000), 848); // kHz (Tensor)
        assert_eq!(mali_freq_to_mhz(151_000), 151);
        assert_eq!(mali_freq_to_mhz(848_000_000), 848); // Hz
        assert_eq!(mali_freq_to_mhz(0), -1);
        assert_eq!(mali_freq_to_mhz(-1), -1);
    }
}
