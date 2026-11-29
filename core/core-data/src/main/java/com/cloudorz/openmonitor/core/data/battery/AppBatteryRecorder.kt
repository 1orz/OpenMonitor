package com.cloudorz.openmonitor.core.data.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.datasource.ForegroundAppDataSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-side battery recorder for BASIC mode, where no daemon exists to write
 * the `battery/{charge,discharge}` CSV archive.
 *
 * Samples every [SAMPLE_INTERVAL_MS] (the daemon's cadence) while the
 * privilege mode is BASIC and the user's "record battery history" switch is
 * on, and writes daemon-format rows into `filesDir/battery_app` — one of
 * the roots [BatteryCsvDataSource] reads — so the history chart, per-app
 * list, screen-on time and drain estimate work without root. It is kept
 * apart from the root daemon's `filesDir/battery`, which the daemon creates
 * as uid 0: after a drop from ROOT to BASIC the app uid can neither create
 * segments in nor unlink segments from those directories.
 *
 * Fields come from public APIs: capacity / voltage / temperature / status
 * from the sticky battery intent, current from `BATTERY_PROPERTY_CURRENT_NOW`
 * (raw, calibrated by [BatteryCalibration] on read like the daemon's),
 * foreground app from UsageStats (empty without usage access) and screen
 * state from `PowerManager.isInteractive`.
 *
 * Runs only while the app process is alive (the floating monitor's
 * foreground service keeps it alive in the background); gaps are handled by
 * the reader's gap caps.
 */
@Singleton
class AppBatteryRecorder @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val permissionManager: PermissionManager,
    private val foregroundAppDataSource: ForegroundAppDataSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writerLock = Mutex()
    private val root: File by lazy { File(context.filesDir, ROOT_DIR) }
    private var writer: BatteryCsvSegmentWriter? = null
    @Volatile private var bound = false

    private val batteryManager: BatteryManager? by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    }

    /**
     * Start following [recordingEnabled]. Idempotent; called once by
     * [com.cloudorz.openmonitor.core.data.repository.BatteryRepository],
     * which the Application constructs eagerly so recording resumes on any
     * process start (service restart, boot), not only when UI injects it.
     */
    fun bind(recordingEnabled: StateFlow<Boolean>) {
        synchronized(this) {
            if (bound) return
            bound = true
        }
        scope.launch {
            combine(permissionManager.currentMode, recordingEnabled) { mode, enabled ->
                mode == PrivilegeMode.BASIC && enabled
            }
                .distinctUntilChanged()
                .collectLatest { active ->
                    if (active) {
                        Log.i(TAG, "BASIC battery recording started")
                        try {
                            recordLoop()
                        } finally {
                            closeWriter()
                        }
                    }
                }
        }
    }

    /**
     * Delete every app-written segment (BASIC "clear history"; the daemon
     * owns this in privileged modes). Returns the number of files removed.
     */
    suspend fun clearLocalHistory(): Int = withContext(Dispatchers.IO) {
        writerLock.withLock {
            writer?.close()
            writer = null
            var removed = 0
            for (dir in listOf(BatteryCalibration.CHARGE_DIR, BatteryCalibration.DISCHARGE_DIR)) {
                File(root, dir).listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".csv") && file.delete()) removed++
                }
            }
            removed
        }
    }

    private suspend fun recordLoop() {
        while (currentCoroutineContext().isActive) {
            val row = sample()
            if (row != null) {
                writerLock.withLock {
                    try {
                        val w = writer ?: BatteryCsvSegmentWriter(root).also { writer = it }
                        w.write(row)
                    } catch (e: Exception) {
                        Log.w(TAG, "write failed", e)
                        writer?.close()
                        writer = null
                    }
                }
            }
            delay(SAMPLE_INTERVAL_MS)
        }
    }

    private suspend fun closeWriter() {
        withContext(NonCancellable) {
            writerLock.withLock {
                writer?.close()
                writer = null
            }
        }
    }

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun sample(): BatteryCsvSegmentWriter.Row? {
        val intent: Intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return null

        // Same narrowing as the daemon's Status::from_android_status: only
        // charging / discharging rows are archived.
        val isCharging = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING -> false
            else -> return null
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return null
        val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val currentRaw = batteryManager
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.let { BatteryFrameworkMath.supportedOrNull(it) }
            ?: intent.getIntExtra("current_now", 0).takeIf { it != 0 }
            ?: return null

        return BatteryCsvSegmentWriter.Row(
            timestampMs = System.currentTimeMillis(),
            isCharging = isCharging,
            packageName = foregroundAppDataSource.pollForeground().orEmpty(),
            // UsageStats is per-user: whatever it reports belongs to the
            // user this process runs as (uid / PER_USER_RANGE).
            userId = Process.myUid() / PER_USER_RANGE,
            capacity = level * 100 / scale,
            screenOn = foregroundAppDataSource.isScreenInteractive(),
            tempX10 = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0),
            voltageUv = voltageMv.toLong() * 1000L,
            currentRaw = currentRaw.toLong(),
        )
    }

    companion object {
        private const val TAG = "OM-AppBatteryRecorder"

        /** App-owned archive root, separate from the daemon's `battery`. */
        const val ROOT_DIR = "battery_app"

        /** Matches the daemon's `battery::INTERVAL_MS`. */
        const val SAMPLE_INTERVAL_MS = 5_000L

        /** `UserHandle.PER_USER_RANGE` (hidden). */
        private const val PER_USER_RANGE = 100_000
    }
}
