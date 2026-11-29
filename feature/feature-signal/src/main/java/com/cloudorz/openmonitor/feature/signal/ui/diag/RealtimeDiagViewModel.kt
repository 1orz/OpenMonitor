package com.cloudorz.openmonitor.feature.signal.ui.diag

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.diag.DiagBandCaps
import com.cloudorz.openmonitor.core.data.diag.DiagCellLocation
import com.cloudorz.openmonitor.core.data.diag.DiagDeviceRev
import com.cloudorz.openmonitor.core.data.diag.DiagEvent
import com.cloudorz.openmonitor.core.data.diag.DiagHomeNetwork
import com.cloudorz.openmonitor.core.data.diag.DiagIds
import com.cloudorz.openmonitor.core.data.diag.DiagLteCphyCa
import com.cloudorz.openmonitor.core.data.diag.DiagOperatingMode
import com.cloudorz.openmonitor.core.data.diag.DiagRepository
import com.cloudorz.openmonitor.core.data.diag.DiagRfBandInfo
import com.cloudorz.openmonitor.core.data.diag.DiagSessionStatus
import com.cloudorz.openmonitor.core.data.diag.DiagSignalInfo
import com.cloudorz.openmonitor.core.data.diag.DiagSysInfo
import com.cloudorz.openmonitor.core.data.diag.DiagTxRxInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Drives the realtime DIAG tab. Holds:
 *
 * - the daemon DIAG session status (which QMI services are reachable)
 * - one-shot DMS device info (IMEI / baseband / band caps) read once
 *   per `refresh()` cycle
 * - polling NAS signal info, refreshed every [SIGNAL_POLL_MS]
 *
 * Polling kicks off on first `start()` and stops on `stop()`. The tab
 * calls these from a `LaunchedEffect` keyed on lifecycle resume.
 */
