package com.cloudorz.openmonitor.feature.floatmonitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.alert.AlertConfig
import com.cloudorz.openmonitor.core.data.alert.AlertRule
import com.cloudorz.openmonitor.core.data.alert.AlertRuleType
import kotlin.math.roundToInt
import com.cloudorz.openmonitor.core.ui.R as UiR

/**
 * Thermal / battery alert rules. Rules are evaluated by FloatMonitorService
 * only while it runs; see [com.cloudorz.openmonitor.core.data.alert.AlertEvaluator].
 */
@Composable
fun AlertSettingsScreen(
    viewModel: AlertSettingsViewModel = hiltViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val mode by viewModel.currentMode.collectAsStateWithLifecycle()
    val basicMode = mode == PrivilegeMode.BASIC

    // Alerts are delivered as notifications (and optionally an overlay
    // flash); without those permissions they are dropped silently, so
    // surface the gap here. Re-checked on resume, i.e. after returning
    // from system settings.
    val context = LocalContext.current
    var permTick by remember { mutableIntStateOf(0) }
    val notificationsAllowed = remember(permTick) { alertNotificationsAllowed(context) }
    val overlayAllowed = remember(permTick) { Settings.canDrawOverlays(context) }
    LifecycleResumeEffect(Unit, LocalLifecycleOwner.current) {
        permTick++
        onPauseOrDispose { }
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { permTick++ }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            text = stringResource(R.string.alert_settings_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SwitchRow(
            title = stringResource(R.string.alert_settings_enable),
            checked = config.enabled,
            onCheckedChange = { enabled ->
                viewModel.setEnabled(enabled)
                if (enabled && needsNotificationRuntimeRequest(context)) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
        )

        if (config.enabled && !notificationsAllowed) {
            PermissionWarningRow(
                text = stringResource(R.string.alert_perm_notifications_missing),
                action = stringResource(R.string.alert_perm_open_settings),
                onAction = { openNotificationSettings(context) },
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        for (type in AlertRuleType.entries) {
            RuleSection(
                type = type,
                rule = config.rule(type),
                masterEnabled = config.enabled,
                hint = if (type == AlertRuleType.CPU_TEMP && basicMode) {
                    stringResource(R.string.alert_rule_cpu_temp_basic_hint)
                } else {
                    null
                },
                onEnabledChange = { viewModel.setRuleEnabled(type, it) },
                onThresholdChange = { viewModel.setRuleThreshold(type, it) },
            ) {
                if (type == AlertRuleType.BATTERY_LOW) {
                    SwitchRow(
                        title = stringResource(R.string.alert_rule_battery_low_gaming_only),
                        checked = config.batteryLowOnlyWhileGaming,
                        enabled = config.enabled && config.rule(type).enabled,
                        onCheckedChange = viewModel::setBatteryLowOnlyWhileGaming,
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        CooldownSection(
            minutes = config.cooldownMinutes,
            enabled = config.enabled,
            onChange = viewModel::setCooldownMinutes,
        )

        SwitchRow(
            title = stringResource(R.string.alert_overlay_flash_title),
            summary = stringResource(R.string.alert_overlay_flash_desc),
            checked = config.overlayFlash,
            enabled = config.enabled,
            onCheckedChange = { value ->
                viewModel.setOverlayFlash(value)
                if (value && !overlayAllowed) openOverlaySettings(context)
            },
        )

        if (config.enabled && config.overlayFlash && !overlayAllowed) {
            PermissionWarningRow(
                text = stringResource(R.string.alert_perm_overlay_missing),
                action = stringResource(R.string.alert_perm_grant),
                onAction = { openOverlaySettings(context) },
            )
        }
    }
}

@Composable
private fun PermissionWarningRow(
    text: String,
    action: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onAction) {
            Text(text = action)
        }
    }
}

/** App-level notification switch plus, on 13+, the POST_NOTIFICATIONS grant. */
private fun alertNotificationsAllowed(context: Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        !needsNotificationRuntimeRequest(context)

private fun needsNotificationRuntimeRequest(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

private fun openOverlaySettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        "package:${context.packageName}".toUri(),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
        .onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
}

@Composable
private fun RuleSection(
    type: AlertRuleType,
    rule: AlertRule,
    masterEnabled: Boolean,
    hint: String?,
    onEnabledChange: (Boolean) -> Unit,
    onThresholdChange: (Float) -> Unit,
    extra: @Composable () -> Unit,
) {
    // Slider value while dragging (NaN = not dragging); persisted only on
    // release so a drag doesn't write SharedPreferences every frame.
    var dragValue by remember(type) { mutableFloatStateOf(Float.NaN) }
    val shown = if (dragValue.isNaN()) rule.threshold else dragValue

    Column {
        SwitchRow(
            title = stringResource(type.titleRes()),
            summary = stringResource(type.descRes()),
            checked = rule.enabled,
            enabled = masterEnabled,
            onCheckedChange = onEnabledChange,
        )
        if (hint != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (rule.enabled) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Slider(
                    value = shown,
                    onValueChange = { dragValue = it },
                    onValueChangeFinished = {
                        if (!dragValue.isNaN()) onThresholdChange(dragValue)
                        dragValue = Float.NaN
                    },
                    valueRange = type.minThreshold..type.maxThreshold,
                    steps = type.sliderSteps,
                    enabled = masterEnabled,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = thresholdLabel(type, shown),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            extra()
        }
    }
}

@Composable
private fun CooldownSection(
    minutes: Int,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var dragValue by remember { mutableFloatStateOf(Float.NaN) }
    val shown = if (dragValue.isNaN()) minutes.toFloat() else dragValue
    val min = AlertConfig.MIN_COOLDOWN_MINUTES.toFloat()
    val max = AlertConfig.MAX_COOLDOWN_MINUTES.toFloat()
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.alert_cooldown_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.alert_cooldown_value, shown.roundToInt()),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(4.dp))
        Slider(
            value = shown,
            onValueChange = { dragValue = it },
            onValueChangeFinished = {
                if (!dragValue.isNaN()) onChange(dragValue.roundToInt())
                dragValue = Float.NaN
            },
            valueRange = min..max,
            steps = (max - min).toInt() - 1,
            enabled = enabled,
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            if (summary != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun thresholdLabel(type: AlertRuleType, value: Float): String {
    val v = value.roundToInt()
    return when (type) {
        AlertRuleType.BATTERY_TEMP, AlertRuleType.CPU_TEMP ->
            stringResource(R.string.alert_value_celsius, v)
        AlertRuleType.CPU_THROTTLED -> stringResource(R.string.alert_value_cap_below, v)
        AlertRuleType.BATTERY_LOW -> stringResource(R.string.alert_value_at_most_percent, v)
        AlertRuleType.THERMAL_STATUS ->
            stringResource(R.string.alert_value_at_least_level, stringResource(thermalLevelRes(v)))
        AlertRuleType.THERMAL_HEADROOM -> stringResource(R.string.alert_value_percent, v)
    }
}

@StringRes
private fun thermalLevelRes(code: Int): Int = when (code) {
    0 -> UiR.string.basic_thermal_level_none
    1 -> UiR.string.basic_thermal_level_light
    2 -> UiR.string.basic_thermal_level_moderate
    3 -> UiR.string.basic_thermal_level_severe
    4 -> UiR.string.basic_thermal_level_critical
    5 -> UiR.string.basic_thermal_level_emergency
    6 -> UiR.string.basic_thermal_level_shutdown
    else -> UiR.string.basic_thermal_level_unknown
}

@StringRes
private fun AlertRuleType.titleRes(): Int = when (this) {
    AlertRuleType.BATTERY_TEMP -> R.string.alert_rule_battery_temp_title
    AlertRuleType.CPU_TEMP -> R.string.alert_rule_cpu_temp_title
    AlertRuleType.CPU_THROTTLED -> R.string.alert_rule_cpu_throttled_title
    AlertRuleType.BATTERY_LOW -> R.string.alert_rule_battery_low_title
    AlertRuleType.THERMAL_STATUS -> R.string.alert_rule_thermal_status_title
    AlertRuleType.THERMAL_HEADROOM -> R.string.alert_rule_thermal_headroom_title
}

@StringRes
private fun AlertRuleType.descRes(): Int = when (this) {
    AlertRuleType.BATTERY_TEMP -> R.string.alert_rule_battery_temp_desc
    AlertRuleType.CPU_TEMP -> R.string.alert_rule_cpu_temp_desc
    AlertRuleType.CPU_THROTTLED -> R.string.alert_rule_cpu_throttled_desc
    AlertRuleType.BATTERY_LOW -> R.string.alert_rule_battery_low_desc
    AlertRuleType.THERMAL_STATUS -> R.string.alert_rule_thermal_status_desc
    AlertRuleType.THERMAL_HEADROOM -> R.string.alert_rule_thermal_headroom_desc
}
