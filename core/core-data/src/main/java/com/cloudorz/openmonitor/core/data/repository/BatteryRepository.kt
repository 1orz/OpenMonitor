package com.cloudorz.openmonitor.core.data.repository

import android.content.Context
import androidx.core.content.edit
import com.cloudorz.openmonitor.core.data.battery.AppBatteryRecorder
import com.cloudorz.openmonitor.core.data.battery.BatteryCalibration
import com.cloudorz.openmonitor.core.data.datasource.BatteryDataSource
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.battery.BatteryChargingStatus
import com.cloudorz.openmonitor.core.model.battery.BatteryStatus
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Battery status = daemon snapshot (live fields: capacity, voltage, current,
 * temp, status, charger power) merged with [BatteryDataSource] (slow fields:
 * technology, health, charger type, cycle count, charge-full). Before this
 * refactor the repo polled [BatteryDataSource] every 5 s, re-reading
 * the `/sys/class/power_supply/battery/` tree through a shell round-trip
 * each time — duplicating what the Rust daemon already samples at 500 ms.
 *
 * Also owns the user-facing "record battery history" flag. We keep the
 * source-of-truth in app-side SharedPreferences so the UI is responsive
 * without a round-trip, and replay to the daemon on each connect — the
 * daemon persists its own copy too, but treating the app as authoritative
 * avoids the "app was reinstalled but daemon flag survived" surprise.
 */
@Singleton
class BatteryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val batteryDataSource: BatteryDataSource,
    private val monitorDataSource: MonitorDataSource,
    private val daemonClient: DaemonClient,
    private val calibration: BatteryCalibration,
    private val appBatteryRecorder: AppBatteryRecorder,
) {
    /**
     * Refresh the "slow" fields (technology, health, charger type, cycle
     * count, charge-full capacities) no more often than this. Snapshot
     * ticks between refreshes reuse the cached values.
     */
    private val slowRefreshIntervalMs: Long = 10_000L

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _recordingEnabled = MutableStateFlow(prefs.getBoolean(KEY_RECORDING_ENABLED, false))

    /**
     * True while the daemon is actively persisting battery samples to its CSV
     * archive. Default disabled — the user must opt-in via the battery
     * screen's "Record battery history" switch.
     */
    val recordingEnabled: StateFlow<Boolean> = _recordingEnabled.asStateFlow()

    init {
        // BASIC mode has no daemon to archive samples; the app-side
        // recorder follows the same switch and writes the same CSV format.
        appBatteryRecorder.bind(recordingEnabled)
    }

    /**
     * Reactive battery status. Emission rate follows the daemon snapshot
     * stream (~500 ms).
     */
    fun observeBatteryStatus(): Flow<BatteryStatus> = flow {
        var cached = batteryDataSource.getBatteryStatus()
        var lastRefreshMs = System.currentTimeMillis()
        emit(cached)
        monitorDataSource.snapshots.collect { snap ->
            val now = System.currentTimeMillis()
            if (now - lastRefreshMs >= slowRefreshIntervalMs) {
                cached = batteryDataSource.getBatteryStatus()
                lastRefreshMs = now
            }
            emit(mergeLive(cached, snap))
        }
    }.distinctUntilChanged()

    suspend fun getBatteryStatus(): BatteryStatus {
        val base = batteryDataSource.getBatteryStatus()
        val snap = monitorDataSource.latestSnapshot() ?: return base
        return mergeLive(base, snap)
    }

    /**
     * Flip the app's recording preference. Persists to SharedPreferences
     * synchronously, updates the flow, then pushes the new value to the
     * daemon. Idempotent — same-value calls short-circuit before touching
     * prefs or IPC.
     */
    suspend fun setRecordingEnabled(enabled: Boolean) {
        if (_recordingEnabled.value == enabled) return
        prefs.edit(commit = true) { putBoolean(KEY_RECORDING_ENABLED, enabled) }
        _recordingEnabled.value = enabled
        daemonClient.setBatteryRecording(enabled)
    }

    /**
     * Replay the current app-side flag to the daemon. Call this when a fresh
     * daemon connection is established — the daemon persists its own copy
     * across restarts, but treating the app as authoritative keeps the two
     * in sync whenever the user toggled while disconnected.
     */
    suspend fun syncRecordingStateToDaemon() {
        daemonClient.setBatteryRecording(_recordingEnabled.value)
    }

    private fun mergeLive(base: BatteryStatus, snap: MonitorSnapshot): BatteryStatus {
        val voltageV = snap.batteryVoltageUv?.let { it / 1_000_000.0 } ?: base.voltageV
        val capacity = snap.batteryCapacity ?: base.capacity
        val temperature = snap.batteryTempX10?.let { it / 10.0 } ?: base.temperatureCelsius
        val status = snap.batteryStatusCode?.let { androidStatusToChargingStatus(it) } ?: base.status

        // Prefer the untouched raw reading when the daemon supplies one.
        // `BatteryCalibration` handles the µA-vs-mA unit quirk and the
        // OEM-specific sign flip; without it, devices whose kernel reports
        // `current_now` already in mA were seeing the daemon's legacy
        // divide-by-1000 truncate them to zero.
        val currentMa: Int = run {
            val raw = snap.batteryCurrentRaw
            val voltageUv = snap.batteryVoltageUv
            if (raw != null && raw != 0L && raw != Long.MIN_VALUE && voltageUv != null) {
                // infer() assumes a discharge sample (it flips the sign so
                // discharge reads negative); detecting while charging would
                // lock in an inverted sign permanently.
                if (snap.batteryStatusCode == BATTERY_STATUS_DISCHARGING) {
                    calibration.autoDetectIfNeeded(
                        rawPower = voltageUv.toLong() * raw,
                    )
                }
                calibration.toMilliamps(raw).toInt()
            } else {
                snap.batteryCurrentMa ?: base.currentMa
            }
        }

        val powerW = abs(currentMa / 1000.0 * voltageV)
        // Don't stamp `System.currentTimeMillis()` into every emission —
        // nothing reads `BatteryStatus.timestamp` externally, and a per-tick
        // wall-clock value defeats `distinctUntilChanged` on the observe flow
        // (equals would never return true even when nothing else moved).
        return base.copy(
            capacity = capacity,
            temperatureCelsius = temperature,
            status = status,
            currentMa = currentMa,
            voltageV = voltageV,
            chargerPower = powerW,
        )
    }

    private fun androidStatusToChargingStatus(code: Int): BatteryChargingStatus = when (code) {
        // android.os.BatteryManager.BATTERY_STATUS_*
        2 -> BatteryChargingStatus.CHARGING
        3 -> BatteryChargingStatus.DISCHARGING
        4 -> BatteryChargingStatus.NOT_CHARGING
        5 -> BatteryChargingStatus.FULL
        else -> BatteryChargingStatus.UNKNOWN
    }

    companion object {
        private const val PREFS_NAME = "om_battery"
        private const val KEY_RECORDING_ENABLED = "recording_enabled"
        /** android.os.BatteryManager.BATTERY_STATUS_DISCHARGING */
        private const val BATTERY_STATUS_DISCHARGING = 3
    }
}
