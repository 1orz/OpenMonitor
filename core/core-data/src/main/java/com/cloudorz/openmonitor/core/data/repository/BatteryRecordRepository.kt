package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.battery.AppBatteryRecorder
import com.cloudorz.openmonitor.core.data.battery.AppUsageAggregate
import com.cloudorz.openmonitor.core.data.battery.BatteryCsvDataSource
import com.cloudorz.openmonitor.core.data.datasource.AppInfoResolver
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.model.battery.AppUsageEntry
import com.cloudorz.openmonitor.core.model.battery.BatteryChartPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Battery history repository, backed by the daemon's CSV archive.
 *
 * The Room `battery_records` table is no longer written or read — the daemon
 * writes segmented CSV files, and [BatteryCsvDataSource] reads them. This
 * repository keeps a thin API so the ViewModel layer doesn't care which
 * storage backend is live.
 */
@Singleton
class BatteryRecordRepository @Inject constructor(
    private val csvDataSource: BatteryCsvDataSource,
    private val appInfoResolver: AppInfoResolver,
    private val daemonClient: DaemonClient,
    private val appBatteryRecorder: AppBatteryRecorder,
) {
    /** Chart-ready points for `[startMs, endMs]`. Re-emits every time the daemon appends. */
    fun getRecordsForChart(startMs: Long, endMs: Long): Flow<List<BatteryChartPoint>> =
        csvDataSource.observeChartPoints(startMs, endMs)

    /**
     * Per-app battery usage breakdown for `[startMs, endMs]`.
     *
     * Now a Flow — previously a one-shot suspend, which caused the breakdown
     * list to go stale once the chart Flow kept advancing. Consumers
     * typically collect in a ViewModel scope and let the UI recompose.
     */
    fun getAppUsageBreakdown(startMs: Long, endMs: Long): Flow<List<AppUsageEntry>> =
        csvDataSource
            .observeAppAggregates(startMs, endMs)
            .map { aggregates -> aggregates.map(::toEntry) }
            .flowOn(Dispatchers.Default)

    /** Delete CSV segments entirely older than [cutoffMs]. */
    suspend fun deleteOlderThan(cutoffMs: Long) = csvDataSource.deleteOlderThan(cutoffMs)

    /**
     * Tell the daemon to delete every persisted charge/discharge CSV
     * segment. Returns the file count the daemon removed. Safe to call
     * while recording is enabled — the daemon's sampler will drop its
     * current writer on the next tick and open a fresh segment.
     */
    suspend fun clearHistory(): Int =
        if (daemonClient.connected.value) {
            daemonClient.clearBatteryHistory()
        } else {
            // BASIC: the segments were written by the app itself.
            appBatteryRecorder.clearLocalHistory()
        }

    private fun toEntry(aggregate: AppUsageAggregate): AppUsageEntry {
        val baseLabel = appInfoResolver
            .resolveLabel(aggregate.packageName)
            .ifEmpty { aggregate.packageName }
        // The UI layer formats the `userId != 0` suffix via string resources;
        // we keep `appLabel` as the clean base so tests and non-Compose
        // consumers (CSV export) don't see inlined localised text.
        return AppUsageEntry(
            packageName = aggregate.packageName,
            appLabel = baseLabel,
            iconBitmap = appInfoResolver.resolveIcon(aggregate.packageName),
            avgPowerW = aggregate.avgPowerW,
            avgTemp = aggregate.avgTemp,
            maxTemp = aggregate.maxTemp,
            durationMs = aggregate.durationMs,
            userId = aggregate.userId,
        )
    }
}
