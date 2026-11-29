package com.cloudorz.openmonitor.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.cloudorz.openmonitor.core.common.logging.Log
import android.widget.RemoteViews
import com.cloudorz.openmonitor.MainActivity
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.data.datasource.AggregatedMonitorDataSource
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.roundToInt

class MonitorWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        refreshAsync(context, appWidgetManager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, MonitorWidgetProvider::class.java)
            )
            refreshAsync(context, manager, ids)
        }
    }

    /**
     * Pulls one snapshot from the daemon-backed [AggregatedMonitorDataSource]
     * (the app can't read /proc/stat or most thermal zones itself on API 26+)
     * and /proc/meminfo as a memory fallback. onUpdate/onReceive run on the
     * main thread, so hop to a background thread via goAsync() and finish()
     * the broadcast when done.
     */
    private fun refreshAsync(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val snapshot = try {
                    val dataSource = EntryPointAccessors.fromApplication(
                        appContext,
                        WidgetEntryPoint::class.java,
                    ).aggregatedMonitorDataSource()
                    // Stay well inside the goAsync() budget (~10 s).
                    runBlocking { withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) { dataSource.collectSnapshot() } }
                } catch (e: Exception) {
                    Log.d(TAG, "widget snapshot failed", e)
                    null
                }
                for (appWidgetId in appWidgetIds) {
                    updateWidget(appContext, appWidgetManager, appWidgetId, snapshot)
                }
            } catch (e: Exception) {
                Log.d(TAG, "widget refresh failed", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WidgetEntryPoint {
        fun aggregatedMonitorDataSource(): AggregatedMonitorDataSource
    }

    companion object {
        private const val TAG = "OM-MonitorWidgetProvider"
        private const val SNAPSHOT_TIMEOUT_MS = 3_000L

        /** Sent as an explicit-component broadcast (FloatMonitorService pushes it
         *  periodically while it runs and widgets exist). */
        const val ACTION_REFRESH = "com.cloudorz.openmonitor.WIDGET_REFRESH"

        fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            snapshot: MonitorSnapshot?,
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_monitor)

            // CPU load / temperature come from the daemon; "--" when it isn't running.
            val cpuLoad = snapshot?.cpuLoadPercent?.roundToInt()?.coerceIn(0, 100)
            views.setTextViewText(
                R.id.widget_cpu_value,
                if (cpuLoad != null) "${cpuLoad}%" else "--%"
            )

            val temp = snapshot?.cpuTempCelsius?.roundToInt()
            views.setTextViewText(
                R.id.widget_temp_value,
                if (temp != null) "${temp}°C" else "--°C"
            )

            // Memory: daemon value if present, else /proc/meminfo (readable by apps).
            val used = snapshot?.memUsedMb
            val total = snapshot?.memTotalMb
            val memPercent = if (used != null && total != null && total > 0) {
                (used.toLong() * 100 / total).toInt().coerceIn(0, 100)
            } else {
                readMemoryUsagePercent()
            }
            views.setTextViewText(
                R.id.widget_mem_value,
                if (memPercent >= 0) "${memPercent}%" else "--%"
            )

            // Click to open app
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                context, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_cpu_value, pendingIntent)
            views.setOnClickPendingIntent(R.id.widget_temp_value, pendingIntent)
            views.setOnClickPendingIntent(R.id.widget_mem_value, pendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        private fun readMemoryUsagePercent(): Int {
            return try {
                val lines = File("/proc/meminfo").readLines()
                val map = mutableMapOf<String, Long>()
                for (line in lines) {
                    val parts = line.split(":")
                    if (parts.size == 2) {
                        val key = parts[0].trim()
                        val value = parts[1].trim().split("\\s+".toRegex())[0].toLongOrNull() ?: 0L
                        map[key] = value
                    }
                }
                val total = map["MemTotal"] ?: return -1
                val available = map["MemAvailable"] ?: return -1
                if (total > 0) ((total - available) * 100 / total).toInt().coerceIn(0, 100) else -1
            } catch (e: Exception) {
                Log.d(TAG, "readMemoryUsagePercent failed", e)
                -1
            }
        }
    }
}
