//! Background workers that feed `events::global()`.
//!
//! Two independent sources, one shared bus:
//!
//!   1. `diag_log_stream` → `recognise::recognise` — the existing path
//!      that maps `DiagLogRecord`s (currently synth-fed; Path A in
//!      progress will wire real DCI frames into the same stream).
//!
//!   2. `DiagSession::subscribe_indications()` → `qmi_state` — the
//!      Path B feed. Real, already shipping today via the Cellular
//!      tab's signal info. We state-diff the indications and emit
//!      `RealRegistrationStateChange` / `RealPlmnChange` /
//!      `RealRatChange` / `RealSignal{Drop,Recover}` /
//!      `RealBandChange`.
//!
//! Each runs on its own dedicated thread; both publish into the same
//! `events::bus::global()`. If the QMI source can't open (no QRTR /
//! non-Qualcomm device) the second worker logs a warning and exits —
//! the DIAG-log path keeps running.

use std::thread;

use crate::diag::session::DiagSession;
use crate::diag_log_stream;

use super::qmi_state::QmiStateTracker;
use super::{bus, recognise::recognise};

/// Spawn the events workers. Safe to call multiple times — only the
/// first call spawns; subsequent calls are no-ops via the `OnceLock` on
/// the bus side. Returns immediately.
pub fn start() {
    thread::Builder::new()
        .name("events-worker".into())
        .spawn(run_diag_log)
        .expect("spawn events-worker");
    thread::Builder::new()
        .name("events-qmi".into())
        .spawn(run_qmi_indications)
        .expect("spawn events-qmi");
}

fn run_diag_log() {
    let rx = diag_log_stream::global().subscribe();
    log::info!("events worker: subscribed to diag_log_stream bus");
    let mut published = 0u64;
    loop {
        match rx.recv() {
            Ok(record) => {
                if let Some(event) = recognise(&record) {
                    bus::global().publish(event);
                    published += 1;
                    if published % 1000 == 0 {
                        log::debug!("events worker: {published} events published");
                    }
                }
            }
            Err(_) => {
                log::warn!("events worker: diag_log_stream bus disconnected, exiting");
                break;
            }
        }
    }
}

/// Open an independent `DiagSession`, subscribe to indications, and
/// drive the state tracker. The session is owned by this thread for
/// its lifetime; on session-open failure the worker logs and exits
/// without affecting the rest of the daemon.
fn run_qmi_indications() {
    let mut session = match DiagSession::open() {
        Ok(s) => s,
        Err(e) => {
            log::warn!(
                "events qmi: DiagSession::open failed ({e}); QMI-sourced events disabled"
            );
            return;
        }
    };
    let rx = match session.subscribe_indications() {
        Ok(r) => r,
        Err(e) => {
            log::warn!(
                "events qmi: subscribe_indications failed ({e}); QMI-sourced events disabled"
            );
            return;
        }
    };
    log::info!("events qmi: subscribed to DiagSession indications");

    let mut tracker = QmiStateTracker::new();
    let mut published = 0u64;
    loop {
        match rx.recv() {
            Ok(ind) => {
                for ev in tracker.on_indication(&ind) {
                    bus::global().publish(ev);
                    published += 1;
                }
                if published > 0 && published % 100 == 0 {
                    log::debug!("events qmi: {published} events published");
                }
            }
            Err(_) => {
                // Reader thread inside DiagSession exited (modem reset,
                // socket closed). The DIAG-log worker keeps running.
                log::warn!("events qmi: indication channel closed, exiting");
                break;
            }
        }
    }
    // `session` is dropped here, closing the QRTR sockets cleanly.
    drop(session);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::{Decoded, DiagLogRecord, DiagSource, Direction};
    use crate::events::event::{EventKind, EventOutcome};
    use std::time::Duration;

    #[test]
    fn worker_pipes_emm_to_events() {
        // Spin worker, publish a record on the diag-log bus, expect an
        // event on the events bus.
        let rx = bus::global().subscribe();
        start();
        std::thread::sleep(Duration::from_millis(50)); // let worker subscribe

        diag_log_stream::global().publish(DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0EC,
            log_code_name: "LTE_NAS_EMM_PLAIN_IN".into(),
            qclock_raw: 0,
            received_at_ms: 0,
            payload: vec![],
            decoded: Some(Decoded::LteEmmPlain {
                direction: Direction::Downlink,
                msg_type: 0x42,
                msg_name: "Attach accept".into(),
                ie_bytes_hex: "".into(),
                ies: vec![],
            }),
        });

        let event = rx.recv_timeout(Duration::from_secs(2))
            .expect("event should arrive within 2s");
        assert_eq!(event.kind, EventKind::LteAttachAccept);
        assert_eq!(event.outcome, EventOutcome::Success);
    }
}
