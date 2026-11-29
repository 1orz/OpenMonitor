//! Global pub/sub bus for `DiagLogRecord` push streams.
//!
//! Producers (the live SEQPACKET reader, once Phase 3.0 stream activation
//! lands; or the synthetic dev-feeder in this module) publish records via
//! [`global().publish()`]. IPC connections that have issued
//! `diag_log_stream_subscribe` hold a per-connection `mpsc::Receiver` and
//! drain it once per IPC tick (mirroring the existing
//! `DiagSession::subscribe_indications` pattern).
//!
//! The bus is intentionally transport-agnostic: the same record shape ends
//! up at every consumer, regardless of whether the source is a real modem
//! frame or a synthesized fixture.

use std::collections::VecDeque;
use std::sync::{mpsc, Arc, Mutex, OnceLock};

use crate::diag_log::DiagLogRecord;

const REPLAY_CAPACITY: usize = 256;

/// Per-subscriber queue bound. A consumer that stops draining (e.g. a
/// client whose socket stalled) loses records instead of growing daemon
/// memory without limit.
const SUB_QUEUE_CAPACITY: usize = 4096;

struct BusState {
    subs: Vec<mpsc::SyncSender<DiagLogRecord>>,
    replay: VecDeque<DiagLogRecord>,
}

/// One-record fan-out bus. Subscribers are registered as `mpsc::SyncSender`s;
/// `publish` walks the list and drops senders whose receivers have been
/// dropped. A small replay buffer is kept so UI subscribers that attach
/// after the DIAG bridge has already emitted its first burst still receive
/// recent modem records.
pub struct DiagLogBus {
    state: Arc<Mutex<BusState>>,
}

impl DiagLogBus {
    fn new() -> Self {
        Self {
            state: Arc::new(Mutex::new(BusState {
                subs: Vec::new(),
                replay: VecDeque::with_capacity(REPLAY_CAPACITY),
            })),
        }
    }

    pub fn subscribe(&self) -> mpsc::Receiver<DiagLogRecord> {
        let (tx, rx) = mpsc::sync_channel(SUB_QUEUE_CAPACITY);
        let mut state = self.state.lock().unwrap();
        for record in &state.replay {
            let _ = tx.try_send(record.clone());
        }
        state.subs.push(tx);
        rx
    }

    /// Live-only subscribe — skips the replay buffer so the client only
    /// receives frames published *after* this call returns. Used by the
    /// App so opening the Signaling tab doesn't surface records from
    /// "before the user got there".
    pub fn subscribe_live(&self) -> mpsc::Receiver<DiagLogRecord> {
        let (tx, rx) = mpsc::sync_channel(SUB_QUEUE_CAPACITY);
        self.state.lock().unwrap().subs.push(tx);
        rx
    }

    pub fn publish(&self, record: DiagLogRecord) {
        let mut state = self.state.lock().unwrap();
        if state.replay.len() == REPLAY_CAPACITY {
            state.replay.pop_front();
        }
        state.replay.push_back(record.clone());
        // Full → drop this record for that subscriber; only a hung-up
        // receiver removes the subscription.
        state.subs.retain(|tx| {
            !matches!(tx.try_send(record.clone()), Err(mpsc::TrySendError::Disconnected(_)))
        });
    }

    pub fn subscriber_count(&self) -> usize {
        self.state.lock().unwrap().subs.len()
    }
}

static BUS: OnceLock<DiagLogBus> = OnceLock::new();

/// Global accessor — lazily initialised on first call.
pub fn global() -> &'static DiagLogBus {
    BUS.get_or_init(DiagLogBus::new)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diag_log::{Decoded, DiagSource};

    fn fake_record() -> DiagLogRecord {
        DiagLogRecord {
            source: DiagSource::Fixture,
            log_code: 0xB0C0,
            log_code_name: "LTE_RRC_OTA".into(),
            qclock_raw: 0,
            received_at_ms: 0,
            payload: vec![],
            decoded: Some(Decoded::Raw { description: "test".into() }),
        }
    }

    #[test]
    fn publish_fans_out_to_subscribers() {
        let bus = DiagLogBus::new();
        let a = bus.subscribe();
        let b = bus.subscribe();
        bus.publish(fake_record());
        let ra = a.try_recv().unwrap();
        let rb = b.try_recv().unwrap();
        assert_eq!(ra.log_code, 0xB0C0);
        assert_eq!(rb.log_code, 0xB0C0);
    }

    #[test]
    fn dropped_subscriber_is_pruned() {
        let bus = DiagLogBus::new();
        let keeper = bus.subscribe();
        {
            let _gone = bus.subscribe();
        }
        assert_eq!(bus.subscriber_count(), 2);
        bus.publish(fake_record());
        let _ = keeper.try_recv().unwrap();
        assert_eq!(bus.subscriber_count(), 1, "dead sender should be pruned");
    }

    #[test]
    fn no_subscribers_is_safe() {
        let bus = DiagLogBus::new();
        bus.publish(fake_record());
        assert_eq!(bus.subscriber_count(), 0);
    }

    #[test]
    fn new_subscriber_gets_recent_records() {
        let bus = DiagLogBus::new();
        bus.publish(fake_record());

        let rx = bus.subscribe();
        let replayed = rx.try_recv().unwrap();
        assert_eq!(replayed.log_code, 0xB0C0);
    }
}
