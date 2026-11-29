package com.cloudorz.openmonitor.core.common.logging

import android.content.Context
import androidx.core.content.edit

/**
 * Persisted minimum log priority. Survives process death so the next
 * launch still records at the level the user picked. Encoded as 0=V,
 * 1=D, 2=I, 3=W, 4=E — same scale as [AppLogSink.setMinPriority].
 *
 * `MonitorApp.onCreate()` reads this and applies it to both the in-app
 * sink and the daemon (via IPC) on every connect.
 */
object LogLevelPref {
    private const val PREF = "om_log_settings"
    private const val KEY_MIN_PRIORITY = "min_priority"

    fun read(context: Context): Int =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY_MIN_PRIORITY, AppLogSink.DEFAULT_MIN_PRIORITY)
            .coerceIn(0, 4)

    fun write(context: Context, priority: Int) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit {
            putInt(KEY_MIN_PRIORITY, priority.coerceIn(0, 4))
        }
    }
}
