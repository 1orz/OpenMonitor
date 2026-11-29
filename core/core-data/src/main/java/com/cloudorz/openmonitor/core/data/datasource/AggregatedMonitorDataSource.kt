package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.MonitorSnapshotAdapter
import com.cloudorz.openmonitor.core.data.util.MonitorParser
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AggregatedMonitorDataSource @Inject constructor(
    private val daemonClient: DaemonClient,
    private val basicModeSnapshotSource: BasicModeSnapshotSource,
    @param:ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "OM-AggregatedMonitor"
    }

    private val batteryManager: BatteryManager by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }

    @Volatile private var lastSnapshot: MonitorSnapshot? = null

    suspend fun collectSnapshot(): MonitorSnapshot {
        if (daemonClient.connected.value) {
            val snap = daemonClient.snapshots.replayCache.firstOrNull()
            if (snap != null) {
                val result = MonitorSnapshotAdapter.toDomain(snap)
                val enriched = if (result.batteryCurrentMa == null || result.batteryCurrentMa == 0) {
                    result.copy(batteryCurrentMa = getBatteryCurrentFromApi())
                } else result
                lastSnapshot = enriched
                return enriched
            }
        }

        // No daemon (BASIC, or a privileged mode mid-launch): use the
        // framework-API snapshot from BasicModeSnapshotSource (battery,
        // memory, cpu-freq + load estimate, GPU estimate, thermal status /
        // headroom) — the ticker's latest frame if fresh, else built on
        // demand (widget / notification refresh with no UI subscribed) —
        // rather than a stale daemon frame or a mostly-null object.
        val latest = runCatching { basicModeSnapshotSource.latestOrBuild() }
            .onFailure { Log.d(TAG, "basic snapshot failed", it) }
            .getOrNull()
        if (latest != null) {
            return if (latest.batteryCurrentMa == null || latest.batteryCurrentMa == 0) {
                latest.copy(batteryCurrentMa = getBatteryCurrentFromApi(), fpsData = null)
            } else {
                latest.copy(fpsData = null)
            }
        }
        return MonitorSnapshot(
            batteryCurrentMa = getBatteryCurrentFromApi(),
            fpsData = null,
        )
    }

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun getBatteryCurrentFromApi(): Int? {
        val status = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val currentUa = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (currentUa != Int.MIN_VALUE && currentUa != 0) {
            val ma = MonitorParser.normalizeCurrentToMa(currentUa.toLong())
            return MonitorParser.ensureCurrentSign(ma, isCharging)
        }
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val raw = intent?.getIntExtra("current_now", 0) ?: 0
            if (raw != 0) {
                val ma = MonitorParser.normalizeCurrentToMa(raw.toLong())
                MonitorParser.ensureCurrentSign(ma, isCharging)
            } else null
        } catch (e: Exception) {
            Log.d(TAG, "getBatteryCurrentFromIntent failed", e)
            null
        }
    }

}
