//! App <-> daemon wire contract.
//!
//! Serializes representative frames exactly as the daemon puts them on the
//! wire and compares them with the golden JSON files under
//! `core/core-data/src/test/resources/contract/`. The app's
//! `DaemonContractTest` decodes the same files with its own serializers in
//! strict mode, so the fixtures are the single source of truth: a field
//! renamed, retyped, added or dropped on either side fails one of the two
//! tests.
//!
//! After an intentional wire change, regenerate with
//! `UPDATE_CONTRACT_FIXTURES=1 cargo test --lib contract_tests`, update the
//! Kotlin types to match and commit the fixtures together with both sides.

use std::path::PathBuf;

use serde::Serialize;
use serde_json::{json, Value};

use super::{DaemonFrame, ErrorCode, SnapshotFrame, PROTOCOL_VERSION};
use crate::auth::{FAIL_PROTOCOL, FAIL_REJECTED};
use crate::snapshot::{
    BattBlock, CpuBlock, FocusBlock, FpsBlock, GpuBlock, MemBlock, ProcBlock, ProcEntry,
    SnapshotData, ThermalBlock, ThermalZoneEntry, ThreadEntry, ZramBlock, CPU_CORES_MAX,
};

fn fixture_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../core/core-data/src/test/resources/contract")
}

/// Compare `value`'s wire JSON with fixture `name` (or rewrite the fixture
/// when `UPDATE_CONTRACT_FIXTURES` is set). Compared as parsed JSON, so key
/// order and whitespace in the file don't matter.
fn check_fixture<T: Serialize>(name: &str, value: &T) {
    let actual = serde_json::to_value(value).expect("serialize");
    let path = fixture_dir().join(name);
    if std::env::var_os("UPDATE_CONTRACT_FIXTURES").is_some() {
        let mut text = serde_json::to_string_pretty(&actual).expect("pretty");
        text.push('\n');
        std::fs::write(&path, text).unwrap_or_else(|e| panic!("write {}: {e}", path.display()));
        return;
    }
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| {
        panic!("read {}: {e} (UPDATE_CONTRACT_FIXTURES=1 creates it)", path.display())
    });
    let expected: Value = serde_json::from_str(&text)
        .unwrap_or_else(|e| panic!("parse {}: {e}", path.display()));
    assert_eq!(
        actual, expected,
        "wire JSON for {name} no longer matches the fixture. If the change is \
         intentional, regenerate with UPDATE_CONTRACT_FIXTURES=1 and update the app side."
    );
}

/// `[head..., -1, -1, ...]` padded to [`CPU_CORES_MAX`].
fn per_core<T: Copy>(head: &[T], pad: T) -> [T; CPU_CORES_MAX] {
    let mut out = [pad; CPU_CORES_MAX];
    out[..head.len()].copy_from_slice(head);
    out
}

