package com.cloudorz.openmonitor.feature.floatmonitor

import android.annotation.SuppressLint
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPreset
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresets
import com.cloudorz.openmonitor.core.ui.hapticClick

/**
 * Preset list (apply / save current / delete) plus per-app auto-switch rules.
 * Rendered as one item of the float settings LazyColumn, so it lays out with
 * plain Columns — the app picker's long list lives in a dialog window.
 */
@Composable
fun FloatPresetsSection(
    snackbarHostState: SnackbarHostState,
    canShowOverlay: Boolean,
    modifier: Modifier = Modifier,
    viewModel: FloatPresetViewModel = hiltViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val appRules by viewModel.appRules.collectAsStateWithLifecycle()
    val usageAccessMissing by viewModel.usageAccessMissing.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.refreshUsageAccess()
        }
    }

    // context.getString is required here — stringResource() is not available inside LaunchedEffect
    @SuppressLint("LocalContextGetResourceValueCall")
    LaunchedEffect(Unit) {
        viewModel.messages.collect { msgRes ->
            snackbarHostState.showSnackbar(context.getString(msgRes))
        }
    }

    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var showDefaultDialog by rememberSaveable { mutableStateOf(false) }
    var showAppPicker by rememberSaveable { mutableStateOf(false) }
    // Package whose preset is being chosen (new rule or edit), with its label.
    var presetPickFor by rememberSaveable { mutableStateOf<String?>(null) }
    var presetPickLabel by rememberSaveable { mutableStateOf("") }

    Column(modifier = modifier.fillMaxWidth()) {
        SectionHeader(
            title = stringResource(R.string.float_presets_title),
            subtitle = stringResource(R.string.float_presets_desc),
        )

        config.allPresets.forEach { preset ->
            PresetRow(
                preset = preset,
                enabled = canShowOverlay,
                onApply = {
                    view.hapticClick()
                    viewModel.applyPreset(preset.id)
                },
                onDelete = {
                    view.hapticClick()
                    viewModel.deletePreset(preset.id)
                },
            )
        }

        TextButton(
            onClick = {
                view.hapticClick()
                showSaveDialog = true
            },
        ) {
            Icon(Icons.Outlined.Save, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.float_preset_save_current))
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
        )

        SectionHeader(title = stringResource(R.string.float_app_rules_title), subtitle = null)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.float_app_rules_auto),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = stringResource(R.string.float_app_rules_auto_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = config.autoSwitchEnabled,
                onCheckedChange = { enabled ->
                    view.hapticClick()
                    viewModel.setAutoSwitchEnabled(enabled)
                },
            )
        }
        if (config.autoSwitchEnabled && usageAccessMissing) {
            Text(
                text = stringResource(R.string.float_app_rules_usage_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        val defaultName = config.preset(config.defaultPresetId)?.let { presetDisplayName(it) }
            ?: stringResource(R.string.float_app_rules_previous)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.hapticClick()
                    showDefaultDialog = true
                }
                .padding(vertical = 8.dp),
        ) {
            Text(
                text = stringResource(R.string.float_app_rules_on_leave),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = defaultName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (appRules.isEmpty()) {
            Text(
                text = stringResource(R.string.float_app_rules_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        appRules.forEach { rule ->
            val presetName = config.preset(rule.presetId)?.let { presetDisplayName(it) }.orEmpty()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        view.hapticClick()
                        presetPickLabel = rule.label
                        presetPickFor = rule.packageName
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = rule.label,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = presetName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(
                    onClick = {
                        view.hapticClick()
                        viewModel.setAppPreset(rule.packageName, null)
                    },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = stringResource(R.string.float_app_rules_remove),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        TextButton(
            onClick = {
                view.hapticClick()
                viewModel.loadInstalledApps()
                showAppPicker = true
            },
        ) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.float_app_rules_add))
        }
    }

    if (showSaveDialog) {
        SavePresetDialog(
            onDismiss = { showSaveDialog = false },
            onSave = { name ->
                showSaveDialog = false
                viewModel.saveCurrent(name)
            },
        )
    }

    if (showDefaultDialog) {
        PresetChoiceDialog(
            title = stringResource(R.string.float_app_rules_on_leave),
            presets = config.allPresets,
            selectedId = config.defaultPresetId,
            noneLabel = stringResource(R.string.float_app_rules_previous),
            onDismiss = { showDefaultDialog = false },
            onSelect = { id ->
                showDefaultDialog = false
                viewModel.setDefaultPreset(id)
            },
        )
    }

    if (showAppPicker) {
        val apps by viewModel.installedApps.collectAsStateWithLifecycle()
        AppPickerDialog(
            apps = apps,
            onDismiss = { showAppPicker = false },
            onPick = { app ->
                showAppPicker = false
                presetPickLabel = app.label
                presetPickFor = app.packageName
            },
        )
    }

    presetPickFor?.let { pkg ->
        PresetChoiceDialog(
            title = stringResource(R.string.float_app_pick_preset, presetPickLabel),
            presets = config.allPresets,
            selectedId = config.appMappings[pkg],
            noneLabel = null,
            onDismiss = { presetPickFor = null },
            onSelect = { id ->
                presetPickFor = null
                viewModel.setAppPreset(pkg, id)
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String, subtitle: String?) {
    Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PresetRow(
    preset: FloatPreset,
    enabled: Boolean,
    onApply: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onApply)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 6.dp),
        ) {
            Text(
                text = presetDisplayName(preset),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = presetMonitorSummary(preset),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (preset.isBuiltIn) {
            Text(
                text = stringResource(R.string.float_preset_builtin),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        } else {
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.float_preset_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun presetDisplayName(preset: FloatPreset): String = when (preset.id) {
    FloatPresets.ID_GAMING -> stringResource(R.string.float_preset_gaming)
    FloatPresets.ID_BENCHMARK -> stringResource(R.string.float_preset_benchmark)
    FloatPresets.ID_STATUS_BAR -> stringResource(R.string.float_preset_status_bar)
    else -> preset.name
}

/** "FPS, Temperature" — the preset's monitors in the settings list order. */
@Composable
private fun presetMonitorSummary(preset: FloatPreset): String {
    val types = FloatMonitorType.entries.filter { it.name in preset.monitors }
    val names = types.map { stringResource(it.displayNameRes) }
    return names.joinToString(", ")
}

@Composable
private fun SavePresetDialog(
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.float_preset_save_current)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(MAX_PRESET_NAME_LENGTH) },
                singleLine = true,
                label = { Text(stringResource(R.string.float_preset_name_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(name) }, enabled = name.isNotBlank()) {
                Text(stringResource(R.string.float_preset_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.float_preset_cancel))
            }
        },
    )
}

/** Single-choice preset list; [noneLabel] adds a leading "no preset" option that selects null. */
@Composable
private fun PresetChoiceDialog(
    title: String,
    presets: List<FloatPreset>,
    selectedId: String?,
    noneLabel: String?,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                if (noneLabel != null) {
                    item(key = "_none") {
                        ChoiceRow(label = noneLabel, selected = selectedId == null) { onSelect(null) }
                    }
                }
                items(items = presets, key = { it.id }) { preset ->
                    ChoiceRow(label = presetDisplayName(preset), selected = preset.id == selectedId) {
                        onSelect(preset.id)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.float_preset_cancel))
            }
        },
    )
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun AppPickerDialog(
    apps: List<PresetAppEntry>?,
    onDismiss: () -> Unit,
    onPick: (PresetAppEntry) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val q = query.trim()
        apps.orEmpty().filter {
            q.isEmpty() || it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.float_app_pick_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.float_app_search_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (apps == null) {
                    Text(
                        text = stringResource(R.string.float_app_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                        items(items = filtered, key = { it.packageName }) { app ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(app) }
                                    .padding(vertical = 8.dp),
                            ) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.float_preset_cancel))
            }
        },
    )
}

private const val MAX_PRESET_NAME_LENGTH = 40
