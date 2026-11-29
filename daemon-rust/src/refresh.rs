//! Display refresh rate: live reading, lock to a fixed rate, LTPO toggle.
//!
//! Live rate, best source first:
//!   1. Qualcomm SDE `measured_fps` sysfs — the panel's real (LTPO) rate.
//!   2. vivo `rms` transact 26 — vendor-reported active rate.
//!   3. SurfaceFlinger active mode (nominal; see `fps::maybe_probe_meta`).
//!
//! Lock: `peak/min_refresh_rate` settings pin DisplayModeDirector, then
//! either vivo `rms` FixRate (31) or the SurfaceFlinger backdoor 1035 forces
//! the exact display mode — while that backdoor is set SF ignores further
//! DisplayModeDirector specs, so vendor frame-rate policies can't undo it.
//!
//! LTPO: OPlus `oplus_vrr_service` dump commands (`disable_adfr`), vivo
//! `vivo_ltpo_setting`.

use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use serde_json::{json, Value};

use crate::binder::{self, Header, FLAG_ONEWAY};
use crate::subproc;

const CMD_TIMEOUT: Duration = Duration::from_secs(5);

const MEASURED_FPS_PATHS: [&str; 3] = [
    "/sys/class/drm/sde-crtc-0/measured_fps",
    "/sys/class/graphics/fb0/measured_fps",
    "/sys/devices/platform/soc/ae00000.qcom,mdss_mdp/drm/card0/card0-sde-crtc-0/measured_fps",
];

#[derive(Clone, Copy, PartialEq, Debug)]
enum Vendor {
    Oplus,
    Vivo,
    Generic,
}

fn vendor() -> Vendor {
    static V: OnceLock<Vendor> = OnceLock::new();
    *V.get_or_init(|| {
        if binder::has_service("oplus_vrr_service") {
            Vendor::Oplus
        } else if subproc::getprop("ro.product.manufacturer").eq_ignore_ascii_case("vivo")
            && binder::has_service("rms")
        {
            Vendor::Vivo
        } else {
            Vendor::Generic
        }
    })
}

// ── Live rate ───────────────────────────────────────────────────────

/// Real refresh rate × 100 from a live source, `None` if this device has
/// none (callers keep the SurfaceFlinger active-mode value).
pub fn live_hz_x100() -> Option<i32> {
    for p in MEASURED_FPS_PATHS {
        if let Some(hz) = std::fs::read_to_string(p).ok().and_then(|s| parse_measured_fps(&s)) {
            return Some(hz);
        }
    }
    if vendor() == Vendor::Vivo {
        return vivo_active_hz().map(|hz| (hz * 100.0).round() as i32);
    }
    None
}

/// `fps: 120.0 duration:500000 frame_count:60` (SDE) or a bare number.
fn parse_measured_fps(text: &str) -> Option<i32> {
    let s = text.find("fps:").map_or(text, |i| &text[i + 4..]).trim_start();
    let end = s.find(|c: char| !(c.is_ascii_digit() || c == '.')).unwrap_or(s.len());
    let hz: f64 = s[..end].parse().ok()?;
    (hz > 0.0 && hz <= 1000.0).then(|| (hz * 100.0).round() as i32)
}

fn vivo_active_hz() -> Option<f32> {
    binder::transact("rms", 26, Header::None, 0, |_| Ok(()), |r| {
        let ex = r.read_i32()?;
        if ex != 0 {
            return Err(ex);
        }
        r.read_f32()
    })
    .ok()
    .filter(|hz| *hz > 0.0)
}

// ── Display modes ───────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
struct Mode {
    id: i32,
    w: i32,
    h: i32,
    hz: f32,
}

