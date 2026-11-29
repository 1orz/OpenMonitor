package com.cloudorz.openmonitor

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.navigation3.ui.NavDisplay
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.DaemonInterest
import com.cloudorz.openmonitor.core.data.ipc.MonitorLauncher
import com.cloudorz.openmonitor.core.data.repository.BatteryRepository
import com.cloudorz.openmonitor.data.repository.ThemeSettingsRepository
import com.cloudorz.openmonitor.data.repository.applyExcludeFromRecents
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.core.ui.theme.LocalColorMode
import com.cloudorz.openmonitor.core.ui.theme.LocalPageScale
import com.cloudorz.openmonitor.core.ui.theme.MonitorTheme
import com.cloudorz.openmonitor.feature.battery.BatteryHistoryFullscreenScreen
import com.cloudorz.openmonitor.feature.battery.BatteryScreen
import com.cloudorz.openmonitor.feature.floatmonitor.AlertSettingsScreen
import com.cloudorz.openmonitor.feature.floatmonitor.FloatAlphaSettingsScreen
import com.cloudorz.openmonitor.feature.floatmonitor.FloatMonitorScreen
import com.cloudorz.openmonitor.feature.fps.FpsChartFullscreenScreen
import com.cloudorz.openmonitor.feature.fps.FpsScreen
import com.cloudorz.openmonitor.feature.fps.FpsSessionDetailScreen
import com.cloudorz.openmonitor.feature.fps.FpsThreadUsageScreen
import com.cloudorz.openmonitor.feature.hardware.CpuAnalysisScreen
import com.cloudorz.openmonitor.feature.hardware.HardwareInfoScreen
import com.cloudorz.openmonitor.feature.hardware.OpenGLInfoScreen
import com.cloudorz.openmonitor.feature.hardware.PartitionScreen
import com.cloudorz.openmonitor.feature.hardware.VulkanInfoScreen
import com.cloudorz.openmonitor.feature.overview.OverviewScreen
import com.cloudorz.openmonitor.feature.process.ProcessDetailScreen
import com.cloudorz.openmonitor.feature.process.ProcessScreen
import com.cloudorz.openmonitor.feature.signal.ui.SignalScreen
import com.cloudorz.openmonitor.feature.signaling.ui.SignalingScreen
import com.cloudorz.openmonitor.feature.events.ui.EventsScreen
import com.cloudorz.openmonitor.service.FloatMonitorService
import com.cloudorz.openmonitor.ui.features.FeaturesScreen
import com.cloudorz.openmonitor.ui.log.LogScreen
import com.cloudorz.openmonitor.ui.navigation.LocalNavigator
import com.cloudorz.openmonitor.ui.navigation.Route
import com.cloudorz.openmonitor.ui.navigation.rememberNavigator
import com.cloudorz.openmonitor.ui.network.NetworkScreen
import com.cloudorz.openmonitor.ui.splash.AgreementScreen
import com.cloudorz.openmonitor.ui.splash.SetupScaffold
import com.cloudorz.openmonitor.ui.splash.checkAgreementNeeded
import com.cloudorz.openmonitor.ui.splash.PermissionGuideScreen
import com.cloudorz.openmonitor.ui.splash.PermissionSetupScreen
import com.cloudorz.openmonitor.ui.splash.hasRequiredPermissions
import com.cloudorz.openmonitor.ui.theme.ColorPaletteScreen
import com.cloudorz.openmonitor.ui.theme.ThemeViewModel
import com.cloudorz.openmonitor.ui.user.LicenseDetailScreen
import com.cloudorz.openmonitor.ui.user.OpenSourceLicensesScreen
import com.cloudorz.openmonitor.ui.user.AboutScreen
import com.cloudorz.openmonitor.ui.user.UserScreen
import com.cloudorz.openmonitor.ui.user.allLibraries
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var permissionManager: PermissionManager

    @Inject
    lateinit var monitorLauncher: MonitorLauncher

    @Inject
    lateinit var daemonClient: DaemonClient

    @Inject
    lateinit var batteryRepository: BatteryRepository

    @Inject
    lateinit var themeSettingsRepository: ThemeSettingsRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The exclude-from-recents flag dies with the task; re-apply on
        // every cold start so the preference survives app restarts.
        applyExcludeFromRecents(themeSettingsRepository.hideFromRecents)
        enableEdgeToEdge()
        setContent {
            val themeViewModel: ThemeViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel()
            val themeState by themeViewModel.uiState.collectAsStateWithLifecycle()

            val systemDensity = LocalDensity.current
            val density = remember(systemDensity, themeState.pageScale) {
                Density(systemDensity.density * themeState.pageScale, systemDensity.fontScale)
            }

            CompositionLocalProvider(
                LocalDensity provides density,
                LocalColorMode provides themeState.appSettings.colorMode.value,
                LocalPageScale provides themeState.pageScale,
            ) {
                MonitorTheme(appSettings = themeState.appSettings) {
                    MonitorAppContent(
                        permissionManager, monitorLauncher, daemonClient, batteryRepository,
                    )
                }
            }
        }
    }

    // While the UI is visible it may show any metric, so it declares interest
    // in every daemon subsystem; once hidden it narrows to the background
    // baseline. Not null: the connection outlives the activity, and with no
    // declaration at all the daemon would keep sampling everything.
    override fun onStart() {
        super.onStart()
        daemonClient.setInterest(DaemonInterest.OWNER_UI, DaemonInterest.ALL)
    }

    override fun onStop() {
        daemonClient.setInterest(DaemonInterest.OWNER_UI, DaemonInterest.BACKGROUND)
        super.onStop()
    }
}

