//! High-level cellular event timeline.
//!
//! Sits one layer above `diag_log` / `diag_nas` / `diag_rrc`: those modules
//! produce per-packet `DiagLogRecord`s; this module recognises *sequences*
//! and *contexts* and emits user-meaningful `CellularEvent`s (Attach
//! request, Attach accept, RRC setup, Handover, …). The signaling tab
//! shows raw records; the events tab shows this.
//!
//! Architecture:
//!
//!   `diag_log_stream::global()` (Bus<DiagLogRecord>)
//!       │
//!       ▼
//!   `events::start()` worker thread
//!       │   maps each interesting record to one or more `CellularEvent`s
//!       ▼
//!   `events::global()` (Bus<CellularEvent>)
//!       │
//!       ▼
//!   IPC bridge -> Android events tab UI
//!
//! First version is **stateless**: each NAS / RRC record that carries a
//! recognisable message produces one event immediately. Sequence-aware
//! events (RACH-attempt → response → success, intra-LTE handover, PDU
//! session establish multi-step) come in a later pass once the data shape
//! is real.

pub mod bus;
pub mod event;
pub mod qmi_state;
pub mod recognise;
pub mod worker;

pub use bus::{global, EventsBus};
pub use event::{CellularEvent, EventCategory, EventOutcome};
pub use worker::start;
