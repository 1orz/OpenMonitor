package com.cloudorz.openmonitor.ui.user

import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import com.cloudorz.openmonitor.ui.CommunityCompactListItem
import com.cloudorz.openmonitor.core.ui.hapticClickable
import com.cloudorz.openmonitor.core.ui.hapticClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Brightness4
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.material.icons.filled.Language
import com.cloudorz.openmonitor.BuildConfig
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.ui.util.DownloadMirror
import com.cloudorz.openmonitor.ui.util.MirrorLatency
import com.cloudorz.openmonitor.ui.util.MirrorProbe
import com.cloudorz.openmonitor.ui.util.UpdateChannel
import com.cloudorz.openmonitor.ui.util.UpdateChecker
import com.cloudorz.openmonitor.ui.util.UpdateInfo
import com.cloudorz.openmonitor.core.common.CollectionInterval
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.model.process.CpuCalcMode
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.RootFrameworkDetector
import com.cloudorz.openmonitor.core.ui.component.SettingsDropdownItem
import com.cloudorz.openmonitor.core.ui.component.SettingsGroup
import com.cloudorz.openmonitor.core.ui.component.SettingsNavigateItem
import com.cloudorz.openmonitor.core.ui.component.SettingsSwitchItem
import androidx.compose.material.icons.filled.BatteryFull
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

