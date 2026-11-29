//! Process-wide pub/sub bus for `CellularEvent`. Same shape as
//! [`crate::diag_log_stream`]: subscribers register an `mpsc::Sender`;
//! `publish` walks the list and drops dead senders. Consumers (the IPC
//! bridge, the events tab) hold an `mpsc::Receiver` they drain on a fast
//! timer.

use std::sync::{mpsc, Arc, Mutex, OnceLock};

use super::event::CellularEvent;

/// Per-subscriber queue bound; a stalled consumer drops events rather than
/// growing daemon memory without limit.
const SUB_QUEUE_CAPACITY: usize = 1024;

pub struct EventsBus {
    subs: Arc<Mutex<Vec<mpsc::SyncSender<CellularEvent>>>>,
}

impl EventsBus {
    fn new() -> Self {
        Self { subs: Arc::new(Mutex::new(Vec::new())) }
    }

    pub fn subscribe(&self) -> mpsc::Receiver<CellularEvent> {
        let (tx, rx) = mpsc::sync_channel(SUB_QUEUE_CAPACITY);
        self.subs.lock().unwrap().push(tx);
        rx
    }

    pub fn publish(&self, event: CellularEvent) {
        let mut subs = self.subs.lock().unwrap();
        subs.retain(|tx| {
            !matches!(tx.try_send(event.clone()), Err(mpsc::TrySendError::Disconnected(_)))
        });
    }

    pub fn subscriber_count(&self) -> usize {
        self.subs.lock().unwrap().len()
    }
}

static BUS: OnceLock<EventsBus> = OnceLock::new();

pub fn global() -> &'static EventsBus {
    BUS.get_or_init(EventsBus::new)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::events::event::{EventCategory, EventKind, EventOutcome, Rat};

    fn fake_event() -> CellularEvent {
        CellularEvent {
            timestamp_ms: 0,
            rat: Rat::Lte,
            category: EventCategory::Nas,
            outcome: EventOutcome::InProgress,
            kind: EventKind::LteAttachRequest,
            summary: "test".into(),
            details: serde_json::Value::Object(Default::default()),
            source: "fixture".into(),
        }
    }

    #[test]
    fn publish_fans_out() {
        let bus = EventsBus::new();
        let a = bus.subscribe();
        let b = bus.subscribe();
        bus.publish(fake_event());
        let _ra = a.try_recv().unwrap();
        let _rb = b.try_recv().unwrap();
    }

    #[test]
    fn dropped_subscriber_pruned() {
        let bus = EventsBus::new();
        let keeper = bus.subscribe();
        {
            let _gone = bus.subscribe();
        }
        assert_eq!(bus.subscriber_count(), 2);
        bus.publish(fake_event());
        let _ = keeper.try_recv().unwrap();
        assert_eq!(bus.subscriber_count(), 1);
    }

    #[test]
    fn stalled_subscriber_is_bounded_not_pruned() {
        let bus = EventsBus::new();
        let stalled = bus.subscribe();
        for _ in 0..SUB_QUEUE_CAPACITY + 10 {
            bus.publish(fake_event());
        }
        assert_eq!(bus.subscriber_count(), 1);
        assert_eq!(stalled.try_iter().count(), SUB_QUEUE_CAPACITY);
    }
}