/**
 * 启动阶段（严格顺序）:
 *   CHECKING → NEEDS_AGREEMENT → NEEDS_GUIDE → NEEDS_PERMISSIONS → LAUNCHING → READY
 *
 * 首次安装走完整流程；后续启动跳过已完成的阶段。
 * Daemon 仅在 LAUNCHING 阶段释放。
 *
 * Mode 选择在权限之前是新顺序（2026-05）：用户先确定特权通道（root/
 * shizuku/adb/basic），权限页才能用这个通道做一键授权；之前的顺序
 * （权限→mode）让用户先挨个手戳完才发现自己可以一键，是浪费。
 */
private enum class StartupPhase {
    CHECKING, NEEDS_AGREEMENT, NEEDS_GUIDE, NEEDS_PERMISSIONS, LAUNCHING, READY
}

/**
 * Reasons the LAUNCHING phase can fail. Each variant maps to a
 * specific user-facing string + remediation hint — we want the user
 * to know whether to plug in their phone (ADB), re-grant Shizuku, or
 * just retry.
 */
private enum class LaunchFailure {
    ShizukuUnavailable,
    DaemonLaunchTimeout,
    DaemonConnectTimeout,
    /** The daemon is up but refuses this app (uid / signing certificate). */
    DaemonRejected,
}

/**
 * Synchronous "what phase should we be in right now" resolver. Used
 * by every transition lambda (after agreement accept / mode pick /
 * permissions grant) so they all share the same cascade order
 * without duplicating the if/else chain three times.
 *
 * Intentionally NOT suspend: callers are sync UI callbacks.
 */