@Composable
fun UserScreen(
    permissionManager: PermissionManager,
    onNavigateToLicenses: () -> Unit = {},
    onNavigateToTheme: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
    /** False while this settings page is an off-screen pager neighbour
     *  (beyondViewportPageCount pre-composes it). Gates the daemon refresh
     *  loop and the update-check network call so they don't run unseen. */
    isActive: Boolean = true,
    viewModel: UserViewModel = hiltViewModel(),
) {
    val view = LocalView.current
    val currentMode by permissionManager.currentMode.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()
    var isDetecting by remember { mutableStateOf(false) }
    var shizukuStatus by remember { mutableStateOf(checkShizukuStatus()) }
    val daemonStatus by viewModel.daemonStatus.collectAsStateWithLifecycle()
    val rootFramework by viewModel.rootFramework.collectAsStateWithLifecycle()
    var showModeDropdown by remember { mutableStateOf(false) }

    DisposableEffect(isActive) {
        if (isActive) viewModel.startObserving()
        onDispose { viewModel.stopObserving() }
    }

    // Listen for Shizuku binder changes
    DisposableEffect(Unit) {
        val binderListener = Shizuku.OnBinderReceivedListener {
            shizukuStatus = checkShizukuStatus()
        }
        val deadListener = Shizuku.OnBinderDeadListener {
            shizukuStatus = ShizukuStatus.NOT_RUNNING
        }
        val permListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            shizukuStatus = checkShizukuStatus()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                val oldMode = permissionManager.currentMode.value
                isDetecting = true
                viewModel.switchMode(
                    oldMode, PrivilegeMode.SHIZUKU,
                    applyNewMode = { permissionManager.setMode(PrivilegeMode.SHIZUKU) },
                ) { isDetecting = false }
            }
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderListener)
            Shizuku.addBinderDeadListener(deadListener)
            Shizuku.addRequestPermissionResultListener(permListener)
        } catch (_: Exception) {}

        onDispose {
            try {
                Shizuku.removeBinderReceivedListener(binderListener)
                Shizuku.removeBinderDeadListener(deadListener)
                Shizuku.removeRequestPermissionResultListener(permListener)
            } catch (_: Exception) {}
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        // ── System ──
        val modeNames = PrivilegeMode.entries.map { @Composable { modeDisplayName(it) } }
        val modeLabels = modeNames.map { @Composable { it() } }

        SettingsGroup(
            title = stringResource(R.string.settings_group_software),
            items = buildList {
                // Mode selector
                add {
                    ModeDropdownItem(
                        currentMode = currentMode,
                        isDetecting = isDetecting,
                        rootFramework = rootFramework,
                        onModeSelected = { mode ->
                            if (currentMode == mode || isDetecting) return@ModeDropdownItem
                            val oldMode = currentMode
                            when (mode) {
                                PrivilegeMode.ROOT -> {
                                    isDetecting = true
                                    coroutineScope.launch {
                                        val detected = permissionManager.detectBestMode()
                                        if (detected == PrivilegeMode.ROOT) {
                                            viewModel.switchMode(
                                                oldMode, PrivilegeMode.ROOT,
                                                applyNewMode = { permissionManager.setMode(PrivilegeMode.ROOT) },
                                            ) { isDetecting = false }
                                        } else {
                                            isDetecting = false
                                        }
                                    }
                                }
                                PrivilegeMode.SHIZUKU -> {
                                    when (shizukuStatus) {
                                        ShizukuStatus.GRANTED -> {
                                            isDetecting = true
                                            viewModel.switchMode(
                                                oldMode, PrivilegeMode.SHIZUKU,
                                                applyNewMode = { permissionManager.setMode(PrivilegeMode.SHIZUKU) },
                                            ) { isDetecting = false }
                                        }
                                        ShizukuStatus.NOT_GRANTED -> {
                                            try { Shizuku.requestPermission(1001) } catch (_: Exception) {}
                                        }
                                        ShizukuStatus.NOT_RUNNING -> { }
                                    }
                                }
                                PrivilegeMode.ADB -> {
                                    isDetecting = true
                                    viewModel.switchMode(
                                        oldMode, PrivilegeMode.ADB,
                                        applyNewMode = { permissionManager.setMode(PrivilegeMode.ADB) },
                                    ) { isDetecting = false }
                                }
                                PrivilegeMode.BASIC -> {
                                    isDetecting = true
                                    viewModel.switchMode(
                                        oldMode, PrivilegeMode.BASIC,
                                        applyNewMode = { permissionManager.setMode(PrivilegeMode.BASIC) },
                                    ) { isDetecting = false }
                                }
                            }
                        },
                    )
                }
                if (currentMode != PrivilegeMode.BASIC) {
                    add {
                        DaemonStatusItem(
                            status = daemonStatus,
                            currentMode = currentMode,
                            rootFramework = rootFramework,
                            canRestart = currentMode != PrivilegeMode.ADB,
                            onCheck = { viewModel.checkDaemon() },
                            onRestart = { viewModel.restartDaemon() },
                        )
                    }
                }
                add {
                    SettingsNavigateItem(
                        title = stringResource(R.string.settings_theme),
                        summary = stringResource(R.string.settings_theme_summary),
                        icon = Icons.Filled.Palette,
                        onClick = { onNavigateToTheme() },
                    )
                }
                add { LanguageItem() }
                val dualCellEnabled by viewModel.dualCellEnabled.collectAsStateWithLifecycle()
                add {
                    SettingsSwitchItem(
                        title = stringResource(R.string.settings_dual_cell),
                        icon = Icons.Filled.BatteryFull,
                        checked = dualCellEnabled,
                        onCheckedChange = { viewModel.setDualCellEnabled(it) },
                    )
                }
                val cpuCalcMode by viewModel.cpuCalcMode.collectAsStateWithLifecycle()
                val cpuCalcOrder = remember {
                    listOf(CpuCalcMode.TOP_STYLE, CpuCalcMode.NORMALIZED)
                }
                val cpuCalcLabels = listOf(
                    stringResource(R.string.settings_cpu_calc_top_style),
                    stringResource(R.string.settings_cpu_calc_normalized),
                )
                val cpuCalcDescriptions = listOf(
                    stringResource(R.string.settings_cpu_calc_top_style_desc),
                    stringResource(R.string.settings_cpu_calc_normalized_desc),
                )
                add {
                    SettingsDropdownItem(
                        title = stringResource(R.string.settings_cpu_calc_mode),
                        icon = Icons.Filled.Speed,
                        items = cpuCalcLabels,
                        selectedIndex = cpuCalcOrder.indexOf(cpuCalcMode).coerceAtLeast(0),
                        onItemSelected = { index ->
                            viewModel.setCpuCalcMode(cpuCalcOrder[index])
                        },
                        itemDescriptions = cpuCalcDescriptions,
                    )
                }
                val collectionIntervalOrdinal by viewModel.collectionIntervalOrdinal.collectAsStateWithLifecycle()
                add {
                    // Sole sampling-rate control: on → 500 ms (FAST),
                    // off → 1000 ms (MEDIUM).
                    SettingsSwitchItem(
                        title = stringResource(R.string.settings_high_sampling_rate),
                        icon = Icons.Filled.Speed,
                        checked = collectionIntervalOrdinal == CollectionInterval.FAST.ordinal,
                        onCheckedChange = { viewModel.setHighSampling(it) },
                    )
                }
                val hideFromRecents by viewModel.hideFromRecents.collectAsStateWithLifecycle()
                add {
                    SettingsSwitchItem(
                        title = stringResource(R.string.settings_hide_from_recents),
                        summary = stringResource(R.string.settings_hide_from_recents_summary),
                        icon = Icons.Filled.VisibilityOff,
                        checked = hideFromRecents,
                        onCheckedChange = { viewModel.setHideFromRecents(it) },
                    )
                }
            },
        )

        // ADB mode: silent background polling until daemon connects
        if (currentMode != PrivilegeMode.BASIC) {
            DisposableEffect(currentMode) {
                if (currentMode == PrivilegeMode.ADB) {
                    viewModel.startAdbWatcher()
                }
                onDispose { viewModel.stopAdbWatcher() }
            }
        }

        if (currentMode == PrivilegeMode.ADB && !daemonStatus.connected) {
            AdbSetupCard(
                adbCommand = viewModel.adbLaunchCommand(),
                onCheck = { viewModel.checkDaemon() },
            )
        }

        // ── About ──
        // null = still checking, non-null = result
        val updateContext = LocalContext.current
        val updateChannel by viewModel.updateChannel.collectAsStateWithLifecycle()
        var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
        var showUpdateDialog by remember { mutableStateOf(false) }
        var manualCheckTick by remember { mutableIntStateOf(0) }
        val downloadMirror by viewModel.downloadMirror.collectAsStateWithLifecycle()
        LaunchedEffect(isActive, updateChannel, downloadMirror, manualCheckTick) {
            // Don't fire the network update-check while this page is an
            // off-screen pager neighbour; wait until it's actually shown.
            if (!isActive) return@LaunchedEffect
            updateInfo = null
            updateInfo = UpdateChecker.check(updateContext, updateChannel, downloadMirror)
        }

        updateInfo?.takeIf { showUpdateDialog && (it.hasUpdate || it.isDowngrade) }?.let { info ->
            UpdateDialog(
                info = info,
                mirror = downloadMirror,
                onDismiss = { showUpdateDialog = false },
            )
        }

        val channelOrder = remember { listOf(UpdateChannel.STABLE, UpdateChannel.BETA, UpdateChannel.ALPHA) }
        val channelLabels = listOf(
            stringResource(R.string.settings_update_channel_stable),
            stringResource(R.string.settings_update_channel_beta),
            stringResource(R.string.settings_update_channel_alpha),
        )

        val mirrorOrder = remember {
            listOf(
                DownloadMirror.OFFICIAL,
                DownloadMirror.GHFAST,
                DownloadMirror.GHPROXY_NET,
            )
        }
        val mirrorLabels = listOf(
            stringResource(R.string.settings_download_mirror_official),
            "ghfast.top",
            "ghproxy.net",
        )
        val mirrorBaseDescriptions = listOf(
            stringResource(R.string.settings_download_mirror_official_desc),
            stringResource(R.string.settings_download_mirror_ghfast_desc),
            stringResource(R.string.settings_download_mirror_ghproxy_net_desc),
        )
        val probingText = stringResource(R.string.settings_download_mirror_probing)
        val unreachableText = stringResource(R.string.settings_download_mirror_unreachable)
        val mirrorLatencies = remember { mutableStateMapOf<DownloadMirror, MirrorLatency>() }
        LaunchedEffect(Unit) {
            mirrorOrder.forEach { mirrorLatencies[it] = MirrorLatency.Probing }
            mirrorOrder.forEach { mirror ->
                launch { mirrorLatencies[mirror] = MirrorProbe.probe(mirror) }
            }
        }
        val mirrorDescriptions = mirrorOrder.mapIndexed { index, mirror ->
            val base = mirrorBaseDescriptions[index]
            val tag = when (val latency = mirrorLatencies[mirror]) {
                is MirrorLatency.Ok -> "${latency.ms} ms"
                MirrorLatency.Failed -> unreachableText
                MirrorLatency.Probing, null -> probingText
            }
            "$base · $tag"
        }

        SettingsGroup(
            title = stringResource(R.string.settings_group_software_update),
            items = buildList {
                add {
                    SettingsDropdownItem(
                        title = stringResource(R.string.settings_download_mirror),
                        icon = Icons.Filled.CloudDownload,
                        items = mirrorLabels,
                        selectedIndex = mirrorOrder.indexOf(downloadMirror).coerceAtLeast(0),
                        onItemSelected = { index ->
                            viewModel.setDownloadMirror(mirrorOrder[index])
                        },
                        itemDescriptions = mirrorDescriptions,
                    )
                }
                add {
                    SettingsDropdownItem(
                        title = stringResource(R.string.settings_update_channel),
                        icon = Icons.Filled.Refresh,
                        items = channelLabels,
                        selectedIndex = channelOrder.indexOf(updateChannel).coerceAtLeast(0),
                        onItemSelected = { index ->
                            viewModel.setUpdateChannel(channelOrder[index])
                        },
                    )
                }
                // Version + update status
                add {
                    val info = updateInfo
                    val isChecking = info == null
                    val hasUpdate = info?.hasUpdate == true
                    val isDowngrade = info?.isDowngrade == true
                    val isError = info?.isError == true
                    val actionable = hasUpdate || isDowngrade

                    ListItem(
                        modifier = Modifier.hapticClickable(onClick = {
                            if (actionable) {
                                showUpdateDialog = true
                            }
                        }),
                        colors = ListItemDefaults.colors(
                            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
                        ),
                        headlineContent = {
                            Text(stringResource(R.string.settings_version_current, BuildConfig.VERSION_NAME))
                        },
                        supportingContent = {
                            Text(
                                text = when {
                                    isChecking -> stringResource(R.string.settings_detecting)
                                    isError -> stringResource(R.string.settings_check_failed)
                                    hasUpdate -> stringResource(R.string.settings_version_latest, info.versionName)
                                    isDowngrade -> stringResource(R.string.settings_version_switch, info.versionName)
                                    else -> stringResource(R.string.settings_up_to_date)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = when {
                                    isChecking -> MaterialTheme.colorScheme.outline
                                    isError -> MaterialTheme.colorScheme.error
                                    actionable -> MaterialTheme.colorScheme.primary
                                    else -> Color(0xFF4CAF50)
                                },
                            )
                        },
                        leadingContent = {
                            Icon(Icons.Filled.SystemUpdate, contentDescription = null)
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isChecking) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    IconButton(onClick = {
                                        UpdateChecker.clearCache(updateContext)
                                        manualCheckTick++
                                    }) {
                                        Icon(
                                            Icons.Filled.Refresh,
                                            contentDescription = stringResource(R.string.settings_check_update),
                                        )
                                    }
                                }
                                if (actionable) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.NavigateNext,
                                        contentDescription = null,
                                    )
                                }
                            }
                        },
                    )
                }
            },
        )

        // ── About ──
        SettingsGroup(
            title = stringResource(R.string.settings_group_about),
            items = listOf(
                { CommunityCompactListItem() },
                {
                    SettingsNavigateItem(
                        title = stringResource(R.string.settings_open_source_licenses),
                        icon = Icons.Filled.Gavel,
                        onClick = { onNavigateToLicenses() },
                    )
                },
                {
                    SettingsNavigateItem(
                        title = stringResource(R.string.about_title),
                        summary = stringResource(R.string.settings_version_format, BuildConfig.VERSION_NAME),
                        icon = Icons.Filled.Info,
                        onClick = { onNavigateToAbout() },
                    )
                },
            ),
        )
    }
}

