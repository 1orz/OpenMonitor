//! Thermal zones. Vendor-aware CPU + GPU temperature probing, with an
//! on-demand full-zone mode for the app's thermal detail view.
//!
//! Strategy: at startup, walk `/sys/class/thermal/thermal_zone*/`, read each
//! zone's `type`, classify into a bucket (cpu / gpu / npu / modem / battery /
//! skin / soc / ddr / unknown) using the same vendor priority table we use
//! for CPU+GPU summary selection, and cache an FD for every zone we saw.
//!
//! Every sampler tick reads the CPU zone and GPU zone (cheap, two FDs). When
//! the `thermal_zones` topic is on, the sampler *also* reads every cached FD
//! and fills `ThermalSample.zones`. When the topic is off, `zones` stays an
//! empty `Vec` that is `Clone`-cheap (no heap alloc).

use super::cached_file::CachedSysFile;
use std::fs::read_to_string;

use crate::snapshot::ThermalZoneEntry;

pub struct ThermalSample {
    pub cpu_c_x10: i32,
    pub gpu_c_x10: i32,
    /// Full per-zone list. Empty unless the caller asked for zones.
    pub zones: Vec<ThermalZoneEntry>,
}

pub struct ThermalReader {
    /// Index into `all_zones` of the best CPU zone (for the summary field).
    cpu_idx: Option<usize>,
    /// Index into `all_zones` of the best GPU zone (for the summary field).
    gpu_idx: Option<usize>,
    /// Every zone we successfully opened at startup.
    all_zones: Vec<ZoneEntry>,
}

struct ZoneEntry {
    name: String,
    kind: ZoneKind,
    temp: CachedSysFile,
    /// Per-zone temperature unit, decided once at open time. See [`detect_unit`].
    unit: TempUnit,
}

/// Reporting unit for a thermal zone's `temp` file. Same unit applies to that
/// zone's `trip_point_*_temp` files.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum TempUnit {
    /// Millidegrees Celsius. e.g. 38000 = 38.0 °C. Most kernels.
    Milli,
    /// Decidegrees Celsius. e.g. 380 = 38.0 °C. Some OEMs.
    Deci,
    /// Whole degrees Celsius. e.g. 38 = 38 °C. Observed on HiSilicon Kirin
    /// CPU/GPU/peri zones.
    Whole,
}

/// Classification bucket. Matches `ThermalZoneEntry.kind` on the wire.
#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
enum ZoneKind {
    Unknown = 0,
    Cpu = 1,
    Gpu = 2,
    Npu = 3,
    Modem = 4,
    Battery = 5,
    Skin = 6,
    Soc = 7,
    Ddr = 8,
}

impl ThermalReader {
    pub fn open() -> Self {
        let vendor = detect_soc_vendor();
        let mut all_zones: Vec<ZoneEntry> = Vec::new();
        let mut best_cpu: Option<(u8, usize)> = None;
        let mut best_gpu: Option<(u8, usize)> = None;

        // Walk all 64 indices; some kernels (HiSilicon Kirin) leave gaps —
        // zone1 missing between zone0 and zone2 is enough to abort an early-
        // break loop and leave us with only soc_thermal. Missing index = skip,
        // not stop.
        for i in 0..64u32 {
            let Ok(raw_type) = read_to_string(format!("/sys/class/thermal/thermal_zone{i}/type")) else { continue };
            let ty = raw_type.trim().to_ascii_lowercase();
            let Some(fd) = CachedSysFile::try_open(&format!("/sys/class/thermal/thermal_zone{i}/temp")) else { continue };
            let kind = classify_zone(&ty);
            let unit = detect_unit(i);
            let idx = all_zones.len();
            all_zones.push(ZoneEntry { name: ty.clone(), kind, temp: fd, unit });

            if let Some(p) = priority_cpu(vendor, &ty) {
                if best_cpu.map_or(true, |(bp, _)| p < bp) {
                    best_cpu = Some((p, idx));
                }
            }
            if let Some(p) = priority_gpu(vendor, &ty) {
                if best_gpu.map_or(true, |(bp, _)| p < bp) {
                    best_gpu = Some((p, idx));
                }
            }
        }

        Self {
            cpu_idx: best_cpu.map(|(_, i)| i),
            gpu_idx: best_gpu.map(|(_, i)| i),
            all_zones,
        }
    }

