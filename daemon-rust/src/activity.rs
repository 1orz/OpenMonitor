//! "Is anybody looking?" — shared idle state for the collector threads.
//!
//! A battery-measuring tool must not drain the battery itself. The sampler,
//! `om-fps` (SurfaceFlinger dumps) and `om-fg` (activity / power dumps) used
//! to run at full cadence forever, even with the screen off or no app
//! connected. [`Activity`] tracks the two facts that decide whether that work
//! is useful:
//!
//! * authenticated IPC clients, each with an optional *interest* mask set by
//!   the `set_interest` request (see [`crate::ipc`]); a client that never
//!   sends one is interested in everything, exactly as before;
//! * screen interactivity, published by `om-fg` from `dumpsys power` and
//!   pushed by the app (`set_screen`) the moment its screen broadcast fires.
//!
//! The daemon is *idle* when no client is connected or the screen is off.
//! Idle collectors slow down or park; every state change bumps a generation
//! counter and wakes them through a condvar, so a new client, a screen-on or
//! a widened interest takes effect immediately instead of after a long sleep.
//!
//! The battery CSV archiver (`crate::battery`) deliberately does not consult
//! this — it keeps its own 5 s cadence whether or not anyone is looking.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

/// Subsystem bits for the `set_interest` mask.
pub mod interest {
    /// Per-core load / frequency / cycles.
    pub const CPU: u32 = 1 << 0;
    /// GPU load / frequency.
    pub const GPU: u32 = 1 << 1;
    /// Memory + zram.
    pub const MEM: u32 = 1 << 2;
    /// Battery block. Always sampled anyway (cheap, and the battery
    /// archiver depends on it); accepted for completeness.
    pub const BATT: u32 = 1 << 3;
    /// CPU / GPU summary temperatures and the full zone list.
    pub const THERMAL: u32 = 1 << 4;
    /// SurfaceFlinger FPS / frame times (`om-fps`).
    pub const FPS: u32 = 1 << 5;
    /// Foreground package (`dumpsys activity`, `om-fg`).
    pub const FOCUS: u32 = 1 << 6;
    /// Process / thread lists (`om-proc-sampler`, still gated by `set_topics`).
    pub const PROC: u32 = 1 << 7;

    pub const ALL: u32 = CPU | GPU | MEM | BATT | THERMAL | FPS | FOCUS | PROC;

    /// Wire name → bit. Unknown names map to `None` and are ignored by the
    /// caller, so a newer app can name subsystems an older daemon lacks.
    pub fn bit(name: &str) -> Option<u32> {
        Some(match name {
            "cpu" => CPU,
            "gpu" => GPU,
            "mem" => MEM,
            "batt" => BATT,
            "thermal" => THERMAL,
            "fps" => FPS,
            "focus" => FOCUS,
            "proc" => PROC,
            _ => return None,
        })
    }

    /// `None` (field absent) means "everything" — the pre-`set_interest`
    /// behaviour. Returns the mask plus the names that were not recognised.
    pub fn parse<S: AsRef<str>>(names: Option<&[S]>) -> (u32, Vec<String>) {
        let Some(names) = names else { return (ALL, Vec::new()) };
        let mut mask = 0;
        let mut unknown = Vec::new();
        for n in names {
            match bit(n.as_ref()) {
                Some(b) => mask |= b,
                None => unknown.push(n.as_ref().to_string()),
            }
        }
        (mask, unknown)
    }
}

/// Sampler cadence while idle (no client / screen off).
pub const IDLE_SAMPLE_INTERVAL: Duration = Duration::from_secs(10);

/// Point-in-time copy of the shared state; pure, so the per-thread policies
/// below are unit-testable.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct View {
    pub clients: usize,
    /// Union of every connected client's interest; `0` with no clients.
    pub interest: u32,
    pub screen_on: bool,
}

impl View {
    /// Nobody is looking: no client, or the screen is off.
    pub fn idle(&self) -> bool {
        self.clients == 0 || !self.screen_on
    }

