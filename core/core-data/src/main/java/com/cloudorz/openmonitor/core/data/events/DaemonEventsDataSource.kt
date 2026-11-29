package com.cloudorz.openmonitor.core.data.events

import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.ipc.CellularEventFrame
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.model.events.CellularEvent
import com.cloudorz.openmonitor.core.model.events.EventCategory
import com.cloudorz.openmonitor.core.model.events.EventKind
import com.cloudorz.openmonitor.core.model.events.EventOutcome
import com.cloudorz.openmonitor.core.model.events.EventRat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OM-DaemonEventsDS"

/**
 * Hard cap on the event ring buffer. Mirrors the signaling tab's
 * eviction policy — keep ~1000 entries so the user can scroll back
 * through several minutes of activity without unbounded memory growth.
 */
internal const val MAX_BUFFERED_EVENTS: Int = 1000

/**
 * Production [EventsDataSource] backed by the daemon's `cellular_event`
 * push channel (`daemon-rust/src/events`).
 *
 * On [start] we begin collecting `cellularEvents` from [DaemonClient] and
 * issue `events_subscribe` (an RPC ack) on every connect. Each pushed
 * `CellularEvent` JSON is mapped via [mapEvent] and appended to a
 * bounded ring buffer.
 *
 * Same caveat as `DaemonSignalingDataSource`: the surrounding
 * `MonitorLauncher` is responsible for `DaemonClient.connect()`. The
 * daemon's subscription is per connection, so it is re-issued each time
 * [DaemonClient.connected] turns true; until then the UI shows an empty
 * list.
 */
