//! State-diff QMI indications into `CellularEvent`s (Path B).
//!
//! The daemon already streams indications from the live modem via
//! [`crate::diag::session::DiagSession::subscribe_indications`] — that
//! data drives the Cellular tab signal info and is real (not synth).
//! This module tails the same stream, remembers the last value of a
//! handful of fields, and emits one `CellularEvent` per material
//! transition. The events tab fans the result in alongside the
//! synth/replayed DIAG-log-sourced events from `recognise.rs`.
//!
//! Schema reference: `crate::diag::json` documents the JSON shape of
//! every indication source. The fields this module reads:
//!
//! - `sig_info` → `lte.rsrp_dbm` (signal drop / recover)
//! - `sys_info` → `lte_srv_status`, `nr5g_srv_status`, `serving_plmn`,
//!   `is_nr5g_sa`, `is_endc_nsa` (registration / PLMN / RAT)
//! - `rf_band`  → `entries[].active_band` (band change)
//!
//! Outstanding (not in the indication JSON today): `cell_id`,
//! roaming flag — `RealServingCellChange` / `RealRoamingStateChange`
//! deferred until those fields are added to the payload.
//!
//! Defensive parsing: every `payload.get(...)` is fallible. A missing
//! field skips the comparison silently so a partial payload from a new
//! firmware revision never crashes the worker.

use serde_json::Value;

use crate::diag::session::DiagIndication;

use super::event::{CellularEvent, EventCategory, EventKind, EventOutcome, Rat};

/// Threshold for RSRP drop / recover events, in dB. Picked to match
/// what the SignalInfo App view treats as a meaningful step (smaller
/// deltas are noise even on a stationary handset).
const RSRP_DELTA_DB: i32 = 8;

/// Last-observed values for every field we diff. All `Option` so the
/// first indication never produces a phantom transition.
#[derive(Debug, Default, Clone)]
pub struct QmiStateTracker {
    last_lte_rsrp_dbm: Option<i32>,
    last_lte_srv_status: Option<u8>,
    last_nr5g_srv_status: Option<u8>,
    last_plmn: Option<String>,
    last_rat: Option<RatTag>,
    last_band_per_radio: Vec<(u8, u16)>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RatTag {
    None,
    LteOnly,
    Nr5gSa,
    EndcNsa,
}

impl QmiStateTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Diff one indication against the last-seen state. Returns zero
    /// or more events, depending on how many fields changed.
    pub fn on_indication(&mut self, ind: &DiagIndication) -> Vec<CellularEvent> {
        match ind.source {
            "sig_info" => self.on_sig_info(ind),
            "sys_info" => self.on_sys_info(ind),
            "rf_band" => self.on_rf_band(ind),
            _ => Vec::new(),
        }
    }

    fn on_sig_info(&mut self, ind: &DiagIndication) -> Vec<CellularEvent> {
        // The JSON is `{ "lte": {"rsrp_dbm": ...}, ... }`. Only LTE
        // is wired today — NR5G RSRP is captured separately by the
        // SignalInfo path and not yet diffed here.
        let lte_rsrp = ind
            .payload
            .get("lte")
            .and_then(|v| v.get("rsrp_dbm"))
            .and_then(Value::as_i64)
            .map(|x| x as i32);
        let Some(curr) = lte_rsrp else { return Vec::new() };
        let prev = self.last_lte_rsrp_dbm;
        self.last_lte_rsrp_dbm = Some(curr);
        let Some(prev) = prev else { return Vec::new() };
        let delta = curr - prev;
        if delta <= -RSRP_DELTA_DB {
            vec![signal_event(
                EventKind::RealSignalDrop,
                ind.ts_us,
                prev,
                curr,
                EventOutcome::Failure,
            )]
        } else if delta >= RSRP_DELTA_DB {
            vec![signal_event(
                EventKind::RealSignalRecover,
                ind.ts_us,
                prev,
                curr,
                EventOutcome::Success,
            )]
        } else {
            Vec::new()
        }
    }