    /// Some connected client wants any of `mask`.
    pub fn wants(&self, mask: u32) -> bool {
        self.interest & mask != 0
    }

    /// Wanted *and* somebody is looking — the gate for work that is only
    /// useful on a live screen (FPS, process lists).
    pub fn active_for(&self, mask: u32) -> bool {
        !self.idle() && self.wants(mask)
    }
}

struct Inner {
    /// conn id → interest mask.
    clients: Mutex<HashMap<u64, u32>>,
    screen_on: AtomicBool,
    /// Bumped (under `gate`) on every change; waiters compare against it so
    /// a notify between "read state" and "wait" is never lost.
    gate: Mutex<u64>,
    cond: Condvar,
}

/// Cheap-to-clone handle (single `Arc`).
#[derive(Clone)]
pub struct Activity {
    inner: Arc<Inner>,
}

impl Activity {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Inner {
                clients: Mutex::new(HashMap::new()),
                // Assume on until `om-fg` has probed: a wrong "on" costs one
                // fast tick, a wrong "off" would stall a fresh client.
                screen_on: AtomicBool::new(true),
                gate: Mutex::new(0),
                cond: Condvar::new(),
            }),
        }
    }

    /// Register an authenticated connection (interested in everything until
    /// it says otherwise). Unregistered when the guard drops.
    pub fn register(&self, conn_id: u64) -> ClientGuard {
        self.lock_clients().insert(conn_id, interest::ALL);
        self.notify();
        ClientGuard { activity: self.clone(), conn_id }
    }

    /// Replace one connection's interest mask.
    pub fn set_interest(&self, conn_id: u64, mask: u32) {
        let changed = match self.lock_clients().get_mut(&conn_id) {
            Some(m) if *m != mask => {
                *m = mask;
                true
            }
            _ => false,
        };
        if changed {
            self.notify();
        }
    }

    /// Returns the previous value; wakes waiters on a real transition.
    pub fn set_screen_on(&self, on: bool) -> bool {
        let prev = self.inner.screen_on.swap(on, Ordering::AcqRel);
        if prev != on {
            self.notify();
        }
        prev
    }

    pub fn view(&self) -> View {
        let clients = self.lock_clients();
        View {
            clients: clients.len(),
            interest: clients.values().fold(0, |acc, m| acc | m),
            screen_on: self.inner.screen_on.load(Ordering::Acquire),
        }
    }

    /// Current change generation; pass it to [`Activity::wait_since`].
    pub fn generation(&self) -> u64 {
        *self.lock_gate()
    }

    /// Block until the generation moves past `gen`, `exit` is set, or
    /// `timeout` elapses. Returns `true` when woken by a change. Waits in
    /// short slices so a shutdown is noticed within ~0.5 s.
    pub fn wait_since(&self, gen: u64, timeout: Duration, exit: &AtomicBool) -> bool {
        const SLICE: Duration = Duration::from_millis(500);
        let deadline = Instant::now() + timeout;
        let mut g = self.lock_gate();
        loop {
            if *g != gen {
                return true;
            }
            if exit.load(Ordering::Acquire) {
                return false;
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return false;
            }
            g = match self.inner.cond.wait_timeout(g, remaining.min(SLICE)) {
                Ok((g, _)) => g,
                Err(p) => p.into_inner().0,
            };
        }
    }

    /// Wake every waiter (also used on shutdown and battery-flag changes).
    pub fn notify(&self) {
        let mut g = self.lock_gate();
        *g = g.wrapping_add(1);
        self.inner.cond.notify_all();
    }

    fn lock_clients(&self) -> std::sync::MutexGuard<'_, HashMap<u64, u32>> {
        self.inner.clients.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn lock_gate(&self) -> std::sync::MutexGuard<'_, u64> {
        self.inner.gate.lock().unwrap_or_else(|p| p.into_inner())
    }
}

impl Default for Activity {
    fn default() -> Self { Self::new() }
}

/// RAII registration of one connection in [`Activity`].
pub struct ClientGuard {
    activity: Activity,
    conn_id: u64,
}