@HiltViewModel
class RealtimeDiagViewModel @Inject constructor(
    private val repo: DiagRepository,
) : ViewModel() {

    companion object {
        /** NAS signal info polling cadence (ms). 1 Hz keeps UI responsive
         *  without flooding the daemon — Phase 2B will switch this to
         *  push-based once `NAS_INDICATION_REGISTER` is wired up. */
        const val SIGNAL_POLL_MS = 1_000L

        /** Heartbeat cadence in indication-driven mode — refreshes
         *  cell_location + lte_cphy_ca which don't have a per-event
         *  indication. Slow enough not to compete with the live push
         *  stream. */
        const val HEARTBEAT_MS = 5_000L

        /** Number of times to retry the initial `diag_status` call when
         *  the daemon's lazy DiagSession init races our request. */
        const val STATUS_RETRY_MAX = 4

        /** Backoff between status retries — ~600 ms so we cover the
         *  daemon's QRTR NEW_LOOKUP window without slowing real-failure
         *  surfacing too much. */
        const val STATUS_RETRY_BACKOFF_MS = 600L
    }

    private val _state = MutableStateFlow(RealtimeDiagState())
    val state: StateFlow<RealtimeDiagState> = _state.asStateFlow()

    private var pollJob: Job? = null

    /** Idempotent. Triggers a fresh `diag_status` + DMS device info read,
     *  attempts indication subscribe, and falls back to 1Hz polling
     *  when the subscribe fails. */
    fun start() {
        if (pollJob?.isActive == true) return
        // The daemon drops indication subscriptions with the connection, so
        // re-run the whole session on every reconnect; collectLatest also
        // cancels a session whose connection went away.
        pollJob = viewModelScope.launch {
            repo.connected.collectLatest { up -> if (up) runSession() }
        }
    }

    private suspend fun runSession() {
        // 1) status probe + one-shot DMS reads. The first call after
        //    daemon spawn often races the lazy DiagSession init
        //    (QRTR socket + NEW_LOOKUP take ~hundreds of ms) and can
        //    time out at the IPC layer. Retry a few times with
        //    short backoff so the UI doesn't lock onto "unavailable"
        //    just because we won the race against `cargo run`.
        var status = repo.status()
        var attempt = 0
        while (status == null && attempt < STATUS_RETRY_MAX) {
            attempt += 1
            delay(STATUS_RETRY_BACKOFF_MS)
            status = repo.status()
        }
        _state.update { it.copy(status = status, statusError = status == null) }
        if (status?.dmsAvailable == true) {
            refreshDeviceInfo()
        }
        if (status?.nasAvailable != true) return

        // 2) Initial NAS one-shot snapshot — indications only fire
        //    on change, so we need a baseline before subscribing.
        initialNasFetch()

        // 3) Try indication subscribe; fall back to polling on
        //    failure (older modems / SoCs without all indicators).
        val subscribed = repo.subscribe()
        _state.update { it.copy(indicationsSubscribed = subscribed) }

        if (subscribed) {
            runIndicationDriven()
        } else {
            runPollingFallback()
        }
    }

    private suspend fun initialNasFetch() {
        val sig = repo.signalInfo()
        val cell = repo.cellLocation()
        val sys = repo.sysInfo()
        val rf = repo.rfBandInfo()
        val ca = repo.lteCphyCa()
        // Pick the right TX/RX chain to query based on current RAT —
        // querying a RAT the modem isn't camped on returns MALFORMED.
        val txRx = pickTxRxFor(sys, cell)
        _state.update {
            it.copy(
                signalInfo = sig,
                signalInfoErr = sig == null,
                lastSignalUpdateMs = System.currentTimeMillis(),
                cellLocation = cell,
                sysInfo = sys,
                rfBandInfo = rf,
                lteCphyCa = ca,
                txRxInfo = txRx,
            )
        }
    }

    /** Choose `tx_rx_info_nr5g` vs `tx_rx_info_lte` based on whether the
     *  modem is camped on NR5G SA, EN-DC NSA, or pure LTE. EN-DC NSA
     *  prefers the NR5G chain (more interesting RSRP), falls back to
     *  LTE if the NR5G query fails. */
    private suspend fun pickTxRxFor(
        sys: DiagSysInfo?,
        cell: com.cloudorz.openmonitor.core.data.diag.DiagCellLocation?,
    ): DiagTxRxInfo? {
        val hasNr = sys?.isNr5gSa == true || sys?.isEndcNsa == true ||
            cell?.nr5gServing != null
        val hasLte = sys?.lteSrvStatus == 2 || cell?.lteServing != null
        return when {
            hasNr -> repo.txRxInfoNr5g() ?: if (hasLte) repo.txRxInfoLte() else null
            hasLte -> repo.txRxInfoLte()
            else -> null
        }
    }

    private suspend fun runIndicationDriven() = coroutineScope {
        // Indication collector — runs concurrently with the heartbeat loop
        // below. We don't await it; the parent coroutine cancels on stop().
        launch {
            repo.events.collect { ev ->
                when (ev) {
                    is DiagEvent.SignalInfoChanged -> _state.update {
                        it.copy(
                            signalInfo = ev.info,
                            signalInfoErr = false,
                            lastSignalUpdateMs = System.currentTimeMillis(),
                        )
                    }
                    is DiagEvent.SysInfoChanged ->
                        _state.update { it.copy(sysInfo = ev.info) }
                    is DiagEvent.RfBandChanged ->
                        _state.update { it.copy(rfBandInfo = ev.info) }
                    DiagEvent.ServingSystemChanged -> {
                        val cell = repo.cellLocation()
                        _state.update {
                            it.copy(cellLocation = cell ?: it.cellLocation)
                        }
                    }
                }
            }
        }
        // 5s heartbeat — polls cell_location (no clean indication source),
        // refreshes lte_cphy_ca (fires on CA reconfig only), and re-reads
        // signal_info as a sanity check so the UI doesn't show stale data
        // if the modem stops emitting indications mid-session. Also
        // refreshes tx_rx_info because there's no indication for it either.
        while (isActive) {
            delay(HEARTBEAT_MS)
            val cell = repo.cellLocation()
            val ca = repo.lteCphyCa()
            val sig = repo.signalInfo()
            val sys = _state.value.sysInfo
            val txRx = pickTxRxFor(sys, cell ?: _state.value.cellLocation)
            _state.update {
                it.copy(
                    cellLocation = cell ?: it.cellLocation,
                    lteCphyCa = ca ?: it.lteCphyCa,
                    signalInfo = sig ?: it.signalInfo,
                    signalInfoErr = sig == null && it.signalInfo == null,
                    lastSignalUpdateMs = if (sig != null) System.currentTimeMillis() else it.lastSignalUpdateMs,
                    txRxInfo = txRx ?: it.txRxInfo,
                )
            }
        }
    }

    private suspend fun runPollingFallback() = coroutineScope {
        var tickIdx = 0L
        while (isActive && _state.value.status?.nasAvailable == true) {
            val sig = repo.signalInfo()
            _state.update {
                it.copy(
                    signalInfo = sig,
                    signalInfoErr = sig == null,
                    lastSignalUpdateMs = System.currentTimeMillis(),
                )
            }
            if (tickIdx % 2 == 0L) {
                val cell = repo.cellLocation()
                val sys = repo.sysInfo()
                val rf = repo.rfBandInfo()
                val ca = repo.lteCphyCa()
                val txRx = pickTxRxFor(sys ?: _state.value.sysInfo, cell ?: _state.value.cellLocation)
                _state.update {
                    it.copy(
                        cellLocation = cell ?: it.cellLocation,
                        sysInfo = sys ?: it.sysInfo,
                        rfBandInfo = rf ?: it.rfBandInfo,
                        lteCphyCa = ca ?: it.lteCphyCa,
                        txRxInfo = txRx ?: it.txRxInfo,
                    )
                }
            }
            tickIdx += 1
            delay(SIGNAL_POLL_MS)
        }
    }

    /** Stop the indication / polling loop. Best-effort unsubscribe. */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
        viewModelScope.launch {
            runCatching { repo.unsubscribe() }
        }
    }

    /** Force-refresh DMS + NAS one-shots (manual pull-to-refresh entry point). */
    fun refreshDeviceInfo() {
        viewModelScope.launch {
            val ids = repo.deviceIds()
            val rev = repo.deviceRevId()
            val sw = repo.softwareVersion()
            val mfr = repo.manufacturer()
            val model = repo.model()
            val hwRev = repo.hardwareRev()
            val mode = repo.operatingMode()
            val caps = repo.bandCapabilities()
            val home = repo.homeNetwork()
            val operator = repo.operatorName()
            _state.update {
                it.copy(
                    ids = ids,
                    deviceRev = rev,
                    softwareVersion = sw,
                    manufacturer = mfr,
                    model = model,
                    hardwareRev = hwRev,
                    operatingMode = mode,
                    bandCaps = caps,
                    homeNetwork = home,
                    operatorName = operator,
                )
            }
        }
    }

    override fun onCleared() {
        stop()
    }
}

