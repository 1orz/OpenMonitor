package com.cloudorz.openmonitor.core.data.repository

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.cloudorz.openmonitor.core.data.datasource.ThermalDataSource
import com.cloudorz.openmonitor.core.data.datasource.ThermalStatusDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.thermal.ThermalStatusInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thermal data now comes from the daemon's topic-gated snapshot. The
 * [ThermalDataSource] stays around as a no-daemon fallback for the handful
 * of one-shot `suspend fun get*` calls below, but the hot path
 * ([observeThermalZones]) is pure snapshot subscription — the daemon only
 * samples full zones while at least one collector is active.
 *
 * Without a daemon (BASIC), [observeThermalZones] polls whatever zones the
 * app can read directly (a minority of devices) and otherwise emits a
 * single synthetic "battery" zone from the battery intent, so consumers
 * never sit on an empty stream. [observeThermalStatus] adds the framework
 * throttling status / headroom, which works in every mode.
 */
@Singleton
class ThermalRepository @Inject constructor(
    private val thermalDataSource: ThermalDataSource,
    private val monitorDataSource: MonitorDataSource,
    private val thermalStatusDataSource: ThermalStatusDataSource,
    @param:ApplicationContext private val context: Context,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeThermalZones(): Flow<List<ThermalZone>> =
        monitorDataSource.connected
            .flatMapLatest { connected ->
                if (connected) monitorDataSource.thermalZones() else basicThermalZones()
            }
            .distinctUntilChanged()

    /** PowerManager throttling status + headroom (+ thresholds on API 35+). */
    fun observeThermalStatus(periodMs: Long = 2_000L): Flow<ThermalStatusInfo> =
        thermalStatusDataSource.observeInfo(periodMs)

    suspend fun getAllThermalZones(): List<ThermalZone> =
        monitorDataSource.latestSnapshot()?.thermalZones
            ?: thermalDataSource.getAllThermalZones()

    suspend fun getCpuTemperature(): Double? =
        monitorDataSource.latestSnapshot()?.cpuTempCelsius
            ?: thermalDataSource.getCpuTemperature()

    suspend fun getGpuTemperature(): Double? =
        monitorDataSource.latestSnapshot()?.gpuTempCelsius
            ?: thermalDataSource.getGpuTemperature()

    private fun basicThermalZones(): Flow<List<ThermalZone>> = flow {
        // Probe once: if direct /sys/class/thermal reads are denied (most
        // Android 10+ devices), skip straight to the battery zone instead of
        // hitting SELinux every tick.
        var directReadable = thermalDataSource.getAllThermalZones().isNotEmpty()
        while (currentCoroutineContext().isActive) {
            val zones = if (directReadable) thermalDataSource.getAllThermalZones() else emptyList()
            if (directReadable && zones.isEmpty()) directReadable = false
            emit(zones.ifEmpty { listOfNotNull(batteryZone()) })
            delay(BASIC_ZONE_POLL_MS)
        }
    }.flowOn(Dispatchers.IO)

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun batteryZone(): ThermalZone? {
        val intent: Intent? = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?: return null
        if (tenths == Int.MIN_VALUE || tenths == 0) return null
        return ThermalZone(
            index = 0,
            name = "battery",
            type = "battery",
            temperatureCelsius = tenths / 10.0,
        )
    }

    private companion object {
        const val BASIC_ZONE_POLL_MS = 2_000L
    }
}
