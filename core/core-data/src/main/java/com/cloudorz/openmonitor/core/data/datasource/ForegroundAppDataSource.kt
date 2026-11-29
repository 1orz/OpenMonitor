package com.cloudorz.openmonitor.core.data.datasource

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ForegroundAppDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val usageStatsManager by lazy {
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    }

    private val powerManager by lazy {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    /**
     * Incremental scan state for [pollForeground]. Guarded by `this` — the
     * poller can be driven from several collectors (overlay, recorder).
     */
    private var lastScanEndMs = 0L
    @Volatile private var lastForeground: String? = null

    fun getForegroundPackage(): String {
        if (!hasUsageStatsPermission()) return ""
        return getForegroundFromUsageStats() ?: ""
    }

    private fun getForegroundFromUsageStats(): String? {
        val endTime = System.currentTimeMillis()
        val beginTime = endTime - 60_000
        return try {
            val usageEvents = usageStatsManager.queryEvents(beginTime, endTime)
            var lastForeground: String? = null
            val event = UsageEvents.Event()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    lastForeground = event.packageName
                }
            }
            lastForeground
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * Cheap incremental variant of [getForegroundPackage]: only scans the
     * events since the previous call (with a small overlap — UsageStats can
     * deliver events a few seconds late), so a 1–2 s poll doesn't re-walk a
     * 60 s window every time. Returns the last known foreground package, or
     * null without usage access.
     */
    @Synchronized
    fun pollForeground(): String? {
        if (!hasUsageStatsPermission()) return null
        val now = System.currentTimeMillis()
        val begin = if (lastScanEndMs == 0L) now - INITIAL_WINDOW_MS else lastScanEndMs - LATE_EVENT_OVERLAP_MS
        try {
            val events = usageStatsManager.queryEvents(begin, now)
            val event = UsageEvents.Event()
            var latestResumeTs = Long.MIN_VALUE
            var latestResumePkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                    event.timeStamp >= latestResumeTs
                ) {
                    latestResumeTs = event.timeStamp
                    latestResumePkg = event.packageName
                }
            }
            if (latestResumePkg != null) lastForeground = latestResumePkg
            lastScanEndMs = now
        } catch (_: SecurityException) {
            return null
        } catch (_: IllegalStateException) {
            // queryEvents throws while the user is locked (direct boot).
            return lastForeground
        }
        return lastForeground
    }

    /** `PowerManager.isInteractive` — the root-free "screen on" signal. */
    fun isScreenInteractive(): Boolean = powerManager?.isInteractive ?: true

    /**
     * Foreground package stream for BASIC mode (no daemon focus tracking).
     * Emits only on change; nothing without usage access.
     */
    fun observeForeground(periodMs: Long = DEFAULT_POLL_MS): Flow<String?> = flow {
        while (currentCoroutineContext().isActive) {
            emit(pollForeground())
            delay(periodMs)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** Screen-interactive stream polled at [periodMs]. */
    fun observeScreenInteractive(periodMs: Long = DEFAULT_POLL_MS): Flow<Boolean> = flow {
        while (currentCoroutineContext().isActive) {
            emit(isScreenInteractive())
            delay(periodMs)
        }
    }.distinctUntilChanged()

    fun hasUsageStatsPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    companion object {
        private const val DEFAULT_POLL_MS = 2_000L
        private const val INITIAL_WINDOW_MS = 60_000L

        /** UsageStats can surface events a few seconds after they happen. */
        private const val LATE_EVENT_OVERLAP_MS = 10_000L
    }
}