/// SurfaceFlinger display modes of the first (internal) display from
/// `dumpsys display`, plus the active SF mode id. These ids — not the
/// framework `Display.Mode` ids — are what backdoor 1035 takes.
///
/// Android 12+: `mSfDisplayModes=` + `DisplayMode{id=..}` entries.
/// Android 10/11: `mDisplayConfigs=` + `DisplayConfig{..}` (id = index).
fn parse_sf_modes(text: &str) -> (Vec<Mode>, Option<i32>) {
    let active = ["mActiveSfDisplayMode=DisplayMode{", "mActiveConfigId=", "mActivePhysIndex="]
        .iter()
        .find_map(|k| {
            let rest = &text[text.find(k)? + k.len()..];
            let rest = rest.strip_prefix("id=").unwrap_or(rest);
            let end = rest.find(|c: char| !(c.is_ascii_digit() || c == '-')).unwrap_or(rest.len());
            rest[..end].parse().ok()
        });

    let Some((start, prefix)) = [("mSfDisplayModes=", "DisplayMode{"), ("mDisplayConfigs=", "DisplayConfig{")]
        .iter()
        .find_map(|(list, prefix)| Some((text.find(list)? + list.len(), *prefix)))
    else {
        return (Vec::new(), active);
    };

    // The list is either inline (`[DisplayMode{..}, DisplayMode{..}]`) or one
    // entry per following line; stop at the first line that isn't an entry.
    let mut modes = Vec::new();
    for (i, line) in text[start..].lines().enumerate() {
        if i > 0 && !line.trim_start().starts_with(prefix) {
            break;
        }
        let mut rest = line;
        while let Some(p) = rest.find(prefix) {
            let body = &rest[p + prefix.len()..];
            let Some(end) = body.find('}') else { break };
            if let Some(m) = parse_mode_fields(&body[..end], modes.len() as i32) {
                modes.push(m);
            }
            rest = &body[end..];
        }
    }
    (modes, active)
}

fn parse_mode_fields(body: &str, index: i32) -> Option<Mode> {
    let field = |keys: &[&str]| -> Option<f32> {
        body.split(", ").find_map(|kv| {
            let (k, v) = kv.split_once('=')?;
            keys.contains(&k.trim()).then(|| v.trim().trim_end_matches(" Hz").parse().ok())?
        })
    };
    Some(Mode {
        id: field(&["id", "modeId"]).map_or(index, |v| v as i32),
        w: field(&["width"])? as i32,
        h: field(&["height"])? as i32,
        hz: field(&["refreshRate", "peakRefreshRate", "vsyncRate", "fps"])?,
    })
}

fn display_modes() -> (Vec<Mode>, Option<i32>) {
    let out = binder::dumpsys("display", &[], CMD_TIMEOUT);
    parse_sf_modes(&String::from_utf8_lossy(&out))
}

/// Modes at the active resolution (all modes when the active one is unknown).
fn modes_at_active_res(modes: &[Mode], active: Option<i32>) -> Vec<Mode> {
    let res = active.and_then(|id| modes.iter().find(|m| m.id == id)).map(|m| (m.w, m.h));
    modes.iter().filter(|m| res.map_or(true, |r| (m.w, m.h) == r)).cloned().collect()
}

fn distinct_rates(modes: &[Mode]) -> Vec<u32> {
    let mut v: Vec<u32> = modes.iter().map(|m| m.hz.round() as u32).collect();
    v.sort_unstable();
    v.dedup();
    v
}

// ── State / lock / unlock ───────────────────────────────────────────

struct LockState {
    hz: Option<u32>,
    /// Setting values before our lock (`None` = was unset), for unlock.
    saved: Vec<(&'static str, &'static str, Option<String>)>,
}

static LOCK: Mutex<LockState> = Mutex::new(LockState { hz: None, saved: Vec::new() });

fn rate_settings() -> Vec<(&'static str, &'static str)> {
    let mut v = vec![("system", "peak_refresh_rate"), ("system", "min_refresh_rate")];
    if vendor() == Vendor::Vivo {
        v.push(("global", "vivo_screen_refresh_rate_mode"));
    }
    v
}