    /// Sample CPU + GPU summary temps unconditionally. When `include_zones`
    /// is `true`, also sample every other cached zone and return the full
    /// list.
    pub fn sample(&mut self, include_zones: bool) -> ThermalSample {
        if include_zones {
            // Read every zone once, fill both the summary fields and the
            // full zones Vec from the same pass.
            let mut zones = Vec::with_capacity(self.all_zones.len());
            let mut cpu_c_x10 = -1i32;
            let mut gpu_c_x10 = -1i32;
            for (i, z) in self.all_zones.iter_mut().enumerate() {
                let raw = z.temp.read_i64_or_minus1();
                let temp_x10 = convert_to_x10(raw, z.unit);
                if Some(i) == self.cpu_idx { cpu_c_x10 = temp_x10; }
                if Some(i) == self.gpu_idx { gpu_c_x10 = temp_x10; }
                zones.push(ThermalZoneEntry {
                    name: z.name.clone(),
                    kind: z.kind as u8,
                    temp_x10,
                });
            }
            ThermalSample { cpu_c_x10, gpu_c_x10, zones }
        } else {
            // Only read the two summary zones. Avoid the full enumeration.
            let cpu_c_x10 = self.cpu_idx
                .and_then(|i| self.all_zones.get_mut(i))
                .map(|z| convert_to_x10(z.temp.read_i64_or_minus1(), z.unit))
                .unwrap_or(-1);
            let gpu_c_x10 = self.gpu_idx
                .and_then(|i| self.all_zones.get_mut(i))
                .map(|z| convert_to_x10(z.temp.read_i64_or_minus1(), z.unit))
                .unwrap_or(-1);
            ThermalSample { cpu_c_x10, gpu_c_x10, zones: Vec::new() }
        }
    }
}

/// Translate a `thermal_zone*/temp` raw read into °C × 10 using the unit
/// decided at zone-open time. Negative readings keep the legacy "no data"
/// sentinel — many drivers report -40 / -1 when a sensor is offline.
fn convert_to_x10(raw: i64, unit: TempUnit) -> i32 {
    if raw < 0 {
        return -1;
    }
    match unit {
        TempUnit::Milli => (raw / 100) as i32,
        TempUnit::Deci => raw as i32,
        // Saturate to i32::MAX in the absurd "150°C × 10" case, which is well
        // outside i32 range only if the driver lies; in practice we'll see
        // 0..150 which is trivially in range.
        TempUnit::Whole => raw.saturating_mul(10).clamp(i32::MIN as i64, i32::MAX as i64) as i32,
    }
}

/// Decide a zone's reporting unit by reading `temp` once and applying a
/// magnitude rule.
///
/// We deliberately do NOT consult `trip_point_*_temp` first: Huawei Kirin
/// kernels populate trip points in whole degrees Celsius (e.g. `125` for the
/// critical threshold) while the matching `temp` file is in millidegrees
/// (e.g. `35000` for 35 °C). Trusting the trip-point magnitude there flips
/// the unit decision and produces nonsensical readings like 35 000 °C. So
/// we fall back to first-sample detection, which is robust enough in
/// practice — phones boot warm and any decidegree reading at room
/// temperature lands solidly in the deci range (200..9999).
///
/// Default to milli when the first read is unavailable: milli is the
/// overwhelming majority of Android kernels.
fn detect_unit(zone_idx: u32) -> TempUnit {
    if let Ok(s) = read_to_string(format!("/sys/class/thermal/thermal_zone{zone_idx}/temp")) {
        if let Ok(v) = s.trim().parse::<i64>() {
            if v > 0 {
                return classify_unit(v);
            }
        }
    }
    TempUnit::Milli
}

