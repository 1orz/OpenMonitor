package com.cloudorz.openmonitor.core.data.ipc

import kotlinx.serialization.json.JsonObject

/**
 * One push frame from the daemon's events stream. Mirrors
 * `DaemonFrame::CellularEvent { event }` on the Rust side
 * (`daemon-rust/src/ipc.rs`). The `event` payload is the canonical
 * `CellularEvent` shape from `daemon-rust/src/events/event.rs`, kept as a
 * raw [JsonObject] so the feature data source can decode only the fields
 * it cares about without forcing every consumer through a single tagged
 * codec.
 *
 * Consumed by `DaemonEventsDataSource` to drive the events tab.
 */
data class CellularEventFrame(
    /** The full daemon-side `CellularEvent` JSON object. */
    val event: JsonObject,
)