pub fn state() -> Result<Value, String> {
    let (modes, active) = display_modes();
    let at_res = modes_at_active_res(&modes, active);
    let current = live_hz_x100().or_else(|| {
        let id = active?;
        modes.iter().find(|m| m.id == id).map(|m| (m.hz * 100.0).round() as i32)
    });
    let locked = LOCK.lock().map_err(|e| e.to_string())?.hz.or_else(inferred_lock);
    Ok(state_json(
        &format!("{:?}", vendor()).to_lowercase(),
        current.unwrap_or(-1),
        &distinct_rates(&at_res),
        locked,
        ltpo_enabled(),
    ))
}

/// Wire shape of the `refresh_rate_*` reply (app: `RefreshRateState.kt`).
/// Split out of [`state`] so the contract test can pin it without a device.
pub(crate) fn state_json(
    vendor: &str,
    current_hz_x100: i32,
    rates: &[u32],
    locked_hz: Option<u32>,
    ltpo: Option<bool>,
) -> Value {
    json!({
        "vendor": vendor,
        "current_hz_x100": current_hz_x100,
        "rates": rates,
        "locked_hz": locked_hz,
        "ltpo": ltpo,
    })
}

/// A lock left by a previous daemon instance: `min == peak > 0`.
fn inferred_lock() -> Option<u32> {
    let min = setting_get("system", "min_refresh_rate")?.parse::<f32>().ok()?;
    let peak = setting_get("system", "peak_refresh_rate")?.parse::<f32>().ok()?;
    (min > 0.0 && (min - peak).abs() < 0.5).then(|| min.round() as u32)
}

pub fn lock(hz: u32) -> Result<Value, String> {
    let (modes, active) = display_modes();
    let at_res = modes_at_active_res(&modes, active);
    let mode = at_res
        .iter()
        .find(|m| (m.hz - hz as f32).abs() < 1.0)
        .ok_or_else(|| format!("{hz} Hz not in display modes {:?}", distinct_rates(&at_res)))?
        .clone();

    {
        let mut st = LOCK.lock().map_err(|e| e.to_string())?;
        // Snapshot originals once per lock cycle — a retry after a partial
        // failure must not capture our own half-written values. Mark locked
        // before writing so unlock can always roll back.
        // Keys already in `saved` keep their original; any key missing (first
        // lock, or restored by a partially failed unlock, which keeps only
        // the unrestored keys) is captured now, while it holds the original.
        for (ns, k) in rate_settings() {
            if !st.saved.iter().any(|(sns, sk, _)| *sns == ns && *sk == k) {
                let v = setting_get(ns, k);
                st.saved.push((ns, k, v));
            }
        }
        st.hz = Some(hz);
        for (ns, k) in rate_settings() {
            setting_put(ns, k, Some(&hz.to_string()))?;
        }
    }

    match vendor() {
        Vendor::Vivo => vivo_fix_rate(hz)?,
        _ => sf_force_mode(mode.id)?,
    }
    log::info!("refresh: locked {hz} Hz (mode {mode:?}, vendor {:?})", vendor());
    state()
}

pub fn unlock() -> Result<Value, String> {
    match vendor() {
        Vendor::Vivo => vivo_release()?,
        // An invalid id clears SF's backdoor flag (the call itself fails),
        // so DisplayModeDirector's next spec push takes effect again.
        _ => {
            let _ = sf_force_mode(-1);
        }
    }

    // Keep the originals in LOCK until they are restored: a retry after a
    // partial failure must restore them, not fall into the fallback below.
    let saved = LOCK.lock().map_err(|e| e.to_string())?.saved.clone();
    if saved.is_empty() {
        // Lock from a previous daemon instance: originals are gone. Unset
        // the floor and open the ceiling to the fastest mode.
        let (modes, active) = display_modes();
        let max = distinct_rates(&modes_at_active_res(&modes, active)).last().copied();
        setting_put("system", "min_refresh_rate", None)?;
        if let Some(max) = max {
            setting_put("system", "peak_refresh_rate", Some(&max.to_string()))?;
        }
    } else {
        // Restoring the settings is also what makes DisplayModeDirector push
        // fresh specs to SurfaceFlinger.
        // Best-effort: try every key, keep only the ones whose write failed.
        // A read-back mismatch (vendor service reasserting its own value) is
        // not something a retry can fix, so it only warns.
        let mut failed = Vec::new();
        let mut errs = Vec::new();
        for (ns, k, v) in saved {
            if let Err(e) = setting_write(ns, k, v.as_deref()) {
                log::warn!("refresh: restore {ns}/{k} failed: {e}");
                errs.push(e);
                failed.push((ns, k, v));
            } else if let Some(want) = v.as_deref() {
                if let Err(e) = setting_verify(ns, k, want) {
                    log::warn!("refresh: restore {e}");
                }
            }
        }
        if !failed.is_empty() {
            LOCK.lock().map_err(|e| e.to_string())?.saved = failed;
            return Err(errs.join("; "));
        }
    }
    {
        let mut st = LOCK.lock().map_err(|e| e.to_string())?;
        st.hz = None;
        st.saved.clear();
    }
    log::info!("refresh: unlocked");
    state()
}