fn classify_unit(positive: i64) -> TempUnit {
    // 10000+ → millidegrees (10 °C floor in milli).
    // 200..9999 → decidegrees (20 °C floor in deci; whole 200 °C is impossible).
    // 1..199 → whole degrees Celsius.
    if positive >= 10_000 {
        TempUnit::Milli
    } else if positive >= 200 {
        TempUnit::Deci
    } else {
        TempUnit::Whole
    }
}

fn classify_zone(ty: &str) -> ZoneKind {
    // Battery is unambiguous and takes priority — some OEM `battery_cpu`
    // zones mention cpu in the name but track the battery pack temp.
    if ty.contains("battery") || ty.starts_with("batt") {
        return ZoneKind::Battery;
    }
    // Modem before NPU — some SoCs expose `npu_modem` etc., catch modem first.
    if ty.contains("modem") || ty.contains("mdm") || ty.contains("mmw") {
        return ZoneKind::Modem;
    }
    if ty.contains("npu") || ty.contains("apu") || ty.contains("dsp") {
        return ZoneKind::Npu;
    }
    if ty.contains("skin") || ty.contains("quiet") || ty.contains("therm") && ty.contains("case") {
        return ZoneKind::Skin;
    }
    if ty.contains("ddr") || ty.contains("lpddr") || ty.contains("memory") {
        return ZoneKind::Ddr;
    }
    // GPU before CPU — GPU zone names on QCOM often contain "cpu" in shared
    // tsens sensor labels but the zone type is consistent.
    if ty == "g3d" || ty.starts_with("g3d") || ty.contains("gpu") || ty.starts_with("mtktsgpu") {
        return ZoneKind::Gpu;
    }
    if ty == "big" || ty == "mid" || ty == "little" || ty.contains("cpu")
        || ty.starts_with("atlas") || ty.starts_with("apollo")
        || ty.starts_with("mngs") || ty.starts_with("mongoose")
        || ty.starts_with("mtktscpu") || ty.starts_with("apc")
        || ty.starts_with("tsens_tz_sensor")
        || (ty.starts_with("cluster") && ty[7..].chars().all(|c| c.is_ascii_digit()))
    {
        return ZoneKind::Cpu;
    }
    if ty == "soc_thermal" || ty.starts_with("soc") || ty.contains("soc_max")
        || ty.starts_with("ap_thermal") || ty == "tsen_max"
    {
        return ZoneKind::Soc;
    }
    ZoneKind::Unknown
}

#[derive(Clone, Copy)]
enum SocVendor {
    Mediatek,
    Qualcomm,
    SamsungExynos,
    GoogleTensor,
    HiSilicon,
    Unknown,
}

fn detect_soc_vendor() -> SocVendor {
    let info = read_to_string("/proc/cpuinfo").unwrap_or_default().to_ascii_lowercase();
    if info.contains("mediatek") || info.contains("mt6") || info.contains("mt8") {
        SocVendor::Mediatek
    } else if info.contains("qualcomm") || info.contains("qcom") || info.contains("msm")
        || info.contains("sdm") || info.contains("sm8") || info.contains("sm7")
    {
        SocVendor::Qualcomm
    } else if info.contains("exynos") || info.contains("samsung") || info.contains("s5e") {
        SocVendor::SamsungExynos
    } else if info.contains("tensor") || info.contains("gs1") || info.contains("gs2") {
        SocVendor::GoogleTensor
    } else if info.contains("0x48") {
        // ARM "implementer" 0x48 = HiSilicon. Kirin's /proc/cpuinfo doesn't
        // carry a "kirin" or "hisilicon" string, so this is the cleanest
        // signal — HiSilicon is the only vendor licensed under that ID.
        SocVendor::HiSilicon
    } else {
        SocVendor::Unknown
    }
}