@Singleton
class DaemonEventsDataSource @Inject constructor(
    private val daemonClient: DaemonClient,
) : EventsDataSource {

    private val _events = MutableStateFlow<List<CellularEvent>>(emptyList())
    override val events: StateFlow<List<CellularEvent>> = _events.asStateFlow()

    private var scope: CoroutineScope? = null
    @Volatile private var collectJob: Job? = null

    // Outlives [scope] so stop()'s unsubscribe actually reaches the wire;
    // [rpcMutex] keeps subscribe / unsubscribe RPCs in order.
    private val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rpcMutex = Mutex()

    // Daemon subscription ref-count: the UI (start/stop) counts as one
    // holder, each [holdSubscription] handle as another.
    private val holdLock = Any()
    private var holders = 0
    private var subscribeJob: Job? = null

    override fun start() {
        if (collectJob?.isActive == true) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        acquireDaemonSubscription()

        collectJob = s.launch {
            daemonClient.cellularEvents.collect { frame ->
                val ev = mapEvent(frame)
                if (ev != null) appendBounded(ev)
            }
        }
    }

    /**
     * Keep the daemon-side `events_subscribe` alive without touching the UI
     * ring buffer — used by the FPS session timeline recorder, which reads
     * [DaemonClient.cellularEvents] itself. Ref-counted together with
     * [start]/[stop], so the Events tab closing mid-recording (or a
     * recording ending while the tab is open) doesn't unsubscribe the other
     * consumer. Close the returned handle exactly once; extra closes are
     * ignored.
     */
    fun holdSubscription(): AutoCloseable {
        acquireDaemonSubscription()
        val released = AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) releaseDaemonSubscription()
        }
    }

    private fun acquireDaemonSubscription() {
        synchronized(holdLock) {
            holders++
            if (holders > 1) return
            // The daemon's events receiver lives on the connection, so
            // (re-)subscribe on every connect. `connected` is a StateFlow:
            // this covers "already connected" and every later reconnect.
            subscribeJob = rpcScope.launch {
                daemonClient.connected.filter { it }.collect {
                    rpcMutex.withLock {
                        runCatching {
                            daemonClient.sendRequest("events_subscribe")
                        }.onFailure { e ->
                            Log.w(TAG, "events_subscribe failed: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    private fun releaseDaemonSubscription() {
        synchronized(holdLock) {
            if (holders == 0) return
            holders--
            if (holders > 0) return
            subscribeJob?.cancel()
            subscribeJob = null
        }
        // Fire-and-forget unsubscribe on a scope that isn't being cancelled.
        // If the socket is already torn down the daemon prunes the receiver
        // on disconnect anyway. Skipped when a newer holder has taken over
        // by the time we hold the lock — its subscribe must win.
        rpcScope.launch {
            rpcMutex.withLock {
                if (synchronized(holdLock) { holders } == 0) {
                    runCatching {
                        daemonClient.sendRequest("events_unsubscribe")
                    }
                }
            }
        }
    }

    override fun clear() {
        _events.value = emptyList()
    }

    override fun stop() {
        if (scope == null) return
        collectJob?.cancel()
        collectJob = null
        scope?.cancel()
        scope = null
        releaseDaemonSubscription()
    }

    private fun appendBounded(ev: CellularEvent) {
        _events.update { current ->
            if (current.size >= MAX_BUFFERED_EVENTS) {
                current.drop(current.size - MAX_BUFFERED_EVENTS + 1) + ev
            } else {
                current + ev
            }
        }
    }
}

/**
 * Convert one canonical daemon `CellularEvent` JSON object into a
 * [CellularEvent] model. Pure function — extracted for unit tests in
 * `DaemonEventsMapperTest`. Returns null when a required field is
 * missing or contains a value not recognised by the model enums; the
 * daemon's `EventKind` set is wider than what an older app build may
 * know about, in which case we fall back to [EventKind.OTHER_NAS] /
 * [EventKind.OTHER_RRC] rather than dropping the row.
 */
internal fun mapEvent(frame: CellularEventFrame): CellularEvent? {
    val obj = frame.event
    val ts = obj["timestamp_ms"]?.jsonPrimitive?.longOrNull ?: return null
    val rat = parseRat(obj["rat"]?.jsonPrimitive?.contentOrNull)
    val category = parseCategory(obj["category"]?.jsonPrimitive?.contentOrNull) ?: return null
    val outcome = parseOutcome(obj["outcome"]?.jsonPrimitive?.contentOrNull) ?: return null
    val kindWire = obj["kind"]?.jsonPrimitive?.contentOrNull ?: return null
    val kind = EventKind.fromWire(kindWire) ?: fallbackKind(category)
    val summary = obj["summary"]?.jsonPrimitive?.contentOrNull ?: ""
    val details = obj["details"]?.let { if (it is JsonObject) it else null }
        ?: JsonObject(emptyMap())
    // Provenance tag passed through verbatim. Older daemon builds omit
    // the field entirely; in that case we leave the model field null
    // and the row is treated as real (no "M" badge).
    val source = obj["source"]?.jsonPrimitive?.contentOrNull
    return CellularEvent(
        timestampMs = ts,
        rat = rat,
        category = category,
        outcome = outcome,
        kind = kind,
        summary = summary,
        details = details,
        source = source,
    )
}

private fun parseRat(raw: String?): EventRat = when (raw) {
    "lte" -> EventRat.LTE
    "nr5g" -> EventRat.NR5G
    else -> EventRat.UNKNOWN
}

private fun parseCategory(raw: String?): EventCategory? = when (raw) {
    "nas" -> EventCategory.NAS
    "rrc" -> EventCategory.RRC
    "cell" -> EventCategory.CELL
    "other" -> EventCategory.OTHER
    else -> null
}

private fun parseOutcome(raw: String?): EventOutcome? = when (raw) {
    "success" -> EventOutcome.SUCCESS
    "failure" -> EventOutcome.FAILURE
    "in_progress" -> EventOutcome.IN_PROGRESS
    else -> null
}

private fun fallbackKind(category: EventCategory): EventKind = when (category) {
    EventCategory.RRC -> EventKind.OTHER_RRC
    else -> EventKind.OTHER_NAS
}