fn sf_force_mode(id: i32) -> Result<(), String> {
    binder::transact("SurfaceFlinger", 1035, Header::Interface, 0, |p| p.write_i32(id), |_| Ok(()))
}

// ── vivo rms ────────────────────────────────────────────────────────

/// Token both FixRate acquire (31) and release (24) are keyed on.
const VIVO_TOKEN: i64 = 88888;

fn vivo_release() -> Result<(), String> {
    let pid = system_server_pid();
    binder::transact("rms", 24, Header::None, FLAG_ONEWAY, |p| {
        p.write_i32(pid)?;
        p.write_i64(VIVO_TOKEN)
    }, |_| Ok(()))
}

fn vivo_fix_rate(hz: u32) -> Result<(), String> {
    vivo_release()?;
    // Wait for rms to drop the old request before re-acquiring.
    std::thread::sleep(Duration::from_millis(150));
    let pid = system_server_pid();
    binder::transact("rms", 31, Header::None, 0, |p| {
        p.write_i64(VIVO_TOKEN)?;
        p.write_str("FixRate")?;
        p.write_str("OpenMonitorFixedFps")?;
        for v in [-1, 0, hz as i32, 0, 0, 0, 100, 0, pid, 0, 15, 0, 0] {
            p.write_i32(v)?;
        }
        Ok(())
    }, |_| Ok(()))
}

/// rms attributes FixRate requests to system_server.
fn system_server_pid() -> i32 {
    std::fs::read_dir("/proc")
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| e.file_name().to_str()?.parse::<i32>().ok())
        .find(|pid| {
            std::fs::read(format!("/proc/{pid}/cmdline")).is_ok_and(|c| c.starts_with(b"system_server"))
        })
        .unwrap_or(std::process::id() as i32)
}

// ── LTPO ────────────────────────────────────────────────────────────

/// `Some(true)` = LTPO / adaptive refresh on, `None` = unsupported or unknown.
fn ltpo_enabled() -> Option<bool> {
    match vendor() {
        Vendor::Oplus => {
            let out = binder::dump("oplus_vrr_service", &[], CMD_TIMEOUT)?;
            parse_oplus_ltpo(&String::from_utf8_lossy(&out))
        }
        Vendor::Vivo => match setting_get("system", "vivo_ltpo_setting")?.as_str() {
            "1" => Some(true),
            "0" => Some(false),
            _ => None,
        },
        Vendor::Generic => None,
    }
}

