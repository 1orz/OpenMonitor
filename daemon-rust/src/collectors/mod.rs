//! Sysfs sampling thread.
//!
//! One thread drives the /proc + /sys readers at 500 ms cadence. Unlike the
//! previous seqlock-protected shm layout, writes now go into
//! `SnapshotStore` — a plain `Arc<Mutex<SnapshotData>>` shared with the IPC
//! subscribe loop. Contention is a non-issue at this cadence.
//!
//! FPS and foreground detection are handled by *separate* threads (see
//! `crate::fps` and `crate::fg`) so that a slow `dumpsys` subprocess can
//! never stall the main data plane.
//!
//! While nobody is looking (no client, or the screen is off — see
//! [`crate::activity`]) the sampler drops to one tick per
//! [`crate::activity::IDLE_SAMPLE_INTERVAL`] and only runs the readers some
//! client declared interest in. Battery is always read: the CSV archiver
//! builds its rows from this snapshot.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use crate::activity::{self, interest, Activity};
use crate::snapshot::{SnapshotStore, TopicStore, CPU_CORES_MAX};

pub mod cached_file;
pub mod cpu;
pub mod gpu;
pub mod memory;
pub mod power;
pub mod proc_sampler;
pub mod thermal;

/// Sysfs sampling cadence, shared between the sampler loop and collectors
/// that need to know it (e.g. OPlus fuel-gauge unlock writes this value to
/// `/proc/oplus-votable/GAUGE_UPDATE/force_val`).
pub const SAMPLE_INTERVAL_MS: u32 = 500;

/// Spawn the sysfs sampler. The thread runs until `exit_flag` is observed.
pub fn start_sampler(
    store: SnapshotStore,
    topics: TopicStore,
    activity: Activity,
    exit_flag: Arc<AtomicBool>,
) {
    thread::Builder::new()
        .name("om-sampler".into())
        .spawn(move || sampler_loop(store, topics, activity, exit_flag))
        .expect("spawn sampler thread");
}

/// Spawn the process/thread sampler. Stays parked while no consumer has
/// opted in via `set_topics`, or nobody is looking (see [`Activity`]).
pub fn start_proc_sampler(
    store: SnapshotStore,
    topics: TopicStore,
    activity: Activity,
    exit_flag: Arc<AtomicBool>,
) {
    thread::Builder::new()
        .name("om-proc-sampler".into())
        .spawn(move || proc_sampler::run(store, topics, activity, exit_flag))
        .expect("spawn proc sampler thread");
}

fn sampler_loop(store: SnapshotStore, topics: TopicStore, activity: Activity, exit_flag: Arc<AtomicBool>) {
    let mut power = power::PowerReader::open();
    let mut cpu = cpu::CpuReader::open();
    let mut thermal = thermal::ThermalReader::open();
    let mut gpu = gpu::GpuReader::open();
    let mut mem = memory::MemoryReader::open();
    let active_interval = Duration::from_millis(SAMPLE_INTERVAL_MS as u64);
    let mut was_idle = false;
    // Whether the previous tick ran the CPU reader; its deltas are only
    // meaningful across consecutive runs.
    let mut cpu_ran = false;

    while !exit_flag.load(Ordering::Acquire) {
        let t0 = std::time::Instant::now();

        // Generation first: a change landing while we sample still cuts the
        // idle wait below short.
        let gen = activity.generation();
        let view = activity.view();
        if view.idle() != was_idle {
            was_idle = view.idle();
            log::info!(
                "sampler: {} (clients={} screen_on={})",
                if was_idle { "idle, slowing down" } else { "active, full rate" },
                view.clients,
                view.screen_on,
            );
        }
        // Readers nobody asked for are skipped; their snapshot blocks keep
        // the last values. Battery is always read — the archiver needs it.
        let plan = activity::sampler_plan(&view);

        let now_ns = now_monotonic_ns();
        let p = power.sample();
        if plan.cpu && !cpu_ran {
            // CPU wanted again after being skipped: re-baseline so this tick
            // reads as a first sample rather than an average over the gap.
            cpu.reset_baseline();
        }
        cpu_ran = plan.cpu;
        let c = plan.cpu.then(|| cpu.sample());
        let th = plan
            .thermal
            .then(|| thermal.sample(topics.thermal_zones() && view.wants(interest::THERMAL)));
        let g = plan.gpu.then(|| gpu.sample());
        let m = plan.mem.then(|| mem.sample());

        store.update(|snap| {
            snap.ts_ns = now_ns;

            // CPU
            // Each array is indexed by cpu id; fill each from its own length.
            if let Some(c) = &c {
                for i in 0..CPU_CORES_MAX {
                    snap.cpu.load[i] = c.load_pct.get(i).copied().unwrap_or(-1);
                    snap.cpu.freq[i] = c.freq_mhz.get(i).copied().unwrap_or(-1);
                    snap.cpu.core_cycles_per_sec[i] =
                        if i < c.cycles_per_sec.len() { c.cycles_per_sec[i] } else { -1 };
                }
                snap.cpu.cycle_source = c.cycle_source;
            }

            // GPU
            if let Some(g) = &g {
                snap.gpu.freq = g.freq_mhz;
                snap.gpu.load = g.load_pct;
            }

            if let Some(th) = &th {
                snap.cpu.temp_x10 = th.cpu_c_x10;
                snap.gpu.temp_x10 = th.gpu_c_x10;
                // Full thermal zone list — empty Vec when the topic is off.
                snap.thermal.zones = th.zones.clone();
            }

            // Memory
            if let Some(m) = &m {
                snap.mem.total_mb = m.total_mb;
                snap.mem.avail_mb = m.avail_mb;
                snap.mem.ddr_mbps = m.ddr_freq_mbps;
                snap.mem.free_kb = m.free_kb;
                snap.mem.buffers_kb = m.buffers_kb;
                snap.mem.cached_kb = m.cached_kb;
                snap.mem.swap_total_kb = m.swap_total_kb;
                snap.mem.swap_free_kb = m.swap_free_kb;
                snap.mem.swap_cached_kb = m.swap_cached_kb;

                // zram
                snap.zram.orig_kb = m.zram_orig_kb;
                snap.zram.compr_kb = m.zram_compr_kb;
                snap.zram.used_kb = m.zram_used_kb;
                snap.zram.limit_kb = m.zram_limit_kb;
                snap.zram.max_kb = m.zram_max_kb;
            }

            // Battery
            snap.batt.current_ma = p.current_ma;
            snap.batt.voltage_mv = p.voltage_mv;
            snap.batt.temp_x10 = p.temp_c_x10;
            snap.batt.capacity = p.capacity;
            snap.batt.status = p.status;
            snap.batt.current_raw = p.current_raw;
        });

        let elapsed = t0.elapsed();
        let target = activity::sampler_interval(&view, active_interval);
        if elapsed < target {
            if view.idle() {
                // Slow tick, but a new client / screen-on wakes us at once.
                activity.wait_since(gen, target - elapsed, &exit_flag);
            } else {
                thread::sleep(target - elapsed);
            }
        }
    }
}

fn now_monotonic_ns() -> u64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts); }
    (ts.tv_sec as u64) * 1_000_000_000 + ts.tv_nsec as u64
}
