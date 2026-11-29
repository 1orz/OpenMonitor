package com.cloudorz.openmonitor.feature.signal.vm

import android.net.TrafficStats
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.signal.SignalDataSource
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.CellularSnapshot
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.feature.signal.ui.state.SignalHistory
import com.cloudorz.openmonitor.feature.signal.ui.state.TimedValue
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * UI state for the Signal feature. The screen-level [selectedSlotIndex]
 * lives on the ViewModel because the user picks the SIM via a top selector
 * and the choice must survive snapshot updates and process recreation
 * (Compose-side `rememberSaveable` is insufficient because the selector and
 * tab content are sibling composables).
 *
 * [selectedSlot] / [selectedCell] / [selectedNeighbors] are derived getters
 * that keep tabs free of slot lookup boilerplate.
 */
data class SignalUiState(
    val snapshot: CellularSnapshot = CellularSnapshot(),
    val history: SignalHistory = SignalHistory(),
    val selectedSlotIndex: Int = 0,
) {
    val selectedSlot: Slot? get() = snapshot.slots.getOrNull(selectedSlotIndex)

    val selectedCell: Cell? get() = selectedSlot?.cell?.takeIf { it.hasId() || it.hasSignal() }

    val selectedNeighbors: List<Cell> get() = selectedSlot?.ncells.orEmpty()
}

/** Width of the live-trend ring buffer rendered by `SignalTrendChart`. */
private const val HISTORY_WINDOW_MS: Long = 60_000L

/**
 * Initial capacity hint for the per-series [ArrayDeque] ring buffers. Sized
 * for the worst realistic sampling cadence inside the 60 s window (~5 Hz)
 * so the deque rarely has to grow its backing array. Not a hard cap — the
 * deque resizes if a faster stream ever exceeds it; eviction by [cutoff]
 * keeps the live size bounded regardless.
 */
private const val RING_CAPACITY: Int = 320