/// OPlus VRR dump: LTPO is off when PW mode, the min-fps disable bit
/// (`VrrStateSummary & 2`, else `mDisableMinFps`) or factory mode is set.
/// Newer firmware (OnePlus SM8750, Android 16) drops `mPWMode` /
/// `FactoryMode` entirely, so an absent field doesn't count against "on".
fn parse_oplus_ltpo(text: &str) -> Option<bool> {
    let (mut pw, mut disable_min, mut factory, mut summary) = (None, None, None, None);
    for line in text.lines() {
        let Some(sep) = line.find(':').or_else(|| line.find('=')) else { continue };
        let key = line[..sep].trim();
        let val = line[sep + 1..].split_whitespace().next().unwrap_or("").trim_matches([',', ';']);
        let b = match val {
            "1" | "true" => Some(true),
            "0" | "false" => Some(false),
            _ => None,
        };
        match key {
            "mPWMode" => pw = b,
            "mDisableMinFps" => disable_min = b,
            "FactoryMode" | "mFactoryMode" => factory = b,
            "VrrStateSummary" => summary = val.parse::<i32>().ok().filter(|v| *v >= 0),
            _ => {}
        }
    }
    let disabled = match summary {
        Some(s) => Some(s & 2 != 0),
        None => disable_min,
    };
    if [pw, disabled, factory].contains(&Some(true)) {
        Some(false)
    } else if disabled == Some(false) {
        Some(true)
    } else {
        None
    }
}

pub fn set_ltpo(enabled: bool) -> Result<Value, String> {
    match vendor() {
        Vendor::Oplus => {
            let cmds: [[&str; 2]; 2] = [
                ["disable_adfr", if enabled { "false" } else { "true" }],
                ["disable_adfr_oti_pw", if enabled { "0" } else { "2" }],
            ];
            for args in cmds {
                let out = binder::dump("oplus_vrr_service", &args, CMD_TIMEOUT)
                    .ok_or("oplus_vrr_service unavailable")?;
                let text = String::from_utf8_lossy(&out);
                if text.contains("Permission Denial") || text.contains("Unknown command") {
                    return Err(format!("{}: {}", args[0], text.trim()));
                }
            }
        }
        Vendor::Vivo => {
            let v = if enabled { "1" } else { "0" };
            setting_put("system", "vivo_ltpo_setting", Some(v))?;
        }
        Vendor::Generic => return Err("LTPO control unsupported on this device".into()),
    }
    state()
}

// ── settings ────────────────────────────────────────────────────────

fn setting_get(ns: &str, key: &str) -> Option<String> {
    let (out, _) = subproc::run(&["settings", "get", ns, key], CMD_TIMEOUT);
    let v = String::from_utf8_lossy(&out).trim().to_string();
    (!v.is_empty() && v != "null").then_some(v)
}

/// `Some` = put + read-back check, `None` = delete.
fn setting_put(ns: &str, key: &str, value: Option<&str>) -> Result<(), String> {
    setting_write(ns, key, value)?;
    match value {
        Some(want) => setting_verify(ns, key, want),
        None => Ok(()),
    }
}

/// `settings put` (or `delete` for `None`) without reading back.
fn setting_write(ns: &str, key: &str, value: Option<&str>) -> Result<(), String> {
    let argv = match value {
        Some(v) => vec!["settings", "put", ns, key, v],
        None => vec!["settings", "delete", ns, key],
    };
    let (_, ok) = subproc::run(&argv, CMD_TIMEOUT);
    if !ok {
        return Err(format!("{argv:?} failed"));
    }
    Ok(())
}