impl Drop for ClientGuard {
    fn drop(&mut self) {
        self.activity.lock_clients().remove(&self.conn_id);
        self.activity.notify();
    }
}

// ── Per-thread policies (pure) ─────────────────────────────────────

/// Sysfs sampler cadence: full speed while somebody is looking, otherwise
/// slow — but never parked, the battery archiver reads its `batt` block.
pub fn sampler_interval(view: &View, active: Duration) -> Duration {
    if view.idle() { IDLE_SAMPLE_INTERVAL } else { active }
}

/// Which sysfs readers the sampler should run this tick. Battery is always
/// read; with no client at all nothing else is.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SamplerPlan {
    pub cpu: bool,
    pub gpu: bool,
    pub mem: bool,
    /// CPU/GPU summary temperatures (zone list additionally needs the topic).
    pub thermal: bool,
}

pub fn sampler_plan(view: &View) -> SamplerPlan {
    use self::interest::*;
    SamplerPlan {
        cpu: view.wants(CPU),
        gpu: view.wants(GPU),
        mem: view.wants(MEM),
        // The CPU / GPU blocks carry their temperature, so either of them
        // needs the thermal reader too.
        thermal: view.wants(THERMAL | CPU | GPU),
    }
}

/// What `om-fg` should do this round.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FgPlan {
    /// Nothing needs screen or focus state: sleep until woken.
    Park,
    /// Probe `dumpsys power`; also `dumpsys activity` when `focus` is set
    /// and the screen is on. Then wait `interval`.
    Poll { focus: bool, interval: Duration },
}

/// `om-fg` cadence while a client looks at a live screen.
pub const FG_ACTIVE_INTERVAL: Duration = Duration::from_secs(2);
/// `om-fg` cadence otherwise — matches the battery archiver's 5 s rows. A
/// connected app reports screen-on itself (`set_screen`), so this only
/// bounds the detection delay when that hint is missing.
pub const FG_IDLE_INTERVAL: Duration = Duration::from_secs(5);

/// * client + screen on → 2 s, focus if a client wants focus/FPS or the
///   battery archiver needs per-app attribution;
/// * client + screen off → 5 s power-only probe (to notice screen-on);
/// * no client → 5 s probe only while the archiver records (it logs screen
///   state + foreground app per row), otherwise park until a client arrives.
pub fn fg_plan(view: &View, battery_recording: bool) -> FgPlan {
    use self::interest::*;
    if view.clients > 0 {
        if view.screen_on {
            FgPlan::Poll {
                focus: view.wants(FOCUS | FPS) || battery_recording,
                interval: FG_ACTIVE_INTERVAL,
            }
        } else {
            FgPlan::Poll { focus: false, interval: FG_IDLE_INTERVAL }
        }
    } else if battery_recording {
        FgPlan::Poll { focus: true, interval: FG_IDLE_INTERVAL }
    } else {
        FgPlan::Park
    }
}

#[cfg(test)]
mod tests {
    use super::interest::*;
    use super::*;

    fn view(clients: usize, interest: u32, screen_on: bool) -> View {
        View { clients, interest, screen_on }
    }

    #[test]
    fn parse_absent_means_everything() {
        let (mask, unknown) = parse::<&str>(None);
        assert_eq!(mask, ALL);
        assert!(unknown.is_empty());
    }

    #[test]
    fn parse_names_and_reports_unknown() {
        let names = ["fps", "cpu", "warp_drive"];
        let (mask, unknown) = parse(Some(&names[..]));
        assert_eq!(mask, FPS | CPU);
        assert_eq!(unknown, vec!["warp_drive".to_string()]);
        let empty: [&str; 0] = [];
        assert_eq!(parse(Some(&empty[..])).0, 0);
    }

    #[test]
    fn idle_when_no_client_or_screen_off() {
        assert!(view(0, 0, true).idle());
        assert!(view(1, ALL, false).idle());
        assert!(!view(1, ALL, true).idle());
        assert!(view(1, FPS, true).active_for(FPS));
        assert!(!view(1, CPU, true).active_for(FPS));
        assert!(!view(1, FPS, false).active_for(FPS));
    }