private fun resolveNextPhase(
    context: Context,
    permissionManager: PermissionManager,
): StartupPhase {
    // Agreement check intentionally omitted — once accepted in this
    // session the user can't go back. Initial cold-start checks it
    // separately (in the CHECKING-phase LaunchedEffect), and that's
    // the only place it can land on NEEDS_AGREEMENT.
    if (!permissionManager.hasPersistedMode) return StartupPhase.NEEDS_GUIDE
    if (!hasRequiredPermissions(context)) return StartupPhase.NEEDS_PERMISSIONS
    return StartupPhase.LAUNCHING
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MonitorAppContent(
    permissionManager: PermissionManager,
    monitorLauncher: MonitorLauncher,
    daemonClient: DaemonClient,
    batteryRepository: BatteryRepository,
) {
    val context = LocalContext.current
    var startupPhase by rememberSaveable { mutableStateOf(StartupPhase.CHECKING) }
    var startupStepResId by remember { mutableIntStateOf(R.string.startup_initializing) }

    // ── Initial phase resolution: skip already-completed phases ──
    //
    // Order mirrors the StartupPhase enum:
    //   Agreement → Mode → Permissions → Launch
    LaunchedEffect(Unit) {
        if (startupPhase != StartupPhase.CHECKING) return@LaunchedEffect

        if (checkAgreementNeeded(context)) {
            startupPhase = StartupPhase.NEEDS_AGREEMENT
            return@LaunchedEffect
        }
        if (!permissionManager.hasPersistedMode) {
            startupPhase = StartupPhase.NEEDS_GUIDE
            return@LaunchedEffect
        }
        if (!hasRequiredPermissions(context)) {
            startupPhase = StartupPhase.NEEDS_PERMISSIONS
            return@LaunchedEffect
        }
        startupPhase = StartupPhase.LAUNCHING
    }

    // ── Daemon launch (only in LAUNCHING phase) ──
    //
    // Total budget 8 s split across three steps so each one can be
    // blamed when it times out:
    //   - Shizuku check : up to 1.6 s (4 × 400 ms polls)
    //   - ensureRunning : up to 5 s (explicit withTimeoutOrNull)
    //   - connection    : up to 1.5 s (5 × 300 ms polls)
    //
    // On failure we land in a `launchError` state instead of silently
    // bouncing back to NEEDS_GUIDE — a silent bounce looks identical
    // to "still launching" to the user, which is what the previous
    // version got reported for.
    //
    // `launchAttempt` is a re-entry key: the user's Retry button bumps
    // it, which re-fires this LaunchedEffect from scratch (clearing
    // the error and rerunning the cascade).
    val selectedMode by permissionManager.currentMode.collectAsStateWithLifecycle()
    var launchAttempt by remember { mutableIntStateOf(0) }
    var launchError by remember { mutableStateOf<LaunchFailure?>(null) }
    var rejectionReason by remember { mutableStateOf("") }
    // Composable-lifetime scope used to detach the daemon launch from
    // the LaunchedEffect's structural-concurrency join. See the comment
    // on Step 2 below for the full rationale.
    val phaseScope = rememberCoroutineScope()
    LaunchedEffect(startupPhase, launchAttempt) {
        if (startupPhase != StartupPhase.LAUNCHING) return@LaunchedEffect
        launchError = null
        startupStepResId = R.string.startup_initializing

        // Step 1 — Shizuku readiness probe.
        if (selectedMode == PrivilegeMode.SHIZUKU) {
            startupStepResId = R.string.startup_checking_shizuku
            val ready = withTimeoutOrNull(1_600L) {
                while (!permissionManager.isShizukuAvailableSync()) {
                    delay(400)
                }
                true
            } ?: false
            if (!ready) {
                launchError = LaunchFailure.ShizukuUnavailable
                return@LaunchedEffect
            }
        }

        // Step 2 — daemon launch via the chosen privileged channel.
        //
        // ensureRunning calls libsu's `Shell.cmd().exec()` which
        // ignores coroutine cancellation. Several prior attempts
        // (direct withTimeoutOrNull, async+await, async on
        // phaseScope+withTimeoutOrNull) all left users staring at
        // "deploying daemon" past the supposed timeout because the
        // outer wait still blocked on structural concurrency joins
        // against the uninterruptible I/O.
        //
        // The bullet-proof fix: CompletableDeferred + independent
        // timer coroutine. Whichever completes first wins; the
        // other's complete() is a no-op. The deferred is awaited
        // here (cooperative), so the LaunchedEffect returns on
        // schedule no matter what the orphaned ensureRunning does.
        if (selectedMode != PrivilegeMode.BASIC) {
            startupStepResId = R.string.startup_deploying_daemon
            val outcome = CompletableDeferred<Boolean>()
            phaseScope.launch(Dispatchers.IO) {
                val r = runCatching { monitorLauncher.ensureRunning() }.getOrDefault(false)
                outcome.complete(r)
            }
            phaseScope.launch {
                delay(5_000L)
                outcome.complete(false)
            }
            val launched = outcome.await()
            if (!launched) {
                val rejected = monitorLauncher.lastRejectionReason
                if (rejected != null) {
                    rejectionReason = rejected
                    launchError = LaunchFailure.DaemonRejected
                } else {
                    launchError = LaunchFailure.DaemonLaunchTimeout
                }
                return@LaunchedEffect
            }
            // `ensureRunning() == false` for ADB mode just means the
            // socket wasn't reachable in the inner poll — user may
            // still be pasting the host command. Fall through to the
            // connection-wait poll which gives them a generous window.

            // Step 3 — wait for the socket to come up.
            startupStepResId = R.string.startup_connecting_daemon
            val connected = withTimeoutOrNull(1_500L) {
                while (!daemonClient.connected.value) delay(300)
                true
            } ?: false
            if (!connected) {
                launchError = LaunchFailure.DaemonConnectTimeout
                return@LaunchedEffect
            }
        }

        startupStepResId = R.string.startup_almost_ready
        startupPhase = StartupPhase.READY
    }

    // ── Battery recording sync on daemon connect ──
    // Daemon persists its own flag, but the app's SharedPreferences is the
    // source of truth (survives daemon reinstalls). Replay on every fresh
    // connect so a toggle made while disconnected is eventually consistent.
    val daemonConnected by daemonClient.connected.collectAsStateWithLifecycle()
    LaunchedEffect(daemonConnected) {
        if (daemonConnected) {
            batteryRepository.syncRecordingStateToDaemon()
        }
    }

    // ── Daemon watchdog ──
    // Daemon watchdog polls `pidof` for this package every 5 s and, if the
    // app process is gone, restarts the float service via BootReceiver.
    // One call per daemon connect is enough; stopWatchdog is only meaningful
    // on explicit user disable and currently has no UI surface.
    LaunchedEffect(daemonConnected) {
        if (daemonConnected) {
            daemonClient.startWatchdog()
        }
    }

    // ── Shizuku binder watchdog ──
    val shizukuBinderAlive by permissionManager.shizukuBinderAlive.collectAsStateWithLifecycle()
    LaunchedEffect(shizukuBinderAlive) {
        if (!shizukuBinderAlive && selectedMode == PrivilegeMode.SHIZUKU
            && startupPhase == StartupPhase.READY) {
            permissionManager.setMode(PrivilegeMode.BASIC)
        }
    }

    // ── Re-check required permissions on every resume ──
    val appContext = LocalContext.current
    LifecycleResumeEffect(Unit) {
        if (startupPhase == StartupPhase.READY && !hasRequiredPermissions(appContext)) {
            startupPhase = StartupPhase.NEEDS_PERMISSIONS
        }
        onPauseOrDispose {}
    }

    // ── Render current phase ──
    when (startupPhase) {
        StartupPhase.CHECKING -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }
        StartupPhase.NEEDS_AGREEMENT -> {
            SetupScaffold(currentStep = 0) {
                AgreementScreen(
                    onAccepted = {
                        startupPhase = resolveNextPhase(context, permissionManager)
                    },
                    onDeclined = {
                        (context as? android.app.Activity)?.finishAffinity()
                    },
                )
            }
        }
        StartupPhase.NEEDS_PERMISSIONS -> {
            // Step 2 in the new flow: mode picker is step 1.
            SetupScaffold(currentStep = 2) {
                PermissionSetupScreen(
                    onAllGranted = {
                        startupPhase = resolveNextPhase(context, permissionManager)
                    },
                )
            }
        }
        StartupPhase.NEEDS_GUIDE -> {
            // Step 1 in the new flow: mode picker runs BEFORE permissions so
            // the per-mode executor is ready for the auto-grant banner.
            SetupScaffold(currentStep = 1) {
                PermissionGuideScreen(
                    permissionManager = permissionManager,
                    monitorLauncher = monitorLauncher,
                    onModeSelected = {
                        startupPhase = resolveNextPhase(context, permissionManager)
                    },
                )
            }
        }
        StartupPhase.LAUNCHING -> {
            // Tick an elapsed-seconds counter alongside the step label
            // so a long wait shows the work is ongoing — without it
            // the user can't tell whether the splash is alive or hung.
            val launchStartMs = remember(launchAttempt) { System.currentTimeMillis() }
            var launchNowMs by remember(launchAttempt) { mutableLongStateOf(launchStartMs) }
            LaunchedEffect(launchAttempt) {
                while (true) {
                    launchNowMs = System.currentTimeMillis()
                    delay(100L)
                }
            }
            val elapsedS = ((launchNowMs - launchStartMs) / 1000.0).coerceAtLeast(0.0)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(startupStepResId),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "%.1fs".format(elapsedS),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            // Error overlay — non-null `launchError` means one of the
            // step budgets blew through. Show a dialog with the
            // failure-specific copy and two paths out (retry / pick a
            // different mode). The dialog sits on top of the spinner
            // so the user has clear context that the previous step
            // failed.
            launchError?.let { failure ->
                LaunchFailureDialog(
                    failure = failure,
                    rejectionReason = rejectionReason,
                    onRetry = {
                        launchError = null
                        launchAttempt++ // rekeys the LaunchedEffect
                    },
                    onPickAnotherMode = {
                        launchError = null
                        startupPhase = StartupPhase.NEEDS_GUIDE
                    },
                )
            }
        }
        StartupPhase.READY -> {
            MainScreen(permissionManager, monitorLauncher, daemonClient)
        }
    }
}

