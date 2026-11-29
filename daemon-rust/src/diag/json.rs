//! JSON projection helpers — convert decoded QMI structs to the
//! `serde_json::Value` shape the App expects on the wire.
//!
//! Field naming convention:
//!
//! - power → `_dbm`; scaled → `_0p1dbm` / `_0p5db`.
//! - hex IDs string-encoded with no `0x` prefix, fixed length to avoid
//!   JS bigint precision loss.
//! - enums emit raw value alongside human-readable `_text`.
//!
//! Daemon does **no** UI-facing transformation here (e.g. dividing
//! `snr_0p1db` by 10 to get a float). The App is the only layer that
//! does that, so daemon and App agree on the raw representation.

use serde_json::{json, Value};

use crate::diag::dms::{
    BandCapabilities, DeviceRevId, Ids, OperatingMode, OperatingModeResp, SoftwareVersion,
    StringResponse,
};
use crate::diag::nas::{
    CellLocationInfo, HomeNetwork, LegacySignalStrength, LteCphyCaInfo, LteServingCell,
    Nr5gServingCell, OperatorName, RfBandInfo, RxChain, SignalInfo, SysInfo, TxInfo,
    TxRxInfo,
};
use crate::diag::session::SessionStatus;

pub fn signal_info_to_json(s: &SignalInfo) -> Value {
    let lte = s.lte.map(|v| {
        json!({
            "rssi_dbm": v.rssi_dbm,
            "rsrq_db": v.rsrq_db,
            "rsrp_dbm": v.rsrp_dbm,
            "snr_0p1db": v.snr_0p1db,
        })
    });
    let nr5g = s.nr5g.map(|v| {
        json!({
            "rsrp_dbm": v.rsrp_dbm,
            "snr_0p1db": v.snr_0p1db,
        })
    });
    let nr5g_ext = s.nr5g_ext.map(|v| {
        json!({
            "rsrq_0p5db": v.rsrq_0p5db,
        })
    });
    let gsm = s.gsm.map(|v| json!({"rssi_dbm": v.rssi_dbm}));
    let wcdma = s.wcdma.map(|v| {
        json!({
            "rssi_dbm": v.rssi_dbm,
            "ecio_0p5db_neg": v.ecio_0p5db_neg,
        })
    });
    json!({
        "lte": lte,
        "nr5g": nr5g,
        "nr5g_ext": nr5g_ext,
        "gsm": gsm,
        "wcdma": wcdma,
    })
}

pub fn legacy_signal_to_json(s: &LegacySignalStrength) -> Value {
    json!({
        "strength_dbm": s.strength_dbm,
        "radio_if": s.radio_if,
        "radio_if_text": legacy_radio_if_text(s.radio_if),
    })
}

pub fn ids_to_json(i: &Ids) -> Value {
    let per_slot: Vec<Value> = i
        .imei_per_slot
        .iter()
        .map(|(slot, imei)| json!({"slot": slot, "imei": imei}))
        .collect();
    json!({
        "esn": i.esn,
        "imei": i.imei,
        "meid": i.meid,
        "imei_sv": i.imei_sv,
        "imei_per_slot": per_slot,
    })
}

pub fn device_rev_to_json(d: &DeviceRevId) -> Value {
    json!({
        "baseband_version": d.baseband_version,
        "boot_code_revision": d.boot_code_revision,
        "pri_revision": d.pri_revision,
    })
}

pub fn software_version_to_json(s: &SoftwareVersion) -> Value {
    json!({"version": s.version})
}

pub fn operating_mode_to_json(m: &OperatingModeResp) -> Value {
    let mode_raw = m.mode.map(|x| x as u8);
    let mode_text = m.mode.map(operating_mode_text);
    json!({
        "mode": mode_raw,
        "mode_text": mode_text,
        "offline_reason": m.offline_reason,
    })
}

pub fn band_capabilities_to_json(c: &BandCapabilities) -> Value {
    let lte_hex = c.lte_bitmask.map(|m| format!("{m:016x}"));
    let vendor_tlv10_hex = c.vendor_tlv10_raw.map(|arr| {
        let s: Vec<String> = arr.iter().map(|b| format!("{b:02x}")).collect();
        s.join("")
    });
    json!({
        "legacy_bitmask_hex": c.legacy_bitmask.map(|m| format!("{m:016x}")),
        "lte_bitmask_hex": lte_hex,
        // TLV 0x12 — sub-6 band list (LTE+NR refarmable on Snapdragon).
        "bands_tlv12": c.bands_tlv12,
        // TLV 0x13 — NR5G FR1 band list (subset; includes n77/n78 etc).
        "bands_tlv13": c.bands_tlv13,
        "vendor_tlv10_raw_hex": vendor_tlv10_hex,
    })
}

pub fn string_response_to_json(s: &StringResponse) -> Value {
    json!({"value": s.value})
}

pub fn sys_info_to_json(s: &SysInfo) -> Value {
    json!({
        "lte_srv_status": s.lte_srv_status,
        "nr5g_srv_status": s.nr5g_srv_status,
        "nr5g_srv_status_text": s.nr5g_srv_status.map(srv_status_text),
        "endc_value": s.endc_value,
        "is_nr5g_sa": s.is_nr5g_sa(),
        "is_endc_nsa": s.is_endc_nsa(),
        "serving_plmn": s.serving_plmn,
    })
}