    #[test]
    fn registry_unions_interest_and_drops_on_guard() {
        let a = Activity::new();
        assert_eq!(a.view().clients, 0);
        assert_eq!(a.view().interest, 0);

        let g1 = a.register(1);
        let g2 = a.register(2);
        assert_eq!(a.view().interest, ALL, "default interest is everything");

        a.set_interest(1, FPS | CPU);
        a.set_interest(2, MEM);
        assert_eq!(a.view().interest, FPS | CPU | MEM);
        assert_eq!(a.view().clients, 2);

        drop(g2);
        assert_eq!(a.view().interest, FPS | CPU);
        drop(g1);
        assert_eq!(a.view(), View { clients: 0, interest: 0, screen_on: true });

        // Interest for a connection that is gone is ignored.
        a.set_interest(1, ALL);
        assert_eq!(a.view().clients, 0);
    }

    #[test]
    fn changes_bump_generation_and_wake_waiters() {
        let a = Activity::new();
        let exit = AtomicBool::new(false);
        let gen = a.generation();
        assert!(!a.wait_since(gen, Duration::from_millis(1), &exit), "times out without change");

        a.set_screen_on(true); // no transition → no bump
        assert_eq!(a.generation(), gen);
        a.set_screen_on(false);
        assert_ne!(a.generation(), gen);
        assert!(a.wait_since(gen, Duration::from_secs(5), &exit), "stale gen returns at once");

        let gen = a.generation();
        let a2 = a.clone();
        let t = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(20));
            let _g = a2.register(7);
        });
        assert!(a.wait_since(gen, Duration::from_secs(5), &exit));
        t.join().unwrap();
    }

    #[test]
    fn wait_honours_exit_flag() {
        let a = Activity::new();
        let exit = AtomicBool::new(true);
        let start = Instant::now();
        assert!(!a.wait_since(a.generation(), Duration::from_secs(30), &exit));
        assert!(start.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn sampler_slows_when_idle() {
        let fast = Duration::from_millis(500);
        assert_eq!(sampler_interval(&view(1, ALL, true), fast), fast);
        assert_eq!(sampler_interval(&view(1, ALL, false), fast), IDLE_SAMPLE_INTERVAL);
        assert_eq!(sampler_interval(&view(0, 0, true), fast), IDLE_SAMPLE_INTERVAL);
    }

    #[test]
    fn sampler_plan_follows_interest() {
        let p = sampler_plan(&view(1, FPS | CPU, true));
        assert_eq!(p, SamplerPlan { cpu: true, gpu: false, mem: false, thermal: true });
        let p = sampler_plan(&view(0, 0, true));
        assert_eq!(p, SamplerPlan { cpu: false, gpu: false, mem: false, thermal: false });
        let p = sampler_plan(&view(1, THERMAL, false));
        assert_eq!(p, SamplerPlan { cpu: false, gpu: false, mem: false, thermal: true });
    }

    #[test]
    fn fg_plan_cases() {
        assert_eq!(
            fg_plan(&view(1, ALL, true), false),
            FgPlan::Poll { focus: true, interval: FG_ACTIVE_INTERVAL }
        );
        // Overlay that only shows CPU: no activity dump unless the archiver needs it.
        assert_eq!(
            fg_plan(&view(1, CPU, true), false),
            FgPlan::Poll { focus: false, interval: FG_ACTIVE_INTERVAL }
        );
        assert_eq!(
            fg_plan(&view(1, CPU, true), true),
            FgPlan::Poll { focus: true, interval: FG_ACTIVE_INTERVAL }
        );
        assert_eq!(
            fg_plan(&view(1, ALL, false), true),
            FgPlan::Poll { focus: false, interval: FG_IDLE_INTERVAL }
        );
        assert_eq!(
            fg_plan(&view(0, 0, true), true),
            FgPlan::Poll { focus: true, interval: FG_IDLE_INTERVAL }
        );
        assert_eq!(fg_plan(&view(0, 0, true), false), FgPlan::Park);
    }
}
