package com.cloudorz.openmonitor.core.data

import android.content.Context
import androidx.core.content.edit
import com.cloudorz.openmonitor.core.common.CollectionInterval
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for the user-selected snapshot collection interval.
 *
 * Owns persistence (shared with the rest of the settings file) and a live
 * [StateFlow] so that [DaemonClient][com.cloudorz.openmonitor.core.data.ipc.DaemonClient],
 * [BasicModeSnapshotSource][com.cloudorz.openmonitor.core.data.datasource.BasicModeSnapshotSource]
 * and the floating-window service can react to a change without a process
 * restart. Read sites that don't need reactivity can call [intervalMs.value]
 * each tick.
 */
@Singleton
class RefreshIntervalProvider @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private val _intervalMs = MutableStateFlow(currentMs())
    val intervalMs: StateFlow<Long> = _intervalMs.asStateFlow()

    val ordinal: Int
        get() = prefs.getInt(KEY, CollectionInterval.DEFAULT.ordinal)

    fun setOrdinal(newOrdinal: Int) {
        val clamped = newOrdinal.coerceIn(0, CollectionInterval.entries.size - 1)
        prefs.edit { putInt(KEY, clamped) }
        _intervalMs.value = CollectionInterval.fromOrdinal(clamped).ms
    }

    private fun currentMs(): Long = CollectionInterval.fromOrdinal(ordinal).ms

    companion object {
        // Same SharedPreferences file used by ThemeSettingsRepositoryImpl — one
        // file keeps every user preference grouped, easy to back up / wipe.
        private const val PREFS_FILE = "monitor_settings"
        private const val KEY = "collection_interval"
    }
}
