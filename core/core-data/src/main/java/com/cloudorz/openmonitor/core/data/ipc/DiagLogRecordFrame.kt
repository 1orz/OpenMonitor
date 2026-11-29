package com.cloudorz.openmonitor.core.data.ipc

import kotlinx.serialization.json.JsonObject

/**
 * One push frame from the daemon's `diag_log_stream` channel. Mirrors
 * `DaemonFrame::DiagLogRecord { record }` on the Rust side. The `record`
 * payload is the canonical [com.cloudorz.openmonitor.daemon.DiagLogRecord]
 * shape (defined in `daemon-rust/src/diag_log/record.rs`), kept as a raw
 * `JsonObject` here so feature-specific data sources can decode only
 * the fields they care about without forcing every collector through
 * a single tagged-enum codec.
 *
 * Consumed by `DaemonSignalingDataSource` to drive the signaling tab.
 */
data class DiagLogRecordFrame(
    /** The full daemon-side `DiagLogRecord` JSON object. */
    val record: JsonObject,
)