    fn on_sys_info(&mut self, ind: &DiagIndication) -> Vec<CellularEvent> {
        let mut out = Vec::new();
        let p = &ind.payload;
        let lte = p.get("lte_srv_status").and_then(Value::as_u64).map(|x| x as u8);
        let nr = p.get("nr5g_srv_status").and_then(Value::as_u64).map(|x| x as u8);
        let plmn = p.get("serving_plmn").and_then(Value::as_str).map(str::to_owned);
        let is_sa = p.get("is_nr5g_sa").and_then(Value::as_bool).unwrap_or(false);
        let is_nsa = p.get("is_endc_nsa").and_then(Value::as_bool).unwrap_or(false);

        // Registration: emit one event per radio whose srv_status flipped.
        if let Some(curr) = lte {
            if let Some(prev) = self.last_lte_srv_status {
                if prev != curr {
                    out.push(reg_event(Rat::Lte, ind.ts_us, prev, curr));
                }
            }
            self.last_lte_srv_status = Some(curr);
        }
        if let Some(curr) = nr {
            if let Some(prev) = self.last_nr5g_srv_status {
                if prev != curr {
                    out.push(reg_event(Rat::Nr5g, ind.ts_us, prev, curr));
                }
            }
            self.last_nr5g_srv_status = Some(curr);
        }

        // PLMN: any string change. Empty string treated as a real
        // value too — going from "" to a real PLMN counts as a change
        // because the App shows "(unknown)" for empty.
        if let Some(curr) = plmn {
            let changed = self
                .last_plmn
                .as_ref()
                .map(|prev| prev != &curr)
                .unwrap_or(false);
            if changed {
                out.push(plmn_event(
                    ind.ts_us,
                    self.last_plmn.clone().unwrap_or_default(),
                    curr.clone(),
                ));
            }
            self.last_plmn = Some(curr);
        }

        // RAT tag derived from the combination of srv_status + sa/nsa flags.
        let curr_rat = classify_rat(lte, nr, is_sa, is_nsa);
        if let Some(prev) = self.last_rat {
            if prev != curr_rat {
                out.push(rat_event(ind.ts_us, prev, curr_rat));
            }
        }
        self.last_rat = Some(curr_rat);

        out
    }

    fn on_rf_band(&mut self, ind: &DiagIndication) -> Vec<CellularEvent> {
        // Payload: `{"entries": [{"radio_if": u8, "active_band": u16, ...}, ...]}`.
        let entries = match ind.payload.get("entries").and_then(Value::as_array) {
            Some(a) => a,
            None => return Vec::new(),
        };
        let mut curr: Vec<(u8, u16)> = Vec::with_capacity(entries.len());
        for e in entries {
            let radio_if = e.get("radio_if").and_then(Value::as_u64).map(|x| x as u8);
            let band = e.get("active_band").and_then(Value::as_u64).map(|x| x as u16);
            if let (Some(r), Some(b)) = (radio_if, band) {
                curr.push((r, b));
            }
        }
        let mut out = Vec::new();
        // Emit one event per radio whose band changed.
        for (r, b) in &curr {
            let prev = self.last_band_per_radio.iter().find(|(rr, _)| rr == r).map(|(_, bb)| *bb);
            if let Some(prev_band) = prev {
                if prev_band != *b {
                    out.push(band_event(ind.ts_us, *r, prev_band, *b));
                }
            }
        }
        self.last_band_per_radio = curr;
        out
    }
}

fn classify_rat(
    lte: Option<u8>,
    nr: Option<u8>,
    is_sa: bool,
    is_nsa: bool,
) -> RatTag {
    // srv_status: 0=no_service 1=limited 2=available 3=limited_regional
    // 4=power_save. Anything ≥ 2 is "registered enough".
    let lte_up = matches!(lte, Some(s) if s == 2);
    let nr_up = matches!(nr, Some(s) if s == 2);
    if is_sa && nr_up {
        RatTag::Nr5gSa
    } else if is_nsa && lte_up {
        RatTag::EndcNsa
    } else if lte_up {
        RatTag::LteOnly
    } else {
        RatTag::None
    }
}