/**
 * Failure dialog shown over the LAUNCHING spinner when a step in the
 * launch sequence blows its budget. Pure UI — no state of its own;
 * the parent owns `launchError` and `launchAttempt` and decides what
 * to do when the user picks an action.
 *
 * Two actions:
 *   - Retry → bumps `launchAttempt`, re-fires the LaunchedEffect from
 *     step 1 (Shizuku probe / ensureRunning / connect).
 *   - Pick another mode → drops back to NEEDS_GUIDE; useful when the
 *     user's chosen mode is fundamentally broken on this device
 *     (root revoked, Shizuku died, etc.).
 */
@Composable
private fun LaunchFailureDialog(
    failure: LaunchFailure,
    rejectionReason: String,
    onRetry: () -> Unit,
    onPickAnotherMode: () -> Unit,
) {
    val message = when (failure) {
        LaunchFailure.ShizukuUnavailable -> stringResource(R.string.startup_failure_shizuku)
        LaunchFailure.DaemonLaunchTimeout -> stringResource(R.string.startup_failure_launch_timeout)
        LaunchFailure.DaemonConnectTimeout -> stringResource(R.string.startup_failure_connect_timeout)
        LaunchFailure.DaemonRejected -> stringResource(R.string.daemon_rejected_body, rejectionReason)
    }
    AlertDialog(
        onDismissRequest = onRetry,
        title = { Text(text = stringResource(R.string.startup_failure_title)) },
        text = { Text(text = message) },
        confirmButton = {
            TextButton(onClick = onRetry) {
                Text(text = stringResource(R.string.startup_failure_retry))
            }
        },
        dismissButton = {
            TextButton(onClick = onPickAnotherMode) {
                Text(text = stringResource(R.string.startup_failure_pick_mode))
            }
        },
    )
}

