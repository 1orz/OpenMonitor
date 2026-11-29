package com.cloudorz.openmonitor.core.data.timeline

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.datasource.DisplayDataSource
import com.cloudorz.openmonitor.core.data.datasource.ThermalStatusDataSource
import com.cloudorz.openmonitor.core.data.events.DaemonEventsDataSource
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.repository.FpsRepository
import com.cloudorz.openmonitor.core.data.signal.CellularRepository
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

/**
 * Captures the unified session timeline while an FPS recording runs:
 *
 *  - daemon cellular events (handover, RRC re-establishment, RAT / band /
 *    PLMN changes, NAS rejects, …) — ROOT / SHIZUKU / ADB only, silently
 *    absent without a daemon connection;
 *  - serving-cell and RAT changes from [CellularRepository] (framework
 *    telephony — works in BASIC mode too);
 *  - PowerManager thermal status changes;
 *  - charger plug / unplug;
 *  - display refresh-rate changes.
 *
 * Every event is written straight to `fps_session_events` with a wall-clock
 * timestamp — the same clock the frame rows use — so the session charts can
 * place markers on the frame time axis. Mapping / filtering lives in
 * [SessionTimelineMapper] (unit-tested); this class only wires sources.
 */
@Singleton
class SessionTimelineRecorder @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val daemonClient: DaemonClient,
    private val daemonEvents: DaemonEventsDataSource,
    private val cellularRepository: CellularRepository,
    private val thermalStatusDataSource: ThermalStatusDataSource,
    private val displayDataSource: DisplayDataSource,
    private val fpsRepository: FpsRepository,
) {
    companion object {
        private const val TAG = "OM-SessionTimeline"

        /** Daemon events stamped slightly before the session (clock skew, queued frames) are still kept. */
        private const val EARLY_EVENT_GRACE_MS = 1_000L
    }

    /**
     * Start capturing into [sessionId] as a child of [scope]; cancel the
     * returned job (or [scope]) to stop. Subscriptions held for the capture
     * are released when the job completes.
     */
    fun launchIn(scope: CoroutineScope, sessionId: Long, sessionStartMs: Long): Job = scope.launch {
        val eventsHold = daemonEvents.holdSubscription()
        // Lightweight: only callbacks + a slow pulse, so the cellular source
        // doesn't add dumpsys / binder load to the recording it measures.
        val cellularHold = cellularRepository.hold(lightweight = true)
        try {
            coroutineScope {
                launchSource("daemon-events") { collectDaemonEvents(sessionId, sessionStartMs) }
                launchSource("cellular") { collectCellular(sessionId) }
                launchSource("thermal") { collectThermal(sessionId) }
                launchSource("charger") { collectCharger(sessionId) }
                launchSource("refresh-rate") { collectRefreshRate(sessionId) }
            }
        } finally {
            cellularHold.close()
            eventsHold.close()
        }
    }

    /** One failing source must not take the others (or the recording) down. */
    private fun CoroutineScope.launchSource(name: String, block: suspend () -> Unit) = launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "timeline source '$name' failed", e)
        }
    }

    private suspend fun record(sessionId: Long, event: SessionTimelineEvent) {
        try {
            fpsRepository.appendTimelineEvent(sessionId, event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to store timeline event ${event.kind}", e)
        }
    }

    private suspend fun collectDaemonEvents(sessionId: Long, sessionStartMs: Long) {
        daemonClient.cellularEvents.collect { frame ->
            val event = SessionTimelineMapper.fromDaemonEvent(frame.event) ?: return@collect
            if (event.timestamp < sessionStartMs - EARLY_EVENT_GRACE_MS) return@collect
            record(sessionId, event)
        }
    }

    private suspend fun collectCellular(sessionId: Long) {
        // The StateFlow may still hold a snapshot from the last time the
        // Cellular screen ran; only fresh snapshots (emitted after the hold
        // started the listeners) may prime the tracker.
        val freshAfter = System.currentTimeMillis()
        val tracker = CellularTimelineTracker()
        cellularRepository.snapshots.collect { snapshot ->
            if (snapshot.timestampMs < freshAfter) return@collect
            val state = SessionTimelineMapper.servingCellState(snapshot)
            for (event in tracker.onState(snapshot.timestampMs, state)) record(sessionId, event)
        }
    }

    private suspend fun collectThermal(sessionId: Long) {
        var previous: Int? = null
        thermalStatusDataSource.thermalStatus.collect { status ->
            SessionTimelineMapper.thermalChange(System.currentTimeMillis(), previous, status)
                ?.let { record(sessionId, it) }
            if (status != null) previous = status
        }
    }

    private suspend fun collectCharger(sessionId: Long) {
        var previous: Int? = null
        pluggedStates().collect { plugged ->
            SessionTimelineMapper.chargerChange(System.currentTimeMillis(), previous, plugged)
                ?.let { record(sessionId, it) }
            previous = plugged
        }
    }

    private suspend fun collectRefreshRate(sessionId: Long) {
        val debouncer = RefreshRateDebouncer()
        displayDataSource.observeLiveDisplay(1_000L)
            .map { it.refreshRateHz.roundToInt() }
            .distinctUntilChanged()
            .collectLatest { hz ->
                debouncer.onSample(System.currentTimeMillis(), hz)
                // A newer rate cancels this wait (collectLatest), so only a
                // rate that held for the whole window settles.
                delay(RefreshRateDebouncer.DEFAULT_MIN_HOLD_MS)
                val event = debouncer.onSettled(System.currentTimeMillis()) ?: return@collectLatest
                // Don't let the next sample cancel the write of a settled event.
                withContext(NonCancellable) { record(sessionId, event) }
            }
    }

    /**
     * `BatteryManager.EXTRA_PLUGGED` from ACTION_BATTERY_CHANGED. The sticky
     * intent is delivered on registration, which primes the first value;
     * the plug type comes with the same intent, unlike POWER_CONNECTED.
     */
    private fun pluggedStates(): Flow<Int> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                trySend(intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    }.distinctUntilChanged()
}