fn signal_event(
    kind: EventKind,
    ts_us: u64,
    prev: i32,
    curr: i32,
    outcome: EventOutcome,
) -> CellularEvent {
    let delta = curr - prev;
    let summary = match kind {
        EventKind::RealSignalDrop => {
            format!("LTE RSRP dropped {prev} dBm → {curr} dBm ({delta} dB)")
        }
        EventKind::RealSignalRecover => {
            format!("LTE RSRP recovered {prev} dBm → {curr} dBm (+{delta} dB)")
        }
        _ => format!("LTE RSRP {prev} → {curr}"),
    };
    CellularEvent {
        timestamp_ms: us_to_ms(ts_us),
        rat: Rat::Lte,
        category: EventCategory::Cell,
        outcome,
        kind,
        summary,
        details: serde_json::json!({
            "prev_rsrp_dbm": prev,
            "curr_rsrp_dbm": curr,
            "delta_db": delta,
        }),
        // QMI indications always come from the live modem.
        source: "qmi".into(),
    }
}

fn reg_event(rat: Rat, ts_us: u64, prev: u8, curr: u8) -> CellularEvent {
    let outcome = match curr {
        2 => EventOutcome::Success,
        0 | 4 => EventOutcome::Failure,
        _ => EventOutcome::InProgress,
    };
    let summary = format!(
        "{} registration {} → {}",
        match rat {
            Rat::Lte => "LTE",
            Rat::Nr5g => "NR5G",
            Rat::Unknown => "?",
        },
        srv_status_text(prev),
        srv_status_text(curr),
    );
    CellularEvent {
        timestamp_ms: us_to_ms(ts_us),
        rat,
        category: EventCategory::Nas,
        outcome,
        kind: EventKind::RealRegistrationStateChange,
        summary,
        details: serde_json::json!({
            "prev_srv_status": prev,
            "curr_srv_status": curr,
        }),
        source: "qmi".into(),
    }
}

fn plmn_event(ts_us: u64, prev: String, curr: String) -> CellularEvent {
    let summary = format!("PLMN {} → {}", display_plmn(&prev), display_plmn(&curr));
    CellularEvent {
        timestamp_ms: us_to_ms(ts_us),
        rat: Rat::Unknown,
        category: EventCategory::Nas,
        outcome: EventOutcome::InProgress,
        kind: EventKind::RealPlmnChange,
        summary,
        details: serde_json::json!({
            "prev_plmn": prev,
            "curr_plmn": curr,
        }),
        source: "qmi".into(),
    }
}

fn rat_event(ts_us: u64, prev: RatTag, curr: RatTag) -> CellularEvent {
    let summary = format!("RAT {} → {}", rat_tag_text(prev), rat_tag_text(curr));
    let outcome = match curr {
        RatTag::None => EventOutcome::Failure,
        _ => EventOutcome::Success,
    };
    let rat = match curr {
        RatTag::Nr5gSa | RatTag::EndcNsa => Rat::Nr5g,
        RatTag::LteOnly => Rat::Lte,
        RatTag::None => Rat::Unknown,
    };
    CellularEvent {
        timestamp_ms: us_to_ms(ts_us),
        rat,
        category: EventCategory::Nas,
        outcome,
        kind: EventKind::RealRatChange,
        summary,
        details: serde_json::json!({
            "prev_rat": rat_tag_text(prev),
            "curr_rat": rat_tag_text(curr),
        }),
        source: "qmi".into(),
    }
}

