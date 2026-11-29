//! Log-code dispatch: route each parsed `LogPacket` to a registered handler
//! and convert into a canonical `DiagLogRecord`.
//!
//! Per codex-tips.md §Task C: every transport must produce `DiagLogRecord`s,
//! so downstream consumers (IPC bridge, event state machine, log writer)
//! stay protocol-agnostic.

use std::collections::HashMap;
use std::sync::Arc;

use super::codes::log_code_name;
use super::packet::{LogPacket, ParseError};
use super::record::{Decoded, DiagLogRecord, DiagSource};

/// Errors during route.
#[derive(Debug, PartialEq, Eq)]
pub enum RouterError {
    Parse(ParseError),
}

impl From<ParseError> for RouterError {
    fn from(e: ParseError) -> Self {
        RouterError::Parse(e)
    }
}

/// Per-log-code parser. Receives the parsed header + raw payload; produces
/// a `Decoded` enum variant. The router wraps the result into a
/// `DiagLogRecord`.
pub trait LogHandler: Send + Sync {
    fn handle(&self, pkt: &LogPacket) -> Decoded;
}

/// Default handler: tags the record as `Raw` with a short description so
/// the UI can still display unknown codes.
pub struct DefaultHandler;

impl LogHandler for DefaultHandler {
    fn handle(&self, pkt: &LogPacket) -> Decoded {
        Decoded::Raw {
            description: format!(
                "log_code=0x{:04X} qclock=0x{:016X} payload_len={}",
                pkt.log_code,
                pkt.qclock_raw,
                pkt.payload.len()
            ),
        }
    }
}

/// Routes DIAG log packets to per-log-code handlers; falls back to
/// `DefaultHandler` when registered via `with_default_fallback`.
pub struct LogRouter {
    handlers: HashMap<u16, Arc<dyn LogHandler>>,
    fallback: Option<Arc<dyn LogHandler>>,
}

impl LogRouter {
    pub fn new() -> Self {
        Self { handlers: HashMap::new(), fallback: None }
    }

    pub fn with_default_fallback(mut self) -> Self {
        self.fallback = Some(Arc::new(DefaultHandler));
        self
    }

    pub fn register(&mut self, code: u16, handler: Arc<dyn LogHandler>) {
        self.handlers.insert(code, handler);
    }

    /// Parse + dispatch one DIAG log packet (raw header+payload, already
    /// HDLC-de-framed). Returns a `DiagLogRecord` on success.
    ///
    /// `source` tags where the record came from (live SEQPACKET vs fixture
    /// vs future transports). `received_at_ms` is the wall-clock instant
    /// the daemon observed the frame.
    pub fn dispatch(
        &self,
        raw: &[u8],
        source: DiagSource,
        received_at_ms: i64,
    ) -> Result<DiagLogRecord, RouterError> {
        let pkt = LogPacket::parse(raw)?;
        let decoded = self
            .handlers
            .get(&pkt.log_code)
            .or(self.fallback.as_ref())
            .map(|h| h.handle(&pkt));
        Ok(DiagLogRecord {
            source,
            log_code: pkt.log_code,
            log_code_name: log_code_name(pkt.log_code),
            qclock_raw: pkt.qclock_raw,
            received_at_ms,
            payload: pkt.payload.to_vec(),
            decoded,
        })
    }
}

impl Default for LogRouter {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    fn worked_pkt() -> Vec<u8> {
        vec![
            0x10, 0x00, 0x24, 0x00, 0x24, 0x00, 0xc9, 0xb8, 0x52, 0xab, 0x20, 0x3f, 0x61, 0x61,
            0x10, 0x01, 0x00, 0x00, 0x02, 0x00, 0x36, 0xad, 0x7c, 0xca, 0x00, 0x00, 0x00, 0xfc,
            0x0c, 0x00, 0xfe, 0x04, 0x10, 0x00, 0xfe, 0x04, 0x10, 0x00,
        ]
    }

    #[test]
    fn default_handler_emits_raw_decoded() {
        let router = LogRouter::new().with_default_fallback();
        let rec = router.dispatch(&worked_pkt(), DiagSource::Fixture, 0).unwrap();
        assert_eq!(rec.log_code, 0xB8C9);
        assert_eq!(rec.log_code_name, "LTE_PUCCH_TX_REPORT");
        match rec.decoded {
            Some(Decoded::Raw { description }) => {
                assert!(description.contains("0xB8C9"));
            }
            other => panic!("expected Raw, got {other:?}"),
        }
    }

    #[test]
    fn registered_handler_takes_precedence() {
        struct Counter(AtomicU32);
        impl LogHandler for Counter {
            fn handle(&self, _pkt: &LogPacket) -> Decoded {
                self.0.fetch_add(1, Ordering::SeqCst);
                Decoded::Raw { description: "counter".into() }
            }
        }
        let counter = Arc::new(Counter(AtomicU32::new(0)));
        let mut router = LogRouter::new().with_default_fallback();
        router.register(0xB8C9, counter.clone());
        let _ = router.dispatch(&worked_pkt(), DiagSource::Fixture, 0).unwrap();
        let rec = router.dispatch(&worked_pkt(), DiagSource::Fixture, 0).unwrap();
        match rec.decoded {
            Some(Decoded::Raw { description }) => assert_eq!(description, "counter"),
            other => panic!("expected Raw counter, got {other:?}"),
        }
        assert_eq!(counter.0.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn no_handler_no_fallback_yields_none_decoded() {
        let router = LogRouter::new();
        let rec = router.dispatch(&worked_pkt(), DiagSource::Fixture, 0).unwrap();
        assert!(rec.decoded.is_none());
        assert_eq!(rec.payload.len(), 22);
    }

    #[test]
    fn parse_error_propagates() {
        let router = LogRouter::new();
        let short = [0x10u8, 0, 0];
        let err = router.dispatch(&short, DiagSource::Fixture, 0).unwrap_err();
        assert!(matches!(err, RouterError::Parse(_)));
    }
}