@Composable
private fun ModeDropdownItem(
    currentMode: PrivilegeMode,
    isDetecting: Boolean,
    rootFramework: RootFrameworkDetector.Framework?,
    onModeSelected: (PrivilegeMode) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    var expanded by remember { mutableStateOf(false) }

    ListItem(
        modifier = Modifier.clickable(enabled = !isDetecting) {
            haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
            expanded = true
        },
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
            supportingColor = MaterialTheme.colorScheme.outline,
        ),
        headlineContent = { Text(stringResource(R.string.settings_switch_mode)) },
        leadingContent = { Icon(modeIcon(currentMode), contentDescription = null) },
        trailingContent = {
            Box(modifier = Modifier.wrapContentSize(Alignment.TopStart)) {
                if (isDetecting) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(
                        text = modeDisplayName(currentMode),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    PrivilegeMode.entries.forEach { mode ->
                        val name = modeDisplayName(mode)
                        val desc = modeDescription(mode)
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(
                                        modeIconRes(mode, if (mode == PrivilegeMode.ROOT) rootFramework else null),
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = Color.Unspecified,
                                )
                            },
                            text = {
                                Column {
                                    Text(
                                        name,
                                        color = if (currentMode == mode) {
                                            MaterialTheme.colorScheme.primary
                                        } else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (currentMode == mode) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                    Text(
                                        desc,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            },
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                expanded = false
                                onModeSelected(mode)
                            },
                            enabled = !isDetecting,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun DaemonStatusItem(
    status: UserViewModel.DaemonStatus,
    currentMode: PrivilegeMode,
    rootFramework: RootFrameworkDetector.Framework?,
    canRestart: Boolean,
    onCheck: () -> Unit,
    onRestart: () -> Unit,
) {
    val view = LocalView.current
    var showDetailsDialog by remember { mutableStateOf(false) }

    // Tick once per second while connected so the uptime value advances.
    val now by produceState(initialValue = System.currentTimeMillis(), status.connected) {
        if (!status.connected) {
            value = System.currentTimeMillis()
            return@produceState
        }
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(1000)
        }
    }

    // Commit match is authoritative — version strings can diverge by suffix
    // (e.g. app "0.0.1-debug" vs server "0.0.1") so compare commits instead.
    val hasFullInfo = status.connected &&
        status.startTimeEpochMs > 0 &&
        status.pid > 0 &&
        status.daemonVersion.isNotEmpty() &&
        status.gitCommit.isNotEmpty()
    val commitMatch = hasFullInfo &&
        status.gitCommit.equals(BuildConfig.GIT_COMMIT, ignoreCase = true)
    val uptimeText = if (hasFullInfo) {
        formatUptimeClock(((now - status.startTimeEpochMs) / 1000L).coerceAtLeast(0))
    } else ""

    val runningSummary = if (uptimeText.isNotEmpty() && status.runner.isNotEmpty()) {
        val uid = when (status.runner) {
            "root" -> 0
            "shell" -> 2000
            else -> -1
        }
        if (uid >= 0) {
            stringResource(R.string.settings_daemon_running_format, uptimeText, status.runner, uid)
        } else uptimeText
    } else uptimeText

    val summary = when {
        status.checking -> stringResource(R.string.settings_detecting)
        status.checkedOnce && status.connected ->
            if (runningSummary.isNotEmpty()) runningSummary else stringResource(R.string.settings_running)
        status.checkedOnce -> stringResource(R.string.settings_not_running)
        else -> stringResource(R.string.settings_not_detected)
    }

    val summaryColor = when {
        status.checking -> MaterialTheme.colorScheme.outline
        status.checkedOnce && status.connected ->
            if (hasFullInfo && !commitMatch) MaterialTheme.colorScheme.error
            else Color(0xFF4CAF50)
        status.checkedOnce -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }

    ListItem(
        modifier = Modifier.clickable(enabled = status.connected) {
            view.hapticClick()
            showDetailsDialog = true
        },
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
        ),
        headlineContent = { Text(stringResource(R.string.daemon_label)) },
        supportingContent = {
            Text(
                summary,
                color = summaryColor,
                style = MaterialTheme.typography.labelSmall,
            )
        },
        leadingContent = { Icon(Icons.Outlined.Cable, contentDescription = null) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canRestart || !status.connected) {
                    IconButton(
                        onClick = { view.hapticClick(); if (status.connected) onRestart() else onCheck() },
                        modifier = Modifier.size(32.dp),
                        enabled = !status.checking,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Icon(
                    painter = painterResource(
                        modeIconRes(currentMode, if (currentMode == PrivilegeMode.ROOT) rootFramework else null),
                    ),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = Color.Unspecified,
                )
            }
        },
    )

    if (showDetailsDialog) {
        DaemonDetailsDialog(
            status = status,
            currentMode = currentMode,
            uptimeText = uptimeText,
            commitMatch = commitMatch,
            hasFullInfo = hasFullInfo,
            onDismiss = { showDetailsDialog = false },
        )
    }
}

@Composable
private fun DaemonDetailsDialog(
    status: UserViewModel.DaemonStatus,
    currentMode: PrivilegeMode,
    uptimeText: String,
    commitMatch: Boolean,
    hasFullInfo: Boolean,
    onDismiss: () -> Unit,
) {
    val identityLabel = when (status.runner) {
        "root" -> stringResource(R.string.settings_daemon_identity_root)
        "shell" -> stringResource(R.string.settings_daemon_identity_shell)
        else -> stringResource(R.string.settings_daemon_launch_unknown)
    }
    // Daemon-reported launcher is source of truth — App's local `currentMode`
    // is just "which button did the user press" memory and can mismatch the
    // actual transport (e.g. user picks Shizuku, but Shizuku itself runs on
    // top of sui). When daemon hasn't finished the auth_ok handshake yet
    // (launcher is empty), fall back to the local memory so the row still
    // shows something sensible during the connecting state.
    val modeLabel = if (status.launcher.isNotEmpty()) {
        launcherLabel(status.launcher)
    } else {
        launchModeLabel(currentMode)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_daemon_close))
            }
        },
        title = { Text(stringResource(R.string.settings_daemon_details_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_version),
                    value = if (status.daemonVersion.isNotEmpty()) "v${status.daemonVersion}" else "—",
                )
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_commit),
                    value = status.gitCommit.ifEmpty { "—" },
                )
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_mode),
                    value = modeLabel,
                )
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_identity),
                    value = identityLabel,
                )
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_pid),
                    value = if (status.pid > 0) status.pid.toString() else "—",
                )
                DetailRow(
                    label = stringResource(R.string.settings_daemon_field_uptime),
                    value = uptimeText.ifEmpty { "—" },
                )
                if (hasFullInfo && !commitMatch) {
                    Text(
                        text = stringResource(
                            R.string.settings_daemon_version_mismatch,
                            BuildConfig.VERSION_NAME,
                            BuildConfig.GIT_COMMIT,
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun launchModeLabel(mode: PrivilegeMode): String = when (mode) {
    PrivilegeMode.ROOT -> stringResource(R.string.settings_daemon_launch_root)
    PrivilegeMode.SHIZUKU -> stringResource(R.string.settings_daemon_launch_shizuku)
    PrivilegeMode.ADB -> stringResource(R.string.settings_daemon_launch_adb)
    PrivilegeMode.BASIC -> stringResource(R.string.settings_daemon_launch_unknown)
}

/**
 * Map the daemon's `launcher` string to a localized label. Values mirror
 * `daemon-rust/src/launcher.rs::classify`. Unknown daemon values fall through
 * to the raw string so a future protocol bump that adds a new launcher
 * shows up in the UI without recompiling.
 */
@Composable
private fun launcherLabel(launcher: String): String = when (launcher) {
    "libsu" -> stringResource(R.string.settings_daemon_launcher_libsu)
    "kernelsu" -> stringResource(R.string.settings_daemon_launcher_kernelsu)
    "magisk" -> stringResource(R.string.settings_daemon_launcher_magisk)
    "root" -> stringResource(R.string.settings_daemon_launch_root)
    "shizuku" -> stringResource(R.string.settings_daemon_launch_shizuku)
    "adb" -> stringResource(R.string.settings_daemon_launch_adb)
    "sui" -> stringResource(R.string.settings_daemon_launcher_sui)
    "shell" -> stringResource(R.string.settings_daemon_identity_shell)
    "unknown", "" -> stringResource(R.string.settings_daemon_launch_unknown)
    else -> launcher
}

private fun formatUptimeClock(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return "%02d:%02d:%02d".format(h, m, s)
}

private enum class ShizukuStatus {
    NOT_RUNNING, NOT_GRANTED, GRANTED,
}

private fun checkShizukuStatus(): ShizukuStatus {
    return try {
        if (!Shizuku.pingBinder()) {
            ShizukuStatus.NOT_RUNNING
        } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            ShizukuStatus.GRANTED
        } else {
            ShizukuStatus.NOT_GRANTED
        }
    } catch (_: Exception) {
        ShizukuStatus.NOT_RUNNING
    }
}

private fun modeIcon(mode: PrivilegeMode): ImageVector = when (mode) {
    PrivilegeMode.ROOT -> Icons.Filled.Security
    PrivilegeMode.SHIZUKU -> Icons.Filled.Speed
    PrivilegeMode.ADB -> Icons.Outlined.Cable
    PrivilegeMode.BASIC -> Icons.Filled.Info
}

private fun modeIconRes(
    mode: PrivilegeMode,
    rootFramework: RootFrameworkDetector.Framework? = null,
): Int = when (mode) {
    PrivilegeMode.ROOT -> when (rootFramework) {
        RootFrameworkDetector.Framework.MAGISK -> R.drawable.ic_mode_magisk
        RootFrameworkDetector.Framework.KERNELSU -> R.drawable.ic_mode_kernelsu
        RootFrameworkDetector.Framework.APATCH -> R.drawable.ic_mode_apatch
        null -> R.drawable.ic_mode_root
    }
    PrivilegeMode.SHIZUKU -> R.drawable.ic_mode_shizuku
    PrivilegeMode.ADB -> R.drawable.ic_mode_adb
    PrivilegeMode.BASIC -> R.drawable.ic_mode_basic
}

@Composable
private fun modeDisplayName(mode: PrivilegeMode): String = when (mode) {
    PrivilegeMode.ROOT -> stringResource(R.string.mode_root)
    PrivilegeMode.ADB -> stringResource(R.string.mode_adb)
    PrivilegeMode.SHIZUKU -> stringResource(R.string.mode_shizuku)
    PrivilegeMode.BASIC -> stringResource(R.string.mode_basic)
}

@Composable
private fun modeDescription(mode: PrivilegeMode): String = when (mode) {
    PrivilegeMode.ROOT -> stringResource(R.string.mode_root_description)
    PrivilegeMode.ADB -> stringResource(R.string.mode_adb_description)
    PrivilegeMode.SHIZUKU -> stringResource(R.string.mode_shizuku_description)
    PrivilegeMode.BASIC -> stringResource(R.string.mode_basic_description)
}

@Composable
private fun AdbSetupCard(
    adbCommand: String,
    onCheck: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.tertiary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.settings_adb_setup),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = stringResource(R.string.settings_adb_run_cmd),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = adbCommand,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                ),
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = {
                    view.hapticClick()
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("adb command", adbCommand))
                }) {
                    Text(stringResource(R.string.settings_copy_command))
                }
                OutlinedButton(onClick = { view.hapticClick(); onCheck() }) {
                    Text(stringResource(R.string.settings_check_connection))
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.settings_auto_detect_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}


@Composable
private fun LanguageItem() {
    val appLocales = AppCompatDelegate.getApplicationLocales()

    val tags = listOf("", "en", "zh-Hans", "zh-Hant", "ja")
    val labels = listOf(
        stringResource(R.string.settings_language_system),
        "English", "简体中文", "繁體中文", "日本語",
    )
    val selectedIndex = if (appLocales.isEmpty) {
        0
    } else {
        val current = appLocales[0]!!
        tags.indexOfFirst { tag ->
            if (tag.isEmpty()) return@indexOfFirst false
            val target = java.util.Locale.forLanguageTag(tag)
            if (current.language != target.language) return@indexOfFirst false
            target.script.isEmpty() || current.script == target.script
        }.coerceAtLeast(0)
    }

    SettingsDropdownItem(
        title = stringResource(R.string.settings_language),
        icon = Icons.Filled.Language,
        items = labels,
        selectedIndex = selectedIndex,
        onItemSelected = { index ->
            val locales = if (tags[index].isEmpty()) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(tags[index])
            }
            AppCompatDelegate.setApplicationLocales(locales)
        },
    )
}