fn priority_cpu(vendor: SocVendor, ty: &str) -> Option<u8> {
    match vendor {
        SocVendor::Mediatek => {
            if ty.starts_with("mtktscpu") { Some(0) }
            else if ty.starts_with("cpu-big") || ty.starts_with("cpu-little") || ty.starts_with("cpu-mid") { Some(1) }
            else if ty.starts_with("soc_max") || ty == "tsen_max" || ty.starts_with("mtktsap") || ty == "ap_thermal" { Some(2) }
            else if ty.contains("cpu") { Some(3) }
            else { None }
        }
        SocVendor::Qualcomm => {
            if ty.starts_with("cpu-") && ty.ends_with("-usr") { Some(0) }
            else if (ty.starts_with("cpuss") || ty.starts_with("cluster")) && ty.ends_with("-thermal") { Some(1) }
            else if ty.starts_with("cpu") && ty.ends_with("-thermal") { Some(2) }
            else if ty.starts_with("tsens_tz_sensor") { Some(3) }
            else if ty == "soc_thermal" || ty.starts_with("apc") { Some(4) }
            else if ty.contains("cpu") { Some(5) }
            else { None }
        }
        SocVendor::SamsungExynos => {
            if ty == "big" || ty == "mid" || ty == "little" { Some(0) }
            else if ty.starts_with("atlas") || ty.starts_with("apollo")
                || ty.starts_with("mngs") || ty.starts_with("mongoose") { Some(1) }
            else if ty.contains("big_cpu") || ty.contains("little_cpu") || ty.contains("mid_cpu") { Some(2) }
            else if ty.starts_with("exynos") && ty.contains("cpu") { Some(3) }
            else if ty.contains("cpu") { Some(4) }
            else { None }
        }
        SocVendor::GoogleTensor => {
            if ty == "big" || ty == "mid" || ty == "little" { Some(0) }
            else if ty.starts_with("neutral_cpu") || ty.starts_with("cpu-big")
                || ty.starts_with("cpu-mid") || ty.starts_with("cpu-little") { Some(1) }
            else if ty.contains("cpu") { Some(2) }
            else { None }
        }
        SocVendor::HiSilicon => {
            // Kirin: cluster0/1/2 are little/mid/big in turn. Take cluster2
            // (big core complex) as the hottest-likely summary, fall back to
            // any cluster, then the perimeter / soc_thermal aggregates.
            if ty == "cluster2" { Some(0) }
            else if ty == "cluster1" || ty == "cluster0" { Some(1) }
            else if ty.starts_with("cluster") && ty[7..].chars().all(|c| c.is_ascii_digit()) { Some(2) }
            else if ty == "soc_thermal" { Some(3) }
            else if ty == "peri" || ty == "hisec" { Some(4) }
            else if ty.contains("cpu") { Some(5) }
            else { None }
        }
        SocVendor::Unknown => {
            if ty.contains("cpu") { Some(0) }
            else if ty.starts_with("tsens_tz_sensor") { Some(1) }
            else if ty == "soc_thermal" { Some(2) }
            else { None }
        }
    }
}