fn band_event(ts_us: u64, radio_if: u8, prev: u16, curr: u16) -> CellularEvent {
    let rat = match radio_if {
        8 => Rat::Lte,
        9 | 12 => Rat::Nr5g,
        _ => Rat::Unknown,
    };
    let summary = format!(
        "{} active band {prev} → {curr}",
        match rat {
            Rat::Lte => "LTE",
            Rat::Nr5g => "NR5G",
            Rat::Unknown => "?",
        }
    );
    CellularEvent {
        timestamp_ms: us_to_ms(ts_us),
        rat,
        category: EventCategory::Cell,
        outcome: EventOutcome::InProgress,
        kind: EventKind::RealBandChange,
        summary,
        details: serde_json::json!({
            "radio_if": radio_if,
            "prev_band": prev,
            "curr_band": curr,
        }),
        source: "qmi".into(),
    }
}

fn srv_status_text(s: u8) -> &'static str {
    match s {
        0 => "no_service",
        1 => "limited",
        2 => "available",
        3 => "limited_regional",
        4 => "power_save",
        _ => "unknown",
    }
}

fn rat_tag_text(t: RatTag) -> &'static str {
    match t {
        RatTag::None => "none",
        RatTag::LteOnly => "lte",
        RatTag::Nr5gSa => "nr5g_sa",
        RatTag::EndcNsa => "endc_nsa",
    }
}

fn display_plmn(s: &str) -> &str {
    if s.is_empty() {
        "(none)"
    } else {
        s
    }
}