/// Read `ns/key` back and check it took `want` (numerically when both parse).
fn setting_verify(ns: &str, key: &str, want: &str) -> Result<(), String> {
    let got = setting_get(ns, key);
    let same = match (got.as_deref().and_then(|g| g.parse::<f32>().ok()), want.parse::<f32>().ok()) {
        (Some(a), Some(b)) => (a - b).abs() < 0.01,
        _ => got.as_deref() == Some(want),
    };
    if same { Ok(()) } else { Err(format!("{ns}/{key} read back {got:?}, wanted {want}")) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn measured_fps_formats() {
        assert_eq!(parse_measured_fps("fps: 120.0 duration:500000 frame_count:60\n"), Some(12000));
        assert_eq!(parse_measured_fps("fps:59.9\n"), Some(5990));
        assert_eq!(parse_measured_fps("90\n"), Some(9000));
        assert_eq!(parse_measured_fps("fps: 0.0 duration:0"), None);
        assert_eq!(parse_measured_fps("garbage"), None);
    }

    const DISPLAY_A14: &str = "\
  mPhysicalDisplayId=4619827259835644672
    mActiveSfDisplayMode=DisplayMode{id=1, width=1440, height=3200, xDpi=500.0, yDpi=500.0, peakRefreshRate=120.0, vsyncRate=120.0, appVsyncOffsetNanos=0, presentationDeadlineNanos=0, group=0}
    mSfDisplayModes=
      DisplayMode{id=0, width=1440, height=3200, xDpi=500.0, yDpi=500.0, peakRefreshRate=60.0, vsyncRate=60.0, group=0}
      DisplayMode{id=1, width=1440, height=3200, xDpi=500.0, yDpi=500.0, peakRefreshRate=120.0, vsyncRate=120.0, group=0}
      DisplayMode{id=2, width=1080, height=2400, xDpi=500.0, yDpi=500.0, peakRefreshRate=90.0, vsyncRate=90.0, group=0}
    mSupportedModes=
      DisplayModeRecord{mMode={id=1, width=1440, height=3200, fps=60.0}}
  mSfDisplayModes=
      DisplayMode{id=9, width=100, height=100, refreshRate=30.0}
";

    #[test]
    fn sf_modes_line_list() {
        let (modes, active) = parse_sf_modes(DISPLAY_A14);
        assert_eq!(active, Some(1));
        assert_eq!(modes.len(), 3, "second display's modes must not leak in");
        assert_eq!(modes[2], Mode { id: 2, w: 1080, h: 2400, hz: 90.0 });
        assert_eq!(distinct_rates(&modes_at_active_res(&modes, active)), vec![60, 120]);
    }

    #[test]
    fn sf_modes_inline_and_legacy() {
        let inline = "mSfDisplayModes=[DisplayMode{id=0, width=1080, height=2400, refreshRate=60.0}, DisplayMode{id=1, width=1080, height=2400, refreshRate=120.0}]\nmActiveSfDisplayMode=DisplayMode{id=0, width=1080, height=2400, refreshRate=60.0}";
        let (modes, active) = parse_sf_modes(inline);
        assert_eq!((modes.len(), active), (2, Some(0)));
        assert_eq!(modes[1].hz, 120.0);

        let legacy = "mActiveConfigId=1\nmDisplayConfigs=[DisplayConfig{width=1080, height=2340, xDpi=1.0, yDpi=1.0, refreshRate=60.0}, DisplayConfig{width=1080, height=2340, xDpi=1.0, yDpi=1.0, refreshRate=90.0}]";
        let (modes, active) = parse_sf_modes(legacy);
        assert_eq!(active, Some(1));
        assert_eq!(modes.iter().map(|m| (m.id, m.hz as u32)).collect::<Vec<_>>(), vec![(0, 60), (1, 90)]);
    }

    #[test]
    fn oplus_ltpo_parsing() {
        assert_eq!(parse_oplus_ltpo("mPWMode: false\nmDisableMinFps: false\n"), Some(true));
        assert_eq!(parse_oplus_ltpo("mPWMode: false\nmDisableMinFps: true\n"), Some(false));
        assert_eq!(parse_oplus_ltpo("mPWMode=0\nVrrStateSummary: 2\nFactoryMode: false"), Some(false));
        assert_eq!(parse_oplus_ltpo("mPWMode=0\nVrrStateSummary: 1\nFactoryMode: false"), Some(true));
        assert_eq!(parse_oplus_ltpo("mPWMode: true\nVrrStateSummary: 1\n"), Some(false));
        assert_eq!(parse_oplus_ltpo("mPWMode: false\n"), None);
        assert_eq!(parse_oplus_ltpo("nothing"), None);
        // OnePlus SM8750 / Android 16: only the summary is printed.
        let sm8750 = "  OPlusRefreshRateService:\n    Stealth Mode: false\n    ADFR support: 0\n    VrrState: \n        source: 0, state: 1\n    VrrStateSummary: 1\n";
        assert_eq!(parse_oplus_ltpo(sm8750), Some(true));
    }
}