fn priority_gpu(vendor: SocVendor, ty: &str) -> Option<u8> {
    match vendor {
        SocVendor::Mediatek => {
            if ty.starts_with("mtktsgpu") { Some(0) }
            else if ty.starts_with("gpu") { Some(1) }
            else if ty.contains("gpu") { Some(2) }
            else { None }
        }
        SocVendor::Qualcomm => {
            if ty.starts_with("gpu") && ty.ends_with("-thermal") { Some(0) }
            else if ty.starts_with("gpu") && ty.ends_with("-usr") { Some(1) }
            else if ty.starts_with("tsens_tz_sensor1") { Some(2) }
            else if ty.starts_with("gpu") { Some(3) }
            else if ty.contains("gpu") { Some(4) }
            else { None }
        }
        SocVendor::SamsungExynos | SocVendor::GoogleTensor => {
            if ty == "g3d" { Some(0) }
            else if ty.starts_with("g3d") { Some(1) }
            else if ty.starts_with("gpu") { Some(2) }
            else if ty.contains("gpu") { Some(3) }
            else { None }
        }
        SocVendor::HiSilicon => {
            // Kirin uses the literal name `gpu` for its Mali zone.
            if ty == "gpu" { Some(0) }
            else if ty.starts_with("gpu") { Some(1) }
            else if ty.contains("gpu") { Some(2) }
            else { None }
        }
        SocVendor::Unknown => {
            if ty.contains("gpu") { Some(0) } else { None }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn convert_handles_three_units() {
        // Milli: 48532 → 48.5 °C × 10 = 485
        assert_eq!(convert_to_x10(48_532, TempUnit::Milli), 485);
        // Deci: 485 → 48.5 °C × 10 = 485
        assert_eq!(convert_to_x10(485, TempUnit::Deci), 485);
        // Whole: 38 → 38.0 °C × 10 = 380. This is the Kirin case.
        assert_eq!(convert_to_x10(38, TempUnit::Whole), 380);
        // Negative collapses to "no data" sentinel for all units.
        assert_eq!(convert_to_x10(-1, TempUnit::Milli), -1);
        assert_eq!(convert_to_x10(-40, TempUnit::Whole), -1);
    }

    #[test]
    fn classify_unit_picks_right_bucket() {
        // Trip points typically sit in the 60–110 °C range.
        assert_eq!(classify_unit(60_000), TempUnit::Milli);
        assert_eq!(classify_unit(600), TempUnit::Deci);
        assert_eq!(classify_unit(105), TempUnit::Whole);
        // Boundary: 200 → deci (just into deci range).
        assert_eq!(classify_unit(200), TempUnit::Deci);
        assert_eq!(classify_unit(199), TempUnit::Whole);
        // Boundary: 10000 → milli.
        assert_eq!(classify_unit(10_000), TempUnit::Milli);
        assert_eq!(classify_unit(9_999), TempUnit::Deci);
    }

    #[test]
    fn classify_common_zone_names() {
        assert_eq!(classify_zone("battery") as u8, ZoneKind::Battery as u8);
        assert_eq!(classify_zone("gpuss-0-thermal") as u8, ZoneKind::Gpu as u8);
        assert_eq!(classify_zone("cpu-0-0-usr") as u8, ZoneKind::Cpu as u8);
        assert_eq!(classify_zone("big") as u8, ZoneKind::Cpu as u8);
        assert_eq!(classify_zone("g3d") as u8, ZoneKind::Gpu as u8);
        assert_eq!(classify_zone("modem0") as u8, ZoneKind::Modem as u8);
        assert_eq!(classify_zone("npu_virt") as u8, ZoneKind::Npu as u8);
        assert_eq!(classify_zone("skin-therm") as u8, ZoneKind::Skin as u8);
        assert_eq!(classify_zone("soc_max") as u8, ZoneKind::Soc as u8);
        assert_eq!(classify_zone("ddr-max") as u8, ZoneKind::Ddr as u8);
        // Kirin cluster zones.
        assert_eq!(classify_zone("cluster0") as u8, ZoneKind::Cpu as u8);
        assert_eq!(classify_zone("cluster1") as u8, ZoneKind::Cpu as u8);
        assert_eq!(classify_zone("cluster2") as u8, ZoneKind::Cpu as u8);
    }

    #[test]
    fn hisilicon_priorities_select_kirin_zones() {
        // CPU summary: cluster2 (big core complex) is the preferred summary.
        assert!(priority_cpu(SocVendor::HiSilicon, "cluster2")
            < priority_cpu(SocVendor::HiSilicon, "cluster0"));
        // GPU summary: bare "gpu" wins.
        assert_eq!(priority_gpu(SocVendor::HiSilicon, "gpu"), Some(0));
    }
}