/// Convert the indication timestamp (microseconds since epoch) to the
/// epoch-millis the `CellularEvent` wire format uses.
fn us_to_ms(ts_us: u64) -> i64 {
    (ts_us / 1_000) as i64
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn ind(source: &'static str, payload: Value) -> DiagIndication {
        DiagIndication {
            source,
            ts_us: 1_000_000, // 1 second since epoch — keeps ms math obvious
            payload,
        }
    }

    #[test]
    fn first_indication_emits_nothing() {
        // First sample seeds state, never emits.
        let mut t = QmiStateTracker::new();
        let evs = t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -90}})));
        assert!(evs.is_empty(), "first sig_info must not emit");
        let evs = t.on_indication(&ind(
            "sys_info",
            json!({"lte_srv_status": 2, "serving_plmn": "46000"}),
        ));
        assert!(evs.is_empty(), "first sys_info must not emit");
    }

    #[test]
    fn signal_drop_above_threshold() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -90}})));
        let evs = t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -100}})));
        assert_eq!(evs.len(), 1);
        assert_eq!(evs[0].kind, EventKind::RealSignalDrop);
        assert_eq!(evs[0].outcome, EventOutcome::Failure);
        assert_eq!(evs[0].details["delta_db"], -10);
    }

    #[test]
    fn signal_below_threshold_is_silent() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -90}})));
        let evs = t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -95}})));
        assert!(evs.is_empty(), "5 dB drop must not trigger 8 dB threshold");
    }

    #[test]
    fn signal_recover_above_threshold() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -110}})));
        let evs = t.on_indication(&ind("sig_info", json!({"lte": {"rsrp_dbm": -100}})));
        assert_eq!(evs.len(), 1);
        assert_eq!(evs[0].kind, EventKind::RealSignalRecover);
        assert_eq!(evs[0].outcome, EventOutcome::Success);
    }

    #[test]
    fn registration_state_flip_emits() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind("sys_info", json!({"lte_srv_status": 2})));
        let evs = t.on_indication(&ind("sys_info", json!({"lte_srv_status": 1})));
        let regs: Vec<_> = evs
            .iter()
            .filter(|e| e.kind == EventKind::RealRegistrationStateChange)
            .collect();
        assert_eq!(regs.len(), 1);
        assert_eq!(regs[0].rat, Rat::Lte);
        assert_eq!(regs[0].details["prev_srv_status"], 2);
        assert_eq!(regs[0].details["curr_srv_status"], 1);
    }

    #[test]
    fn plmn_change_emits() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind(
            "sys_info",
            json!({"lte_srv_status": 2, "serving_plmn": "46000"}),
        ));
        let evs = t.on_indication(&ind(
            "sys_info",
            json!({"lte_srv_status": 2, "serving_plmn": "46001"}),
        ));
        let plmn: Vec<_> = evs
            .iter()
            .filter(|e| e.kind == EventKind::RealPlmnChange)
            .collect();
        assert_eq!(plmn.len(), 1);
        assert_eq!(plmn[0].details["curr_plmn"], "46001");
    }

    #[test]
    fn rat_change_lte_to_endc() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind(
            "sys_info",
            json!({"lte_srv_status": 2, "is_endc_nsa": false, "is_nr5g_sa": false}),
        ));
        let evs = t.on_indication(&ind(
            "sys_info",
            json!({"lte_srv_status": 2, "is_endc_nsa": true, "is_nr5g_sa": false}),
        ));
        let rat_evs: Vec<_> = evs
            .iter()
            .filter(|e| e.kind == EventKind::RealRatChange)
            .collect();
        assert_eq!(rat_evs.len(), 1);
        assert_eq!(rat_evs[0].rat, Rat::Nr5g);
        assert_eq!(rat_evs[0].details["prev_rat"], "lte");
        assert_eq!(rat_evs[0].details["curr_rat"], "endc_nsa");
    }

    #[test]
    fn band_change_emits_per_radio() {
        let mut t = QmiStateTracker::new();
        t.on_indication(&ind(
            "rf_band",
            json!({"entries": [{"radio_if": 8, "active_band": 3}]}),
        ));
        let evs = t.on_indication(&ind(
            "rf_band",
            json!({"entries": [{"radio_if": 8, "active_band": 7}]}),
        ));
        let band: Vec<_> = evs
            .iter()
            .filter(|e| e.kind == EventKind::RealBandChange)
            .collect();
        assert_eq!(band.len(), 1);
        assert_eq!(band[0].rat, Rat::Lte);
        assert_eq!(band[0].details["prev_band"], 3);
        assert_eq!(band[0].details["curr_band"], 7);
    }

    #[test]
    fn missing_fields_are_no_ops() {
        // Empty payloads and unknown sources must not crash and must
        // not produce events.
        let mut t = QmiStateTracker::new();
        let evs = t.on_indication(&ind("sig_info", json!({})));
        assert!(evs.is_empty());
        let evs = t.on_indication(&ind("sys_info", json!({})));
        assert!(evs.is_empty());
        let evs = t.on_indication(&ind("rf_band", json!({})));
        assert!(evs.is_empty());
        let evs = t.on_indication(&ind("serving_system", json!({"raw_len": 12})));
        assert!(evs.is_empty());
        let evs = t.on_indication(&ind("totally_unknown_source", json!({"x": 1})));
        assert!(evs.is_empty());
    }

    #[test]
    fn unchanged_payload_is_silent() {
        let mut t = QmiStateTracker::new();
        let p = json!({"lte_srv_status": 2, "serving_plmn": "46000"});
        t.on_indication(&ind("sys_info", p.clone()));
        let evs = t.on_indication(&ind("sys_info", p));
        // RAT seeded as LteOnly on first call → second call same → no
        // RAT event. Registration seeded too. PLMN unchanged.
        assert!(evs.is_empty(), "identical replay must not emit: {evs:?}");
    }

    #[test]
    fn ts_us_to_ms_conversion() {
        // 2_500_000 µs = 2_500 ms exactly.
        let mut t = QmiStateTracker::new();
        t.on_indication(&DiagIndication {
            source: "sig_info",
            ts_us: 1_000_000,
            payload: json!({"lte": {"rsrp_dbm": -90}}),
        });
        let evs = t.on_indication(&DiagIndication {
            source: "sig_info",
            ts_us: 2_500_000,
            payload: json!({"lte": {"rsrp_dbm": -100}}),
        });
        assert_eq!(evs.len(), 1);
        assert_eq!(evs[0].timestamp_ms, 2_500);
    }
}
