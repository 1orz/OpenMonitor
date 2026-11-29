package com.cloudorz.openmonitor.core.data.events

import com.cloudorz.openmonitor.core.model.events.CellularEvent
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract the events data layer fulfils. The UI subscribes to a
 * read-only [events] StateFlow holding the most recent N decoded
 * cellular events (newest last). [start] / [stop] gate the underlying
 * daemon subscription so the IPC channel isn't pinned open when no
 * Events screen is on top.
 *
 * Production implementation is [DaemonEventsDataSource]. There is no app-side
 * fake: development/demo rows come through the same daemon IPC path with
 * `source = "fixture"`, letting the UI mark them with the mock badge.
 */
interface EventsDataSource {
    /**
     * Ring buffer of the last N recognised events. Newest at the tail
     * so a `LazyColumn` reading the list in order can scroll-to-bottom
     * on each update.
     */
    val events: StateFlow<List<CellularEvent>>

    fun start()
    fun stop()

    /** Drop every buffered event. See SignalingDataSource.clear() for rationale. */
    fun clear()
}