// ─── Navigation3 MainScreen ────────────────────────────────────────────────────

@Composable
private fun MainScreen(
    permissionManager: PermissionManager,
    monitorLauncher: MonitorLauncher,
    daemonClient: DaemonClient,
) {
    val context = LocalContext.current
    val navigator = rememberNavigator(Route.Main)

    // Restore saved float monitors on app start
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("monitor_settings", Context.MODE_PRIVATE)
        val savedMonitors = prefs.getStringSet("enabled_monitors", emptySet()) ?: emptySet()
        if (savedMonitors.isEmpty()) return@LaunchedEffect
        if (Settings.canDrawOverlays(context)) {
            context.startForegroundService(FloatMonitorService.startIntent(context))
        }
    }

    CompositionLocalProvider(LocalNavigator provides navigator) {
        NavDisplay(
            backStack = navigator.backStack,
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            transitionSpec = {
                slideInHorizontally(initialOffsetX = { it }) togetherWith
                    slideOutHorizontally(targetOffsetX = { -it })
            },
            popTransitionSpec = {
                slideInHorizontally(initialOffsetX = { -it }) togetherWith
                    slideOutHorizontally(targetOffsetX = { it })
            },
            predictivePopTransitionSpec = {
                slideInHorizontally(initialOffsetX = { -it }) togetherWith
                    slideOutHorizontally(targetOffsetX = { it })
            },
            onBack = { navigator.pop() },
            entryProvider = entryProvider {
                // Main tabs
                entry<Route.Main> { TabsScreen(permissionManager, monitorLauncher, daemonClient) }

                // Hardware
                entry<Route.Hardware> {
                    ScreenWithTopBar(R.string.nav_hardware_info) { p ->
                        Box(Modifier.padding(p)) {
                            HardwareInfoScreen(
                                onCpuAnalysisClick = { navigator.push(Route.CpuAnalysis) },
                                onVulkanInfoClick = { navigator.push(Route.VulkanInfo) },
                                onOpenGLInfoClick = { navigator.push(Route.OpenGLInfo) },
                                onPartitionsClick = { navigator.push(Route.Partitions) },
                            )
                        }
                    }
                }
                entry<Route.CpuAnalysis> {
                    ScreenWithTopBar(R.string.nav_cpu_analysis) { p -> Box(Modifier.padding(p)) { CpuAnalysisScreen() } }
                }
                entry<Route.VulkanInfo> {
                    ScreenWithTopBar("Vulkan") { p ->
                        Box(Modifier.padding(p)) {
                            val vm: com.cloudorz.openmonitor.feature.hardware.HardwareInfoViewModel =
                                androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel()
                            val gpuInfo = vm.uiState.collectAsStateWithLifecycle().value.gpuInfo
                            VulkanInfoScreen(vulkanInfoJson = gpuInfo.vulkanInfoJson)
                        }
                    }
                }
                entry<Route.OpenGLInfo> {
                    ScreenWithTopBar("OpenGL ES") { p -> Box(Modifier.padding(p)) { OpenGLInfoScreen() } }
                }
                entry<Route.Partitions> {
                    ScreenWithTopBar(R.string.partitions) { p -> Box(Modifier.padding(p)) { PartitionScreen() } }
                }

                // Battery
                entry<Route.Battery> {
                    ScreenWithTopBarActions(R.string.feature_battery) { p, setActions ->
                        Box(Modifier.padding(p)) {
                            BatteryScreen(
                                onProvideTopBarActions = setActions,
                                onFullscreenHistory = { navigator.push(Route.BatteryHistoryFullscreen) },
                            )
                        }
                    }
                }

                entry<Route.BatteryHistoryFullscreen> {
                    BatteryHistoryFullscreenScreen(onBack = { navigator.pop() })
                }

                // FPS
                entry<Route.Fps> {
                    ScreenWithTopBar(R.string.feature_fps_recording) { p ->
                        Box(Modifier.padding(p)) {
                            FpsScreen(onSessionClick = { sessionId -> navigator.push(Route.FpsSessionDetail(sessionId)) })
                        }
                    }
                }
                entry<Route.FpsSessionDetail> { key ->
                    ScreenWithTopBarActions(R.string.nav_fps_detail) { p, setActions ->
                        Box(Modifier.padding(p)) {
                            FpsSessionDetailScreen(
                                sessionId = key.sessionId,
                                onProvideTopBarActions = setActions,
                                onFullscreenChart = { chartType ->
                                    navigator.push(Route.FpsChartFullscreen(key.sessionId, chartType))
                                },
                                onNavigateThreadUsage = { sid ->
                                    navigator.push(Route.FpsThreadUsage(sid))
                                },
                            )
                        }
                    }
                }
                entry<Route.FpsThreadUsage> { key ->
                    ScreenWithTopBarActions(R.string.nav_fps_thread_usage) { p, setActions ->
                        Box(Modifier.padding(p)) {
                            FpsThreadUsageScreen(
                                sessionId = key.sessionId,
                                onProvideTopBarActions = setActions,
                            )
                        }
                    }
                }
                entry<Route.FpsChartFullscreen> { key ->
                    FpsChartFullscreenScreen(
                        sessionId = key.sessionId,
                        chartType = key.chartType,
                        onBack = { navigator.pop() },
                    )
                }

                // Process
                entry<Route.Process> {
                    ScreenWithTopBar(R.string.feature_process_monitor) { p ->
                        Box(Modifier.padding(p)) {
                            ProcessScreen(onProcessClick = { pid -> navigator.push(Route.ProcessDetail(pid.toString())) })
                        }
                    }
                }
                entry<Route.ProcessDetail> { key ->
                    ScreenWithTopBar(R.string.nav_process_detail) { p ->
                        Box(Modifier.padding(p)) { ProcessDetailScreen(onBack = { navigator.pop() }, pid = key.pid) }
                    }
                }

                // Float monitor
                entry<Route.FloatMonitor> {
                    ScreenWithTopBar(R.string.nav_float_monitor) { p ->
                        Box(Modifier.padding(p)) {
                            FloatMonitorScreen(
                                onOpenAlphaSettings = { navigator.push(Route.FloatAlphaSettings) },
                            )
                        }
                    }
                }
                entry<Route.FloatAlphaSettings> {
                    ScreenWithTopBar(R.string.nav_float_alpha_settings) { p ->
                        Box(Modifier.padding(p)) { FloatAlphaSettingsScreen() }
                    }
                }
                entry<Route.AlertSettings> {
                    ScreenWithTopBar(R.string.nav_alert_settings) { p ->
                        Box(Modifier.padding(p)) { AlertSettingsScreen() }
                    }
                }

                // Network
                entry<Route.Network> {
                    ScreenWithTopBar(R.string.feature_network_monitor) { p -> Box(Modifier.padding(p)) { NetworkScreen() } }
                }

                // Cellular signal — uses the dynamic-title helper so the
                // TopAppBar title can track the selected SIM's active
                // RAT (NR5G / LTE / WCDMA / GSM / —) and the actions
                // slot can host the compact SIM 1/2 selector. The
                // SignalScreen pushes both into the host via the two
                // setters from `ScreenWithDynamicTitleActions`.
                entry<Route.Signal> {
                    ScreenWithDynamicTitleActions(R.string.nav_signal) { p, setActions, setTitle ->
                        Box(Modifier.padding(p)) {
                            SignalScreen(
                                onProvideTopBarActions = setActions,
                                onProvideTitle = setTitle,
                            )
                        }
                    }
                }

                // Cellular signaling (RRC/NAS message stream)
                entry<Route.Signaling> {
                    ScreenWithTopBar(R.string.nav_signaling) { p ->
                        Box(Modifier.padding(p)) {
                            SignalingScreen()
                        }
                    }
                }

                // Cellular events (high-level NAS/RRC transitions)
                entry<Route.Events> {
                    ScreenWithTopBar(R.string.nav_events) { p ->
                        Box(Modifier.padding(p)) {
                            EventsScreen()
                        }
                    }
                }

                // Key Attestation (variant-provided; no-op when feature is disabled)
                keyAttestationEntries()

                // Log
                entry<Route.Log> {
                    ScreenWithTopBarActions(R.string.nav_debug_log) { p, setActions ->
                        Box(Modifier.padding(p)) {
                            LogScreen(onProvideTopBarActions = setActions)
                        }
                    }
                }

                // Theme settings (has its own Scaffold)
                entry<Route.ColorPalette> {
                    ColorPaletteScreen(onBack = { navigator.pop() })
                }

                // Licenses
                entry<Route.Licenses> {
                    ScreenWithTopBar(R.string.settings_open_source_licenses) { p ->
                        Box(Modifier.padding(p)) {
                            OpenSourceLicensesScreen(onLicenseClick = { index -> navigator.push(Route.LicenseDetail(index)) })
                        }
                    }
                }
                entry<Route.LicenseDetail> { key ->
                    val title = allLibraries.getOrNull(key.index)?.name ?: "License"
                    ScreenWithTopBar(title) { p ->
                        Box(Modifier.padding(p)) { LicenseDetailScreen(libraryIndex = key.index) }
                    }
                }

                // About
                entry<Route.About> {
                    ScreenWithTopBar(R.string.about_title) { p ->
                        Box(Modifier.padding(p)) {
                            AboutScreen()
                        }
                    }
                }
            },
        )
    }
}

