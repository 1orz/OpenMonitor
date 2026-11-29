//! Self-hosted DCI client for diag-router.
//!
//! See `client.rs` for the read loop and `wire.rs` for the on-the-wire
//! packet types.

use std::sync::atomic::{AtomicBool, Ordering};

#[cfg(target_os = "android")]
pub mod client;

pub mod log_mask;
pub mod wire;

#[cfg(target_os = "android")]
pub use client::start;

/// Process-wide flag the DCI read loop polls between recv() calls. When
/// set, the current session is torn down, the outer reconnect loop kicks
/// in, and the full init sequence (clear-mask → SWITCH_LOGGING → DCI
/// register → SET_MASK) runs again. Used by the App's "refresh" button
/// to recover from MD-session hijacks (e.g. another DIAG tool launches and
/// claims the only MD slot, then exits without restoring it).
pub static REINIT_REQUESTED: AtomicBool = AtomicBool::new(false);

pub fn request_reinit() {
    REINIT_REQUESTED.store(true, Ordering::Relaxed);
}

pub fn take_reinit() -> bool {
    REINIT_REQUESTED.swap(false, Ordering::Relaxed)
}
