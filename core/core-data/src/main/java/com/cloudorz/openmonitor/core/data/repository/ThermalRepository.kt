package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.ThermalDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thermal data now comes from the daemon's topic-gated snapshot. The
 * [ThermalDataSource] stays around as a no-daemon fallback for the handful
 * of one-shot `suspend fun get*` calls below, but the hot path
 * ([observeThermalZones]) is pure snapshot subscription — the daemon only
 * samples full zones while at least one collector is active.
 */
@Singleton
class ThermalRepository @Inject constructor(
    private val thermalDataSource: ThermalDataSource,
    private val monitorDataSource: MonitorDataSource,
) {
    fun observeThermalZones(): Flow<List<ThermalZone>> =
        monitorDataSource.thermalZones().distinctUntilChanged()

    suspend fun getAllThermalZones(): List<ThermalZone> =
        monitorDataSource.latestSnapshot()?.thermalZones
            ?: thermalDataSource.getAllThermalZones()

    suspend fun getCpuTemperature(): Double? =
        monitorDataSource.latestSnapshot()?.cpuTempCelsius
            ?: thermalDataSource.getCpuTemperature()

    suspend fun getGpuTemperature(): Double? =
        monitorDataSource.latestSnapshot()?.gpuTempCelsius
            ?: thermalDataSource.getGpuTemperature()
}