// ─── TabsScreen ────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabsScreen(
    permissionManager: PermissionManager,
    monitorLauncher: MonitorLauncher,
    daemonClient: DaemonClient,
) {
    val navigator = LocalNavigator.current
    val pagerState = rememberPagerState(initialPage = 1) { Route.tabs.size }
    val coroutineScope = rememberCoroutineScope()
    val view = LocalView.current
    val context = LocalContext.current
    var showStopConfirm by remember { mutableStateOf(false) }

    // Back on a non-home tab returns to Overview (page 1) instead of popping
    // the nav stack and exiting the app. Disabled on the home tab so Back
    // falls through to the default (exit) behaviour there.
    BackHandler(enabled = pagerState.currentPage != 1) {
        coroutineScope.launch { pagerState.animateScrollToPage(1) }
    }

    if (showStopConfirm) {
        AlertDialog(
            onDismissRequest = { showStopConfirm = false },
            title = { Text(stringResource(R.string.action_stop_service_confirm_title)) },
            text = { Text(stringResource(R.string.action_stop_service_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showStopConfirm = false
                    coroutineScope.launch {
                        daemonClient.stopWatchdog()
                        context.getSharedPreferences("monitor_settings", Context.MODE_PRIVATE)
                            .edit { putBoolean("float_service_active", false) }
                        context.startService(FloatMonitorService.stopIntent(context))
                        monitorLauncher.shutdown()
                    }
                }) {
                    Text(
                        stringResource(R.string.action_stop_service_confirm_ok),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("OpenMonitor", style = MaterialTheme.typography.titleLarge)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = BuildConfig.VERSION_NAME,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    var showMenu by remember { mutableStateOf(false) }
                    IconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = null)
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_stop_service)) },
                            onClick = {
                                view.hapticClick()
                                showMenu = false
                                showStopConfirm = true
                            },
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                Route.tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = pagerState.currentPage == index,
                        onClick = {
                            view.hapticClick()
                            coroutineScope.launch { pagerState.scrollToPage(index) }
                        },
                        icon = { Icon(tab.icon, stringResource(tab.labelResId)) },
                        label = { Text(stringResource(tab.labelResId)) },
                        alwaysShowLabel = true,
                    )
                }
            }
        },
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            // Pre-compose one neighbour on each side so swipe transitions
            // have the target page's frame ready to render. Subscriptions
            // are gated by `isActive` below, so pre-composition no longer
            // implies an always-on data subscription.
            beyondViewportPageCount = 1,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) { page ->
            // Active = this is the page the Pager is currently settled on
            // (or has crossed the threshold toward during a swipe).
            // `isScrollInProgress` is intentionally not used: it flips true
            // even on vertical gestures the Pager later declines, which
            // would whiplash the subscription on/off while the user is just
            // scrolling Overview's content. Using `currentPage` alone gives
            // a clean edge exactly when the Pager's threshold crosses.
            val isActive = pagerState.currentPage == page

            when (page) {
                0 -> FeaturesScreen(
                    onFeatureClick = { route -> navigator.push(route) },
                )
                1 -> OverviewScreen(isActive = isActive)
                2 -> UserScreen(
                    permissionManager = permissionManager,
                    onNavigateToLicenses = { navigator.push(Route.Licenses) },
                    onNavigateToTheme = { navigator.push(Route.ColorPalette) },
                    onNavigateToAbout = { navigator.push(Route.About) },
                    isActive = isActive,
                )
            }
        }
    }
}

