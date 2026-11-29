package com.cloudorz.openmonitor.feature.battery

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.cloudorz.openmonitor.core.data.battery.BatteryCalibration
import com.cloudorz.openmonitor.core.ui.component.UsageAccess
import com.cloudorz.openmonitor.core.ui.component.UsageAccessBanner
import com.cloudorz.openmonitor.core.ui.hapticClick
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.ui.R

@Composable
fun BatteryScreen(
    viewModel: BatteryViewModel = hiltViewModel(),
    onProvideTopBarActions: (@Composable () -> Unit) -> Unit = {},
    onFullscreenHistory: (() -> Unit)? = null,
) {
    val battery by viewModel.batteryStatus.collectAsStateWithLifecycle()
    val chartData by viewModel.chartData.collectAsStateWithLifecycle()
    val appUsageList by viewModel.appUsageList.collectAsStateWithLifecycle()
    val estimation by viewModel.estimation.collectAsStateWithLifecycle()
    val totalEnergyWh by viewModel.dischargedEnergyWh.collectAsStateWithLifecycle()
    val sparkline by viewModel.currentSparkline.collectAsStateWithLifecycle()
    val selectedRange by viewModel.timeRange.collectAsStateWithLifecycle()
    val calibration by viewModel.calibrationState.collectAsStateWithLifecycle()
    val recordingEnabled by viewModel.recordingEnabled.collectAsStateWithLifecycle()
    val isBasicMode by viewModel.isBasicMode.collectAsStateWithLifecycle()
    val powerRails by viewModel.powerRails.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Usage access can be revoked any time; re-check whenever we come back
    // from Settings.
    var usageAccessGranted by remember { mutableStateOf(UsageAccess.isGranted(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        usageAccessGranted = UsageAccess.isGranted(context)
    }
    val view = LocalView.current

    var showCalibrationDialog by rememberSaveable { mutableStateOf(false) }
    var showClearHistoryDialog by rememberSaveable { mutableStateOf(false) }
    var showStopRecordingDialog by rememberSaveable { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }

    // Top bar actions: calibrate + share/export + overflow (record toggle,
    // clear history). The primary-but-infrequent settings live in the
    // overflow so the page body can be all data.
    val actions: @Composable () -> Unit = {
        IconButton(onClick = {
            view.hapticClick()
            showCalibrationDialog = true
        }) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = stringResource(R.string.battery_calibration_title),
            )
        }
        IconButton(onClick = {
            view.hapticClick()
            viewModel.prepareExportUri(
                onReady = { uri -> launchShareIntent(context, uri, "text/csv") },
                onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
            )
        }) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = stringResource(R.string.battery_export_csv),
            )
        }
        Box {
            IconButton(onClick = {
                view.hapticClick()
                showMoreMenu = true
            }) {
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.battery_more_options),
                )
            }
            DropdownMenu(
                expanded = showMoreMenu,
                onDismissRequest = { showMoreMenu = false },
            ) {
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.FiberManualRecord,
                            contentDescription = null,
                            tint = if (recordingEnabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    trailingIcon = if (recordingEnabled) {
                        { Icon(Icons.Filled.Check, contentDescription = null) }
                    } else null,
                    text = { Text(stringResource(R.string.battery_recording_enabled)) },
                    onClick = {
                        showMoreMenu = false
                        if (recordingEnabled) {
                            showStopRecordingDialog = true
                        } else {
                            viewModel.setRecordingEnabled(true)
                        }
                    },
                )
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.DeleteSweep,
                            contentDescription = null,
                        )
                    },
                    text = { Text(stringResource(R.string.battery_clear_history)) },
                    onClick = {
                        showMoreMenu = false
                        showClearHistoryDialog = true
                    },
                )
            }
        }
    }
    LaunchedEffect(Unit) { onProvideTopBarActions(actions) }
    DisposableEffect(Unit) { onDispose { onProvideTopBarActions {} } }

    if (showCalibrationDialog) {
        CalibrationDialog(
            state = calibration,
            onPresetSelected = { value ->
                viewModel.applyCalibration(value)
                showCalibrationDialog = false
            },
            onReDetect = {
                viewModel.resetCalibration()
                showCalibrationDialog = false
            },
            onDismiss = { showCalibrationDialog = false },
        )
    }

    if (showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearHistoryDialog = false },
            title = { Text(stringResource(R.string.battery_clear_history_title)) },
            text = { Text(stringResource(R.string.battery_clear_history_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearHistory()
                    showClearHistoryDialog = false
                }) { Text(stringResource(R.string.battery_clear_history_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryDialog = false }) {
                    Text(stringResource(R.string.battery_calibration_action_cancel))
                }
            },
        )
    }

    if (showStopRecordingDialog) {
        AlertDialog(
            onDismissRequest = { showStopRecordingDialog = false },
            title = { Text(stringResource(R.string.battery_stop_recording_title)) },
            text = { Text(stringResource(R.string.battery_stop_recording_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setRecordingEnabled(false)
                    showStopRecordingDialog = false
                }) { Text(stringResource(R.string.battery_stop_recording_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showStopRecordingDialog = false }) {
                    Text(stringResource(R.string.battery_calibration_action_cancel))
                }
            },
        )
    }

    // Icons come from AppInfoResolver LRU via entry.iconBitmap; rebuild on list change
    // so stale entries from previous time ranges don't pin the shared cache.
    val appIcons = remember(appUsageList) {
        appUsageList.mapNotNull { e -> e.iconBitmap?.let { e.packageName to it } }.toMap()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Onboarding prompt: visible when recording is off, or on but the
        // chart has no data yet. Auto-hides once samples accumulate so it
        // doesn't bother returning users.
        if (!recordingEnabled || chartData.isEmpty()) {
            item {
                BatteryRecordingPromptCard(
                    recordingEnabled = recordingEnabled,
                    onToggle = {
                        view.hapticClick()
                        if (recordingEnabled) {
                            showStopRecordingDialog = true
                        } else {
                            viewModel.setRecordingEnabled(true)
                        }
                    },
                )
            }
        }

        // BASIC mode attributes battery use to apps via UsageStats; without
        // usage access the per-app list stays empty.
        if (isBasicMode && !usageAccessGranted) {
            item {
                UsageAccessBanner()
            }
        }

        // Hero: live status (capacity, charge state, real-time current)
        item {
            BatteryStatusCard(
                battery = battery,
                estimation = estimation,
                sparklineData = sparkline,
            )
        }

        // ODPM breakdown (API 35+, no root needed); hidden when the device
        // has no power monitors.
        if (powerRails.isNotEmpty()) {
            item {
                PowerRailsCard(rails = powerRails)
            }
        }

        // History chart + its stats footer, one card. Always shown — the
        // chart's own empty state explains the "turn on Recording first"
        // path when there's nothing to plot, so the user keeps a stable
        // section layout regardless of recording state.
        item {
            BatteryHistoryChart(
                points = chartData,
                battery = battery,
                estimation = estimation,
                selectedRange = selectedRange,
                appIcons = appIcons,
                onRangeSelected = { viewModel.setTimeRange(it) },
                onFullscreen = onFullscreenHistory,
                recordingEnabled = recordingEnabled,
                totalEnergyWh = totalEnergyWh,
            )
        }

        // Per-app breakdown stays visible even with recording off so the
        // user has a "where did that section go?" answer; the empty state
        // string flips to the recording-off prompt in that case.
        item {
            AppUsageList(
                entries = appUsageList,
                recordingEnabled = recordingEnabled,
            )
        }

        item {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CalibrationDialog(
    state: BatteryCalibration.Snapshot,
    onPresetSelected: (Long) -> Unit,
    onReDetect: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.battery_calibration_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(
                        R.string.battery_calibration_current_value,
                        state.value.toString(),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (!state.isDetected) {
                    Text(
                        text = stringResource(R.string.battery_calibration_pending),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(R.string.battery_calibration_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.battery_calibration_preset_linux)) },
                    modifier = Modifier.clickable { onPresetSelected(1L) },
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.battery_calibration_preset_oem_ma)) },
                    modifier = Modifier.clickable { onPresetSelected(-1_000L) },
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.battery_calibration_preset_oem_mv_ma)) },
                    modifier = Modifier.clickable { onPresetSelected(-1_000_000L) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onReDetect) {
                Text(stringResource(R.string.battery_calibration_action_redetect))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.battery_calibration_action_cancel))
            }
        },
    )
}

@Composable
private fun BatteryRecordingPromptCard(
    recordingEnabled: Boolean,
    onToggle: () -> Unit,
) {
    val descriptionRes = if (recordingEnabled) {
        R.string.battery_recording_prompt_waiting
    } else {
        R.string.battery_recording_prompt_off
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.FiberManualRecord,
                contentDescription = null,
                tint = if (recordingEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSecondaryContainer
                },
            )
            Column(
                modifier = Modifier
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.battery_recording_enabled),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = stringResource(descriptionRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Switch(
                checked = recordingEnabled,
                onCheckedChange = { onToggle() },
            )
        }
    }
}

private fun launchShareIntent(context: Context, uri: Uri, mimeType: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, null))
}
