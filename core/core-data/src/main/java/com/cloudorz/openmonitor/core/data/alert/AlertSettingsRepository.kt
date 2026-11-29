package com.cloudorz.openmonitor.core.data.alert

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists [AlertConfig] in its own SharedPreferences file (the app keeps
 * settings in SharedPreferences, not DataStore). The settings screen and
 * FloatMonitorService share this singleton in the same process, so writes
 * are visible to the evaluator on its next tick.
 */
@Singleton
class AlertSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _config by lazy { MutableStateFlow(read(prefs)) }
    val config: StateFlow<AlertConfig> get() = _config.asStateFlow()

    /** Applies [transform] to the current config, persists and publishes the result. */
    @Synchronized
    fun update(transform: (AlertConfig) -> AlertConfig) {
        val next = sanitize(transform(_config.value))
        if (next == _config.value) return
        write(prefs, next)
        _config.value = next
    }

    fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    fun setRuleEnabled(type: AlertRuleType, enabled: Boolean) = update { c ->
        c.copy(rules = c.rules + (type to c.rule(type).copy(enabled = enabled)))
    }

    fun setRuleThreshold(type: AlertRuleType, threshold: Float) = update { c ->
        c.copy(rules = c.rules + (type to c.rule(type).copy(threshold = threshold)))
    }

    private fun sanitize(c: AlertConfig): AlertConfig = c.copy(
        rules = AlertRuleType.entries.associateWith { t ->
            val r = c.rule(t)
            r.copy(threshold = t.clampThreshold(r.threshold))
        },
        cooldownMinutes = c.cooldownMinutes.coerceIn(
            AlertConfig.MIN_COOLDOWN_MINUTES,
            AlertConfig.MAX_COOLDOWN_MINUTES,
        ),
    )

    private fun read(p: SharedPreferences): AlertConfig = sanitize(
        AlertConfig(
            enabled = p.getBoolean(KEY_ENABLED, false),
            rules = AlertRuleType.entries.associateWith { t ->
                AlertRule(
                    enabled = p.getBoolean(ruleEnabledKey(t), t.defaultEnabled),
                    threshold = p.getFloat(ruleThresholdKey(t), t.defaultThreshold),
                )
            },
            batteryLowOnlyWhileGaming = p.getBoolean(KEY_BATTERY_LOW_GAMING_ONLY, true),
            cooldownMinutes = p.getInt(KEY_COOLDOWN_MIN, AlertConfig.DEFAULT_COOLDOWN_MINUTES),
            overlayFlash = p.getBoolean(KEY_OVERLAY_FLASH, false),
        ),
    )

    private fun write(p: SharedPreferences, c: AlertConfig) {
        p.edit {
            putBoolean(KEY_ENABLED, c.enabled)
            for (t in AlertRuleType.entries) {
                val r = c.rule(t)
                putBoolean(ruleEnabledKey(t), r.enabled)
                putFloat(ruleThresholdKey(t), r.threshold)
            }
            putBoolean(KEY_BATTERY_LOW_GAMING_ONLY, c.batteryLowOnlyWhileGaming)
            putInt(KEY_COOLDOWN_MIN, c.cooldownMinutes)
            putBoolean(KEY_OVERLAY_FLASH, c.overlayFlash)
        }
    }

    private companion object {
        const val PREFS_NAME = "alert_settings"
        const val KEY_ENABLED = "enabled"
        const val KEY_BATTERY_LOW_GAMING_ONLY = "battery_low_gaming_only"
        const val KEY_COOLDOWN_MIN = "cooldown_min"
        const val KEY_OVERLAY_FLASH = "overlay_flash"

        // Keyed by enum name: renaming an entry resets that rule to defaults.
        fun ruleEnabledKey(t: AlertRuleType) = "rule_${t.name.lowercase()}_enabled"
        fun ruleThresholdKey(t: AlertRuleType) = "rule_${t.name.lowercase()}_threshold"
    }
}