// ─── Screen wrappers ───────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScreenWithTopBar(
    titleResId: Int,
    content: @Composable (PaddingValues) -> Unit,
) {
    val navigator = LocalNavigator.current
    val view = LocalView.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleResId)) },
                navigationIcon = {
                    IconButton(onClick = { view.hapticClick(); navigator.pop() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScreenWithTopBar(
    title: String,
    content: @Composable (PaddingValues) -> Unit,
) {
    val navigator = LocalNavigator.current
    val view = LocalView.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = { view.hapticClick(); navigator.pop() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreenWithTopBarActions(
    titleResId: Int,
    content: @Composable (PaddingValues, (@Composable () -> Unit) -> Unit) -> Unit,
) {
    val navigator = LocalNavigator.current
    val view = LocalView.current
    var topBarActions by remember { mutableStateOf<@Composable () -> Unit>({}) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleResId)) },
                navigationIcon = {
                    IconButton(onClick = { view.hapticClick(); navigator.pop() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                actions = { topBarActions() },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { paddingValues ->
        content(paddingValues) { actions -> topBarActions = actions }
    }
}

/**
 * TopAppBar host with both a dynamic title and dynamic actions. The
 * Cellular Signal feature uses this so its title can track the
 * selected SIM's active RAT ("NR5G" / "LTE" / "—") and the actions
 * slot can host the compact SIM 1/2 selector. Falls back to
 * [defaultTitleResId] until the screen publishes its first title.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreenWithDynamicTitleActions(
    defaultTitleResId: Int,
    content: @Composable (
        PaddingValues,
        (@Composable () -> Unit) -> Unit,
        (String) -> Unit,
    ) -> Unit,
) {
    val navigator = LocalNavigator.current
    val view = LocalView.current
    var topBarActions by remember { mutableStateOf<@Composable () -> Unit>({}) }
    var dynamicTitle by remember { mutableStateOf<String?>(null) }
    val defaultTitle = stringResource(defaultTitleResId)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // Empty string from the child means "use the default";
                    // null also falls back to the default until the child
                    // publishes its first title via the setter.
                    val effective = dynamicTitle?.takeIf { it.isNotEmpty() } ?: defaultTitle
                    Text(effective)
                },
                navigationIcon = {
                    IconButton(onClick = { view.hapticClick(); navigator.pop() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.nav_back),
                        )
                    }
                },
                actions = { topBarActions() },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { paddingValues ->
        content(
            paddingValues,
            { actions -> topBarActions = actions },
            { title -> dynamicTitle = title },
        )
    }
}