/// Every field populated with a non-default value, so a rename or type
/// change anywhere in the snapshot shows up.
fn full_snapshot() -> SnapshotData {
    SnapshotData {
        ts_ns: 123_456_789_012_345,
        cpu: CpuBlock {
            load: per_core(&[12, 34, 56, 78, 9, 10, 11, 100], -1),
            freq: per_core(&[1804, 1804, 1804, 1804, 2419, 2419, 2419, 3187], -1),
            temp_x10: 452,
            core_cycles_per_sec: per_core(
                &[
                    900_000_000,
                    850_000_000,
                    800_000_000,
                    750_000_000,
                    1_500_000_000,
                    1_400_000_000,
                    1_300_000_000,
                    2_100_000_000,
                ],
                -1,
            ),
            cycle_source: 2,
        },
        gpu: GpuBlock { load: 37, freq: 680, temp_x10: 418 },
        mem: MemBlock {
            total_mb: 11634,
            avail_mb: 5120,
            ddr_mbps: 6400,
            free_kb: 812_345,
            buffers_kb: 4096,
            cached_kb: 3_456_789,
            swap_total_kb: 8_388_604,
            swap_free_kb: 6_291_456,
            swap_cached_kb: 65536,
        },
        zram: ZramBlock {
            orig_kb: 2_097_152,
            compr_kb: 524_288,
            used_kb: 548_864,
            limit_kb: 0,
            max_kb: 600_000,
        },
        batt: BattBlock {
            current_ma: -1234,
            voltage_mv: 4012,
            temp_x10: 315,
            capacity: 76,
            status: 3,
            current_raw: -1_234_000,
        },
        fps: FpsBlock {
            x100: 5994,
            jank: 2,
            big_jank: 1,
            layer: "SurfaceView[com.example.game/com.example.game.MainActivity]#0".into(),
            render_w: 1920,
            render_h: 864,
            refresh_hz_x100: 12000,
            frame_time_avg_x100: 1668,
            frame_time_max_x100: 3333,
            frame_times_x100: vec![1667, 1666, 3333, 1668],
        },
        focus: FocusBlock { pkg: "com.example.game".into(), user_id: 999, screen_on: true },
        thermal: ThermalBlock {
            zones: vec![
                ThermalZoneEntry { name: "cpu-0-0-usr".into(), kind: 1, temp_x10: 452 },
                ThermalZoneEntry { name: "gpuss-0".into(), kind: 2, temp_x10: 418 },
            ],
        },
        procs: ProcBlock {
            top: vec![ProcEntry {
                pid: 4321,
                ppid: 1234,
                uid: 10234,
                name: "example.game".into(),
                cmdline: "com.example.game".into(),
                cpu_pct_x10: 875,
                rss_kb: 512_000,
                state: "R".into(),
            }],
            threads_of: 4321,
            threads: vec![ThreadEntry {
                tid: 4330,
                name: "RenderThread".into(),
                cpu_pct_x10: 312,
                last_cpu: 7,
                affinity: "0-7".into(),
            }],
        },
    }
}

#[test]
fn snapshot_full() {
    let data = full_snapshot();
    check_fixture("snapshot_full.json", &SnapshotFrame::from(&data));
}

/// What a freshly started daemon sends before any sampler has run:
/// sentinels everywhere and `frame_times_x100` omitted.
#[test]
fn snapshot_default() {
    let data = SnapshotData::default();
    check_fixture("snapshot_default.json", &SnapshotFrame::from(&data));
}

#[test]
fn auth_ok() {
    check_fixture(
        "auth_ok.json",
        &DaemonFrame::AuthOk {
            version: PROTOCOL_VERSION,
            daemon_version: "0.2.0".into(),
            git_commit: "abc1234".into(),
            runner: "shell".into(),
            launcher: "adb".into(),
            pid: 4242,
            start_time_ms: 1_700_000_000_000,
        },
    );
}

#[test]
fn auth_fail() {
    check_fixture(
        "auth_fail_rejected.json",
        &DaemonFrame::AuthFail {
            code: FAIL_REJECTED.into(),
            reason: "uid 10555 is not the app".into(),
            daemon_version: "0.2.0".into(),
            git_commit: "abc1234".into(),
        },
    );
    check_fixture(
        "auth_fail_protocol.json",
        &DaemonFrame::AuthFail {
            code: FAIL_PROTOCOL.into(),
            reason: "protocol version mismatch: peer=6 daemon=7".into(),
            daemon_version: "0.2.0".into(),
            git_commit: "abc1234".into(),
        },
    );
}

#[test]
fn simple_frames() {
    check_fixture("pong.json", &DaemonFrame::Pong);
    check_fixture(
        "error.json",
        &DaemonFrame::Error {
            code: ErrorCode::BadRequest as i32,
            msg: "parse: unknown variant `bogus`".into(),
        },
    );
}

#[test]
fn responses() {
    check_fixture(
        "response_ok.json",
        &DaemonFrame::Response {
            id: 17,
            ok: true,
            data: Some(json!({ "enabled": true })),
            err: None,
        },
    );
    check_fixture(
        "response_err.json",
        &DaemonFrame::Response { id: 18, ok: false, data: None, err: Some("pid not found".into()) },
    );
}

#[test]
fn refresh_rate_state() {
    check_fixture(
        "refresh_rate_state_locked.json",
        &crate::refresh::state_json("oplus", 12000, &[60, 90, 120], Some(120), Some(true)),
    );
    check_fixture(
        "refresh_rate_state_generic.json",
        &crate::refresh::state_json("generic", -1, &[60], None, None),
    );
}
