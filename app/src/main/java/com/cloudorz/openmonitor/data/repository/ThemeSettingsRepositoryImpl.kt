package com.cloudorz.openmonitor.data.repository

import android.app.ActivityManager
import android.content.Context
import androidx.core.content.edit
import com.cloudorz.openmonitor.core.model.battery.BatteryDisplayConfig
import com.cloudorz.openmonitor.core.ui.theme.ColorMode
import com.cloudorz.openmonitor.ui.util.UpdateChannel
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ThemeSettingsRepositoryImpl @Inject constructor(
    @ApplicationContext private val appContext: Context,
) : ThemeSettingsRepository {

    private val prefs = appContext.getSharedPreferences("monitor_settings", Context.MODE_PRIVATE)

    init {
        // Migrate legacy dark_mode to color_mode on first run
        if (!prefs.contains("color_mode") && prefs.contains("dark_mode")) {
            val legacy = prefs.getInt("dark_mode", 0)
            prefs.edit { putInt("color_mode", legacy) }
        }
        BatteryDisplayConfig.dualCellEnabled = prefs.getBoolean("dual_cell_enabled", false)
    }

    override var colorMode: Int
        get() = prefs.getInt("color_mode", ColorMode.SYSTEM.value)
        set(value) = prefs.edit { putInt("color_mode", value) }

    override var keyColor: Int
        get() = prefs.getInt("key_color", 0)
        set(value) = prefs.edit { putInt("key_color", value) }

    override var colorStyle: String
        get() = prefs.getString("color_style", PaletteStyle.TonalSpot.name) ?: PaletteStyle.TonalSpot.name
        set(value) = prefs.edit { putString("color_style", value) }

    override var colorSpec: String
        get() = prefs.getString("color_spec", ColorSpec.SpecVersion.Default.name) ?: ColorSpec.SpecVersion.Default.name
        set(value) = prefs.edit { putString("color_spec", value) }

    override var pageScale: Float
        get() = prefs.getFloat("page_scale", 1.0f)
        set(value) = prefs.edit { putFloat("page_scale", value) }

    override var updateChannel: Int
        get() = prefs.getInt("update_channel", UpdateChannel.STABLE.value)
        set(value) = prefs.edit { putInt("update_channel", value) }

    override var dualCellEnabled: Boolean
        get() = prefs.getBoolean("dual_cell_enabled", false)
        set(value) {
            prefs.edit { putBoolean("dual_cell_enabled", value) }
            BatteryDisplayConfig.dualCellEnabled = value
        }

    override var cpuCalcMode: Int
        get() = prefs.getInt("cpu_calc_mode", 1)
        set(value) = prefs.edit { putInt("cpu_calc_mode", value) }

    override var downloadMirror: Int
        get() = prefs.getInt("download_mirror", 0)
        set(value) = prefs.edit { putInt("download_mirror", value) }

    override var hideFromRecents: Boolean
        get() = prefs.getBoolean("hide_from_recents", false)
        set(value) {
            prefs.edit { putBoolean("hide_from_recents", value) }
            appContext.applyExcludeFromRecents(value)
        }
}

/**
 * Excluding the task from Recents prevents the user from accidentally
 * swiping the app (and its monitors) away. The flag only lives as long as
 * the task, so MainActivity re-applies it on every cold start.
 */
internal fun Context.applyExcludeFromRecents(hide: Boolean) {
    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
    am.appTasks.forEach { task -> runCatching { task.setExcludeFromRecents(hide) } }
}
