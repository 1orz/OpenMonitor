package com.cloudorz.openmonitor.core.data.floatpreset

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** Everything the preset UI and the float service's auto-switch need, as one immutable value. */
data class FloatPresetConfig(
    val userPresets: List<FloatPreset> = emptyList(),
    /** package name -> preset id. */
    val appMappings: Map<String, String> = emptyMap(),
    val autoSwitchEnabled: Boolean = false,
    /** Preset to fall back to when leaving a mapped app; null = restore the layout from before the switch. */
    val defaultPresetId: String? = null,
) {
    val allPresets: List<FloatPreset> get() = FloatPresets.BUILT_INS + userPresets

    val presetIds: Set<String> get() = allPresets.mapTo(HashSet()) { it.id }

    fun preset(id: String?): FloatPreset? = id?.let { wanted -> allPresets.firstOrNull { it.id == wanted } }
}

/**
 * Auto-switch state that must outlive the float service: the preset the
 * switcher applied and the user's layout from before the first switch
 * (null when none was captured).
 */
data class FloatAutoSwitchState(
    val activePresetId: String,
    val baseline: FloatPreset?,
)

/**
 * Persists floating-overlay presets and per-app mappings, and translates
 * between a [FloatPreset] and the overlay's live settings (the
 * `monitor_settings` keys the float service listens on, plus the window
 * position file FloatWindowManager reads on add).
 *
 * Applying a preset to *running* windows is the float service's job (it must
 * add/remove windows); [writeToSettings] only makes the persisted state match
 * so the service, a sticky restart and the settings screens all agree.
 */