pub fn cell_location_to_json(c: &CellLocationInfo) -> Value {
    let nr = c.nr5g_serving.map(nr5g_serving_to_json);
    let lte = c.lte_serving.as_ref().map(lte_serving_to_json);
    json!({
        "nr5g_arfcn": c.nr5g_arfcn,
        "nr5g_serving": nr,
        "lte_serving": lte,
        "serving_plmn_ascii": c.serving_plmn_ascii,
    })
}

fn lte_serving_to_json(s: &LteServingCell) -> Value {
    json!({
        "ue_in_idle": s.ue_in_idle,
        "mcc": s.mcc,
        "mnc": s.mnc,
        "tac": s.tac,
        "tac_hex": format!("{:04x}", s.tac),
        "global_cell_id": s.global_cell_id,
        "global_cell_id_hex": format!("{:08x}", s.global_cell_id),
    })
}

pub fn tx_rx_info_to_json(t: &TxRxInfo) -> Value {
    json!({
        "rx0": t.rx0.map(rx_chain_to_json),
        "rx1": t.rx1.map(rx_chain_to_json),
        "rx2": t.rx2.map(rx_chain_to_json),
        "rx3": t.rx3.map(rx_chain_to_json),
        "tx": t.tx.map(tx_info_to_json),
    })
}

fn rx_chain_to_json(c: RxChain) -> Value {
    json!({
        "is_radio_tuned": c.is_radio_tuned,
        "rx_power_0p1dbm": c.rx_power_0p1dbm,
        "ecio_0p1db": c.ecio_0p1db,
        "rsrp_0p1dbm": c.rsrp_0p1dbm,
        "phase": c.phase,
        "rsrq_0p1db": c.rsrq_0p1db,
    })
}

fn tx_info_to_json(t: TxInfo) -> Value {
    json!({
        "is_in_traffic": t.is_in_traffic,
        "tx_power_0p1dbm": t.tx_power_0p1dbm,
    })
}

fn nr5g_serving_to_json(s: Nr5gServingCell) -> Value {
    json!({
        "mcc": s.mcc,
        "mnc": s.mnc,
        "tac": s.tac,
        "tac_hex": format!("{:06x}", s.tac),
        "nci": s.nci,
        "nci_hex": format!("{:09x}", s.nci),
        "pci": s.pci,
        "rsrp_raw": s.rsrp_raw,
        "rsrq_raw": s.rsrq_raw,
        "snr_0p1db": s.snr_0p1db,
    })
}

pub fn lte_cphy_ca_to_json(c: &LteCphyCaInfo) -> Value {
    json!({
        "ca_active": c.ca_active,
    })
}

pub fn rf_band_info_to_json(r: &RfBandInfo) -> Value {
    let entries: Vec<Value> = r
        .entries
        .iter()
        .map(|e| {
            json!({
                "radio_if": e.radio_if,
                "radio_if_text": rf_radio_if_text(e.radio_if),
                "active_band": e.active_band,
                "active_channel": e.active_channel,
            })
        })
        .collect();
    json!({"entries": entries})
}

pub fn home_network_to_json(h: &HomeNetwork) -> Value {
    json!({
        "mcc": h.mcc,
        "mnc": h.mnc,
        "description": h.description,
    })
}

pub fn operator_name_to_json(o: &OperatorName) -> Value {
    json!({"name": o.name})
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

fn rf_radio_if_text(r: u8) -> &'static str {
    match r {
        0 => "no_service",
        1 => "cdma1x",
        2 => "evdo",
        3 => "amps",
        4 => "gsm",
        5 => "umts",
        8 => "lte",
        9 => "nr5g",
        12 => "nr5g_vendor",
        _ => "unknown",
    }
}

pub fn session_status_to_json(s: &SessionStatus) -> Value {
    let svc_hex: Vec<String> = s
        .announced_service_ids
        .iter()
        .map(|id| format!("0x{id:02x}"))
        .collect();
    json!({
        "nas_available": s.nas_available,
        "dms_available": s.dms_available,
        "announced_servers": s.announced_servers,
        "announced_service_ids_hex": svc_hex,
    })
}

fn operating_mode_text(m: OperatingMode) -> &'static str {
    match m {
        OperatingMode::Online => "online",
        OperatingMode::LowPower => "low_power",
        OperatingMode::FactoryTest => "factory_test",
        OperatingMode::Offline => "offline",
        OperatingMode::Resetting => "resetting",
        OperatingMode::Shutdown => "shutdown",
        OperatingMode::PersistentLowPower => "persistent_low_power",
        OperatingMode::ModeOnlyLowPower => "mode_only_low_power",
        OperatingMode::Unknown => "unknown",
    }
}

fn legacy_radio_if_text(r: u8) -> &'static str {
    match r {
        0 => "no_service",
        1 => "cdma1x",
        2 => "evdo",
        3 => "amps",
        4 => "gsm",
        5 => "umts",
        8 => "lte",
        9 => "tds",
        _ => "unknown",
    }
}