@HiltViewModel
class SignalViewModel @Inject constructor(
    private val dataSource: SignalDataSource,
    // Section-level owners of the diag-log subscriptions. Driving start/stop
    // from here (rather than the per-tab Signaling/Events ViewModels) keeps
    // the modem stream subscribed for the whole time the user is inside the
    // Cellular section — across OVERVIEW/NETWORK/SIGNALING/EVENTS tab swipes
    // — and only tears it down when they leave the section entirely. The
    // per-tab ViewModels just observe the resulting StateFlows.
    private val signalingDataSource: com.cloudorz.openmonitor.core.data.signaling.SignalingDataSource,
    private val eventsDataSource: com.cloudorz.openmonitor.core.data.events.EventsDataSource,
) : ViewModel() {

    private val selectedSlotIndex = MutableStateFlow(0)

    init {
        // The Cellular section's own signal-snapshot subscription stays
        // eager — every tab on this section relies on the slot list +
        // serving-cell read for headers and SIM selector, so we want it
        // ready immediately.
        dataSource.start()

        // Signaling / events subscriptions are *not* started here. They
        // are lazy — only the Signaling tab and Events tab themselves
        // start their data sources via SignalingViewModel / EventsViewModel
        // when the user actually navigates to those tabs. This avoids
        // accumulating records the user never asked to see.
    }

    override fun onCleared() {
        dataSource.stop()
        // Always stop+clear the per-tab streams on section exit even if
        // the user never opened those tabs — start() is idempotent so the
        // worst case is a no-op stop, and clear() guarantees the next
        // entry into the section starts with an empty list.
        signalingDataSource.stop()
        eventsDataSource.stop()
        signalingDataSource.clear()
        eventsDataSource.clear()
    }

    // Mobile-only throughput tracker. We deliberately use TrafficStats.getMobileRxBytes()
    // (cellular interface only) rather than getTotalRxBytes() so the App DL/UL trend
    // matches what dedicated cellular tools show — the user wants to see *what the modem is
    // moving*, not WiFi+Cellular combined. State is per-VM (kept across
    // recompositions but reset on process death; this matches the 60s history window).
    private var lastMobileRxBytes: Long = 0L
    private var lastMobileTxBytes: Long = 0L
    private var lastMobileTimestampMs: Long = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    private val history: StateFlow<SignalHistory> = selectedSlotIndex
        // Reset the trend ringbuffer whenever the user picks a different SIM
        // — without this, `runningFold` keeps accumulating and the new
        // slot's chart inherits the previous slot's history (so swapping
        // China Mobile LTE → China Unicom NR shows oddly identical curves
        // until 60 s of NR data has cycled the LTE samples out).
        .flatMapLatest { idx ->
            // The fold restarts here on a SIM switch AND on a WhileSubscribed(5s)
            // re-subscribe. Drop the throughput baseline so the first sample of the
            // new run returns null (a chart gap) instead of dividing a cumulative
            // byte delta by an unrelated, possibly-long elapsed gap.
            lastMobileTimestampMs = 0L
            // Per-series fixed-capacity ring buffers. We mutate these in place
            // across the fold (addLast on a new sample, removeFirst while the
            // head is older than the window) and snapshot to an immutable List
            // for each emitted SignalHistory — Compose reads the emitted lists,
            // so the snapshot must be a defensive copy, but the accumulation
            // path no longer allocates two full list copies per series per tick.
            val rsrpBuf = ArrayDeque<TimedValue>(RING_CAPACITY)
            val csiRsrpBuf = ArrayDeque<TimedValue>(RING_CAPACITY)
            val sinrBuf = ArrayDeque<TimedValue>(RING_CAPACITY)
            val appDlBuf = ArrayDeque<TimedValue>(RING_CAPACITY)
            val appUlBuf = ArrayDeque<TimedValue>(RING_CAPACITY)
            dataSource.snapshots.runningFold(SignalHistory()) { _, snapshot ->
                val cell = snapshot.slots.getOrNull(idx)?.cell?.takeIf { it.hasId() || it.hasSignal() }
                val ts = snapshot.timestampMs
                val cutoff = ts - HISTORY_WINDOW_MS
                // Append a value (when present) then evict any samples that
                // have aged out of the 60 s window. Preserves uniform time
                // sampling — unchanged values are NOT dropped, every tick that
                // carries a value adds a point.
                fun push(buf: ArrayDeque<TimedValue>, value: Float?) {
                    if (value != null) buf.addLast(TimedValue(ts, value))
                    while (buf.isNotEmpty() && buf.first().timestampMs < cutoff) {
                        buf.removeFirst()
                    }
                }
                val (dlMbps, ulMbps) = sampleMobileMbps()
                push(rsrpBuf, (cell?.rsrp ?: cell?.ssRsrp)?.toFloat())
                push(csiRsrpBuf, cell?.csiRsrp?.toFloat())
                push(sinrBuf, (cell?.sinr ?: cell?.ssSinr)?.toFloat())
                push(appDlBuf, dlMbps)
                push(appUlBuf, ulMbps)
                SignalHistory(
                    rsrp = rsrpBuf.toList(),
                    csiRsrp = csiRsrpBuf.toList(),
                    sinr = sinrBuf.toList(),
                    appDl = appDlBuf.toList(),
                    appUl = appUlBuf.toList(),
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SignalHistory())

    val uiState: StateFlow<SignalUiState> = combine(
        dataSource.snapshots,
        history,
        selectedSlotIndex,
    ) { snapshot, hist, idx ->
        // Clamp the selection if SIM count drops (eject / mode-change reset).
        val safe = idx.coerceIn(0, maxOf(0, snapshot.slots.size - 1))
        SignalUiState(snapshot = snapshot, history = hist, selectedSlotIndex = safe)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = SignalUiState(),
        )

    fun selectSlot(index: Int) {
        selectedSlotIndex.value = index
    }

    /**
     * Sample the cellular-only delta between this call and the previous one,
     * returning (downlink Mbps, uplink Mbps). First call after construction or
     * after a long gap returns null/null because there's no prior baseline.
     *
     * `TrafficStats.getMobileRxBytes()` returns `UNSUPPORTED` (-1) on emulators
     * or stripped ROMs without `xt_qtaguid`; we map that to null so the chart
     * shows a gap instead of a giant negative spike.
     */
    private fun sampleMobileMbps(): Pair<Float?, Float?> {
        val rx = TrafficStats.getMobileRxBytes()
        val tx = TrafficStats.getMobileTxBytes()
        val now = SystemClock.elapsedRealtime()
        if (rx < 0 || tx < 0) return null to null

        val prevTs = lastMobileTimestampMs
        val prevRx = lastMobileRxBytes
        val prevTx = lastMobileTxBytes
        lastMobileRxBytes = rx
        lastMobileTxBytes = tx
        lastMobileTimestampMs = now

        if (prevTs <= 0) return null to null
        val elapsedMs = now - prevTs
        if (elapsedMs <= 0) return null to null

        // bytesDelta * 8 = bits; bits / elapsedMs = bits/ms = kbits/s; / 1000 = Mbps.
        val dlMbps = (rx - prevRx).coerceAtLeast(0).toFloat() * 8f / elapsedMs.toFloat() / 1000f
        val ulMbps = (tx - prevTx).coerceAtLeast(0).toFloat() * 8f / elapsedMs.toFloat() / 1000f
        return dlMbps to ulMbps
    }
}