@Singleton
class FloatPresetStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_PRESETS, Context.MODE_PRIVATE)
    private val settingsPrefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
    private val posPrefs = context.getSharedPreferences(PREFS_WINDOW_POS, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(load())
    val config: StateFlow<FloatPresetConfig> = _config.asStateFlow()

    private fun load(): FloatPresetConfig {
        val user = FloatPresets.decodeUserPresets(prefs.getString(KEY_USER_PRESETS, null))
        val ids = FloatPresets.BUILT_INS.mapTo(HashSet()) { it.id } + user.map { it.id }
        return FloatPresetConfig(
            userPresets = user,
            appMappings = FloatPresets.decodeMappings(prefs.getString(KEY_APP_MAPPINGS, null))
                .filterValues { it in ids },
            autoSwitchEnabled = prefs.getBoolean(KEY_AUTO_SWITCH, false),
            defaultPresetId = prefs.getString(KEY_DEFAULT_PRESET, null)?.takeIf { it in ids },
        )
    }

    private fun persist(config: FloatPresetConfig) {
        prefs.edit {
            putString(KEY_USER_PRESETS, FloatPresets.encodeUserPresets(config.userPresets))
            putString(KEY_APP_MAPPINGS, FloatPresets.encodeMappings(config.appMappings))
            putBoolean(KEY_AUTO_SWITCH, config.autoSwitchEnabled)
            if (config.defaultPresetId != null) {
                putString(KEY_DEFAULT_PRESET, config.defaultPresetId)
            } else {
                remove(KEY_DEFAULT_PRESET)
            }
        }
    }

    private inline fun mutate(block: (FloatPresetConfig) -> FloatPresetConfig) {
        // Writes come from the UI thread only; synchronized just keeps
        // read-modify-write + persist atomic should that ever change.
        synchronized(this) {
            _config.update(block)
            persist(_config.value)
        }
    }

    /**
     * Snapshot the current overlay layout as a new user preset named [name].
     * Returns null when no monitor is enabled (an empty preset would just
     * close everything) or the name is blank.
     */
    fun saveCurrentAs(name: String, nowMs: Long = System.currentTimeMillis()): FloatPreset? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        var saved: FloatPreset? = null
        mutate { cfg ->
            val id = FloatPresets.newUserPresetId(cfg.presetIds, nowMs)
            val preset = captureCurrent(id, trimmed)
            if (preset.monitors.isEmpty()) return@mutate cfg
            saved = preset
            cfg.copy(userPresets = cfg.userPresets + preset)
        }
        return saved
    }

    /** Remove a user preset and anything pointing at it. Built-ins can't be deleted. */
    fun deletePreset(id: String) {
        if (id.startsWith(FloatPresets.BUILTIN_PREFIX)) return
        mutate { cfg ->
            cfg.copy(
                userPresets = cfg.userPresets.filterNot { it.id == id },
                appMappings = cfg.appMappings.filterValues { it != id },
                defaultPresetId = cfg.defaultPresetId?.takeIf { it != id },
            )
        }
    }

    /** Map [packageName] to [presetId]; null removes the mapping. */
    fun setAppMapping(packageName: String, presetId: String?) {
        if (packageName.isBlank()) return
        mutate { cfg ->
            val next = if (presetId != null && presetId in cfg.presetIds) {
                cfg.appMappings + (packageName to presetId)
            } else {
                cfg.appMappings - packageName
            }
            cfg.copy(appMappings = next)
        }
    }

    fun setAutoSwitchEnabled(enabled: Boolean) {
        mutate { it.copy(autoSwitchEnabled = enabled) }
    }

    fun setDefaultPresetId(id: String?) {
        mutate { cfg -> cfg.copy(defaultPresetId = id?.takeIf { it in cfg.presetIds }) }
    }

    /**
     * Persist the auto-switch state so a service / process restart while a
     * mapped app is in front neither re-captures the preset as the baseline
     * nor loses the user's real layout.
     */
    fun saveAutoSwitchState(state: FloatAutoSwitchState) {
        prefs.edit {
            putString(KEY_AUTO_ACTIVE_PRESET, state.activePresetId)
            val baseline = state.baseline
            if (baseline != null) {
                putString(KEY_AUTO_BASELINE, FloatPresets.encodePreset(baseline))
            } else {
                remove(KEY_AUTO_BASELINE)
            }
        }
    }

    fun loadAutoSwitchState(): FloatAutoSwitchState? {
        val active = prefs.getString(KEY_AUTO_ACTIVE_PRESET, null)?.takeIf { it.isNotBlank() } ?: return null
        return FloatAutoSwitchState(
            activePresetId = active,
            baseline = FloatPresets.decodePreset(prefs.getString(KEY_AUTO_BASELINE, null)),
        )
    }

    fun clearAutoSwitchState() {
        prefs.edit {
            remove(KEY_AUTO_ACTIVE_PRESET)
            remove(KEY_AUTO_BASELINE)
        }
    }

    /** The current overlay layout as a preset (enabled monitors, alpha, mini placement, window positions). */
    fun captureCurrent(id: String, name: String = ""): FloatPreset {
        val monitors = settingsPrefs.getStringSet(KEY_ENABLED_MONITORS, emptySet()).orEmpty()
        val positions = buildMap {
            for (type in FloatPresets.DRAGGABLE_TYPES) {
                val x = posPrefs.getInt("${type}_x", Int.MIN_VALUE)
                val y = posPrefs.getInt("${type}_y", Int.MIN_VALUE)
                if (x != Int.MIN_VALUE && y != Int.MIN_VALUE) put(type, FloatWindowPosition(x, y))
            }
        }
        return FloatPresets.sanitize(
            FloatPreset(
                id = id,
                name = name,
                monitors = monitors,
                alphaNormal = settingsPrefs.getFloat(KEY_FLOAT_ALPHA_NORMAL, DEFAULT_FLOAT_ALPHA_NORMAL),
                alphaPinned = settingsPrefs.getFloat(KEY_FLOAT_ALPHA_PINNED, DEFAULT_FLOAT_ALPHA_PINNED),
                miniAnchorBottom = settingsPrefs.getInt(KEY_MINI_VERTICAL_ANCHOR, 0) == 1,
                miniYOffsetDp = settingsPrefs.getInt(KEY_MINI_Y_OFFSET_DP, 0),
                positions = positions,
            ),
        )
    }

    /**
     * Persist [preset] as the overlay's settings. The float service's
     * preference listener picks up alpha / mini placement live; window
     * positions take effect on the next add (or are pushed live by the
     * service); the enabled set is what a (re)start restores.
     */
    fun writeToSettings(preset: FloatPreset) {
        val p = FloatPresets.sanitize(preset)
        settingsPrefs.edit {
            putStringSet(KEY_ENABLED_MONITORS, p.monitors)
            p.alphaNormal?.let { putFloat(KEY_FLOAT_ALPHA_NORMAL, it) }
            p.alphaPinned?.let { putFloat(KEY_FLOAT_ALPHA_PINNED, it) }
            p.miniAnchorBottom?.let { putInt(KEY_MINI_VERTICAL_ANCHOR, if (it) 1 else 0) }
            p.miniYOffsetDp?.let { putInt(KEY_MINI_Y_OFFSET_DP, it) }
        }
        if (p.positions.isNotEmpty()) {
            posPrefs.edit {
                p.positions.forEach { (type, pos) ->
                    putInt("${type}_x", pos.x)
                    putInt("${type}_y", pos.y)
                }
            }
        }
    }

    companion object {
        private const val PREFS_PRESETS = "float_presets"
        private const val KEY_USER_PRESETS = "user_presets"
        private const val KEY_APP_MAPPINGS = "app_mappings"
        private const val KEY_AUTO_SWITCH = "auto_switch_enabled"
        private const val KEY_DEFAULT_PRESET = "default_preset_id"
        private const val KEY_AUTO_ACTIVE_PRESET = "auto_switch_active_preset"
        private const val KEY_AUTO_BASELINE = "auto_switch_baseline"

        // Must stay in sync with FloatMonitorService / FloatWindowManager.
        // Duplicated because core-data can't depend on the service module.
        private const val PREFS_SETTINGS = "monitor_settings"
        private const val PREFS_WINDOW_POS = "float_window_pos"
        private const val KEY_ENABLED_MONITORS = "enabled_monitors"
        private const val KEY_FLOAT_ALPHA_NORMAL = "float_alpha_normal"
        private const val KEY_FLOAT_ALPHA_PINNED = "float_alpha_pinned"
        private const val KEY_MINI_VERTICAL_ANCHOR = "mini_vertical_anchor"
        private const val KEY_MINI_Y_OFFSET_DP = "mini_y_offset_dp"
        private const val DEFAULT_FLOAT_ALPHA_NORMAL = 0.83f
        private const val DEFAULT_FLOAT_ALPHA_PINNED = 0.65f
    }
}