/** UI state for the realtime DIAG tab. */
data class RealtimeDiagState(
    val status: DiagSessionStatus? = null,
    val statusError: Boolean = false,

    val signalInfo: DiagSignalInfo? = null,
    val signalInfoErr: Boolean = false,
    val lastSignalUpdateMs: Long = 0,

    val ids: DiagIds? = null,
    val deviceRev: DiagDeviceRev? = null,
    val softwareVersion: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val hardwareRev: String? = null,
    val operatingMode: DiagOperatingMode? = null,
    val bandCaps: DiagBandCaps? = null,

    // Phase A2 additions — refreshed by polling loop or manual refresh.
    val sysInfo: DiagSysInfo? = null,
    val cellLocation: DiagCellLocation? = null,
    val lteCphyCa: DiagLteCphyCa? = null,
    val rfBandInfo: DiagRfBandInfo? = null,
    val homeNetwork: DiagHomeNetwork? = null,
    val operatorName: String? = null,

    /** Per-receive-chain RSRP / Ec/Io / RSRQ split, queried for whichever
     *  RAT the modem is camped on. Heartbeat / 2 Hz polling refreshes it. */
    val txRxInfo: DiagTxRxInfo? = null,

    /** True while indication subscribe is active. False means we're
     *  running on 1 Hz polling fallback (older modem or modem rejected
     *  one of our indication TLVs). */
    val indicationsSubscribed: Boolean = false,
)
