package com.cloudorz.openmonitor.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.cloudorz.openmonitor.core.common.logging.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.ScreenStateTracker
import com.cloudorz.openmonitor.core.data.alert.AlertEvaluator
import com.cloudorz.openmonitor.core.data.alert.AlertRuleType
import com.cloudorz.openmonitor.core.data.alert.AlertSample
import com.cloudorz.openmonitor.core.data.alert.AlertSettingsRepository
import com.cloudorz.openmonitor.core.data.alert.CpuThrottleReader
import com.cloudorz.openmonitor.core.data.datasource.FpsDataSource
import com.cloudorz.openmonitor.core.data.ipc.DaemonInterest
import com.cloudorz.openmonitor.core.data.screenAwareDelay
import com.cloudorz.openmonitor.core.data.datasource.AggregatedMonitorDataSource
import com.cloudorz.openmonitor.core.data.datasource.BatteryDataSource
import com.cloudorz.openmonitor.core.data.datasource.CpuDataSource
import com.cloudorz.openmonitor.core.data.datasource.GpuDataSource
import com.cloudorz.openmonitor.core.data.datasource.AppInfoResolver
import com.cloudorz.openmonitor.core.data.datasource.ForegroundAppDataSource
import com.cloudorz.openmonitor.core.data.datasource.ThermalDataSource
import com.cloudorz.openmonitor.core.data.datasource.ThermalStatusDataSource
import com.cloudorz.openmonitor.core.data.floatpreset.FloatAutoSwitchState
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPreset
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetAutoSwitcher
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetConfig
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetStore
import com.cloudorz.openmonitor.core.model.cpu.CpuClusterStatus
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import com.cloudorz.openmonitor.core.model.process.ProcessFilterMode
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import android.content.SharedPreferences
import android.content.res.Configuration
import android.view.WindowManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.abs
import javax.inject.Inject

@AndroidEntryPoint
class FloatMonitorService : LifecycleService() {

    companion object {
        private const val TAG = "OM-FloatMonitorService"
        const val CHANNEL_ID = "float_monitor_v3"
        const val NOTIFICATION_ID = 1002

        const val ACTION_START = "com.cloudorz.openmonitor.service.FLOAT_START"
        const val ACTION_STOP = "com.cloudorz.openmonitor.service.FLOAT_STOP"
        const val ACTION_ADD_MONITOR = "com.cloudorz.openmonitor.service.FLOAT_ADD"
        const val ACTION_REMOVE_MONITOR = "com.cloudorz.openmonitor.service.FLOAT_REMOVE"
        const val ACTION_SHOW_PANEL = "com.cloudorz.openmonitor.service.FLOAT_SHOW_PANEL"
        const val ACTION_APPLY_PRESET = "com.cloudorz.openmonitor.service.FLOAT_APPLY_PRESET"
        const val EXTRA_MONITOR_TYPE = "monitor_type"
        const val EXTRA_PRESET_ID = "preset_id"

        const val TYPE_LOAD = "LOAD_MONITOR"
        const val TYPE_MINI = "MINI_MONITOR"
        const val TYPE_FPS = "FPS_RECORDER"
        const val TYPE_TEMPERATURE = "TEMPERATURE_MONITOR"
        const val TYPE_PROCESS = "PROCESS_MONITOR"
        /** Max rows the process overlay renders. The daemon streams up to 200
         *  (for the full process manager screen); the compact overlay trims to
         *  this. The manager screen itself applies no such cap. */
        private const val FLOAT_PROCESS_LIMIT = 20
        const val TYPE_THREAD = "THREAD_MONITOR"

        private const val CONTROL_PANEL_ID = "_control_panel"
        private const val CONTROL_PANEL_BACKDROP_ID = "_control_panel_backdrop"
        // Transient, touch-through alert frame. "_" prefix keeps it out of
        // the saved / "real window" sets like the other helper windows.
        private const val ALERT_FLASH_ID = "_alert_flash"
        private const val ALERT_FLASH_DURATION_MS = 1_800L
        // Android 12+ blocks touches passing through another app's overlay
        // whose window alpha exceeds 0.8; stay under it so games keep input.
        private const val ALERT_FLASH_ALPHA = 0.75f

        // Live-notification (foreground app + temps) refresh cadence. Slower
        // than the overlay metrics loop on purpose: the shade is rarely
        // visible and every notify() re-renders a SystemUI row.
        private const val NOTIF_UPDATE_INTERVAL_MS = 3_000L

        // Home-screen widget push. The provider lives in the app module, so it
        // is addressed by name; the framework clamps updatePeriodMillis to 30
        // min, so while we run we nudge it ourselves (explicit broadcast).
        private const val WIDGET_PROVIDER_CLASS = "com.cloudorz.openmonitor.widget.MonitorWidgetProvider"
        private const val WIDGET_ACTION_REFRESH = "com.cloudorz.openmonitor.WIDGET_REFRESH"
        private const val WIDGET_UPDATE_INTERVAL_MS = 10_000L

        // Per-app preset auto-switch: foreground poll cadence while enabled,
        // and the idle re-check cadence while disabled / nothing is mapped.
        // The switcher itself debounces (FloatPresetAutoSwitcher.DEFAULT_DEBOUNCE_MS).
        private const val AUTO_SWITCH_POLL_MS = 1_000L
        private const val AUTO_SWITCH_IDLE_MS = 3_000L
        private const val AUTO_SWITCH_BASELINE_ID = "_auto_switch_baseline"

        private const val PREFS_NAME = "monitor_settings"
        private const val KEY_ENABLED_MONITORS = "enabled_monitors"
        private const val KEY_SERVICE_ACTIVE = "float_service_active"
        private const val KEY_MINI_CPU_FREQ = "mini_show_cpu_freq"
        private const val KEY_MINI_GPU_FREQ = "mini_show_gpu_freq"
        // Service polls follow the user-selected refresh interval
        // (see RefreshIntervalProvider). Both FPS and system metrics share the
        // same cadence; FPS oversampling at 500 ms is no longer hard-coded.
        private const val KEY_DARK_MODE = "dark_mode"
        private const val KEY_TEMP_EXTENDED = "temp_extended_categories"
        private const val KEY_MINI_NET_SPEED = "mini_show_net_speed"
        private const val KEY_MINI_NET_SPEED_MODE = "mini_net_speed_mode"
        private const val KEY_LOAD_MONITOR_COMPACT = "load_monitor_compact"
        // Mini-monitor placement: anchor edge (0=TOP default, 1=BOTTOM) +
        // vertical offset from that edge, stored in dp so it survives density
        // changes. Lets notch / cutout users nudge it clear of the camera.
        const val KEY_MINI_VERTICAL_ANCHOR = "mini_vertical_anchor"
        const val KEY_MINI_Y_OFFSET_DP = "mini_y_offset_dp"
        /** FPS shown with one decimal (true) or as a whole number. Set from the app's float settings. */
        const val KEY_MINI_FPS_DECIMAL = "mini_fps_decimal"
        const val KEY_FPS_RECORDER_DECIMAL = "fps_recorder_decimal"
        const val KEY_FLOAT_ALPHA_NORMAL = "float_alpha_normal"
        const val KEY_FLOAT_ALPHA_PINNED = "float_alpha_pinned"
        const val DEFAULT_FLOAT_ALPHA_NORMAL = 0.83f
        const val DEFAULT_FLOAT_ALPHA_PINNED = 0.65f

        // Matches the Android ps USER column `u<id>_a<appId>`.
        private val androidUserIdRegex = Regex("^u(\\d+)_")

        /**
         * Daemon subsystems needed for the given open overlay types. The
         * baseline always covers the live notification (foreground app, CPU
         * and battery temperature) and the home-screen widget pushes (CPU
         * load, memory); only GPU, FPS and process sampling depend on which
         * overlays are up.
         */
        internal fun daemonInterestFor(types: Set<String>): Set<String> = buildSet {
            add(DaemonInterest.FOCUS)
            add(DaemonInterest.THERMAL)
            add(DaemonInterest.BATT)
            add(DaemonInterest.CPU)
            add(DaemonInterest.MEM)
            if (TYPE_LOAD in types || TYPE_MINI in types) add(DaemonInterest.GPU)
            if (TYPE_FPS in types || TYPE_MINI in types) add(DaemonInterest.FPS)
            if (TYPE_PROCESS in types || TYPE_THREAD in types) add(DaemonInterest.PROC)
        }

        fun startIntent(context: Context): Intent =
            Intent(context, FloatMonitorService::class.java).apply { action = ACTION_START }

        fun stopIntent(context: Context): Intent =
            Intent(context, FloatMonitorService::class.java).apply { action = ACTION_STOP }

        fun addMonitorIntent(context: Context, monitorType: String): Intent =
            Intent(context, FloatMonitorService::class.java).apply {
                action = ACTION_ADD_MONITOR
                putExtra(EXTRA_MONITOR_TYPE, monitorType)
            }

        fun showPanelIntent(context: Context): Intent =
            Intent(context, FloatMonitorService::class.java).apply { action = ACTION_SHOW_PANEL }

        fun removeMonitorIntent(context: Context, monitorType: String): Intent =
            Intent(context, FloatMonitorService::class.java).apply {
                action = ACTION_REMOVE_MONITOR
                putExtra(EXTRA_MONITOR_TYPE, monitorType)
            }

        /** Apply a saved preset (see FloatPresetStore). Send via startForegroundService(). */
        fun applyPresetIntent(context: Context, presetId: String): Intent =
            Intent(context, FloatMonitorService::class.java).apply {
                action = ACTION_APPLY_PRESET
                putExtra(EXTRA_PRESET_ID, presetId)
            }

    }

    @Inject lateinit var cpuDataSource: CpuDataSource
    @Inject lateinit var gpuDataSource: GpuDataSource
    @Inject lateinit var batteryDataSource: BatteryDataSource
    @Inject lateinit var thermalDataSource: ThermalDataSource
    @Inject lateinit var fpsDataSource: FpsDataSource
    @Inject lateinit var appInfoResolver: AppInfoResolver
    @Inject lateinit var permissionManager: PermissionManager
    @Inject lateinit var aggregatedMonitorDataSource: AggregatedMonitorDataSource
    @Inject lateinit var fpsRecordingManager: com.cloudorz.openmonitor.core.data.datasource.FpsRecordingManager
    @Inject lateinit var foregroundAppDataSource: ForegroundAppDataSource
    @Inject lateinit var networkDataSource: com.cloudorz.openmonitor.core.data.datasource.NetworkDataSource
    @Inject lateinit var thermalRepository: com.cloudorz.openmonitor.core.data.repository.ThermalRepository
    @Inject lateinit var processRepository: com.cloudorz.openmonitor.core.data.repository.ProcessRepository
    @Inject lateinit var daemonClient: com.cloudorz.openmonitor.core.data.ipc.DaemonClient
    @Inject lateinit var monitorLauncher: com.cloudorz.openmonitor.core.data.ipc.MonitorLauncher
    @Inject lateinit var monitorDataSource: com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
    @Inject lateinit var refreshIntervalProvider: com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
    @Inject lateinit var screenStateTracker: ScreenStateTracker
    @Inject lateinit var alertSettingsRepository: AlertSettingsRepository
    @Inject lateinit var thermalStatusDataSource: ThermalStatusDataSource
    @Inject lateinit var cpuThrottleReader: CpuThrottleReader
    @Inject lateinit var floatPresetStore: FloatPresetStore

    private lateinit var floatWindowManager: FloatWindowManager
    private var restoreJob: Job? = null
    private val dataCollectionJobs = mutableMapOf<String, Job>()

    // Unified metrics collection: single polling loop → single atomic StateFlow update.
    // FPS (500ms) and system metrics (1000ms) are collected in the same loop and emitted
    // together so that all composable values refresh in a single recomposition.
    private var metricsJob: Job? = null
    private var metricsNeedsFps = false
    private var metricsNeedsSystem = false

    // Refreshes the FGS notification (foreground app title + temp line).
    private var notificationJob: Job? = null

    // Thermal / battery alerts. Evaluated on the notification tick, i.e.
    // only while this foreground service (monitoring) is alive — there is
    // deliberately no separate always-on watcher.
    private val alertEvaluator = AlertEvaluator()
    private val alertNotifier by lazy { AlertNotifier(this) }
    private var alertFlashJob: Job? = null
    /** package → is a game; package categories don't change while we run. */
    private val gamePackageCache = HashMap<String, Boolean>()
    /** True once [startFloatService] ran in this instance (overlay state loaded). */
    private var floatStarted = false
    // Per-app preset auto-switch: polling loop, its debounce state machine,
    // and the layout captured before the first automatic switch (restored on
    // leaving the mapped app unless a default preset is configured). Both are
    // mirrored into FloatPresetStore and seeded back here on first use, so a
    // restart while a mapped app is in front doesn't capture the preset as
    // the baseline.
    private var autoSwitchJob: Job? = null
    private var autoSwitchBaseline: FloatPreset? = null
    private val autoSwitcher by lazy {
        FloatPresetAutoSwitcher(ignoredPackages = setOf(packageName, "com.android.systemui")).also { switcher ->
            floatPresetStore.loadAutoSwitchState()?.let { state ->
                switcher.restoreActive(state.activePresetId)
                autoSwitchBaseline = state.baseline
            }
        }
    }

    /** One process-overlay row: an app (all its processes summed) or a native process. */
    @Immutable
    data class FloatProcessItem(
        /** "app-<pkg>" / "proc-<pid>" — stable LazyColumn key. */
        val key: String,
        /** Main process (or lowest pid) — selection identity. */
        val pid: Int,
        val pids: List<Int>,
        val name: String,
        val packageName: String,
        val cpuPercent: Double,
    )

    @Immutable
    data class FloatMetrics(
        val cpuLoad: Double? = null,
        val gpuLoad: Double? = null,
        val memUsed: Double? = null,
        val batteryLevel: Int = 0,
        val cpuTemp: Double? = null,
        val gpuTemp: Double? = null,
        val currentFps: Double? = null,
        val currentMa: Int? = null,
        val cpuCoreLoads: List<Double>? = null,
        val cpuCoreFreqs: List<Int>? = null,
        /** Per-core measured cycles/sec (PMU, else residency/estimate; -1 = no reading).
         *  Unlike scaling_cur_freq, which is shared by a whole cluster. */
        val cpuCoreCycles: List<Long>? = null,
        val gpuFreqMhz: Int? = null,
        val ddrFreqMbps: Int? = null,
        val batteryTemp: Double? = null,
        val batteryVoltage: Double = 0.0,
        val memTotalMB: Double = 0.0,
        val memUsedMB: Double = 0.0,
        /** RAM + swap in use as % of RAM (can exceed 100). `null` without swap / daemon data. */
        val memVirtualUsed: Double? = null,
        val netRxSpeed: Long = 0L,
        val netTxSpeed: Long = 0L,
    )

    val metrics = MutableStateFlow(FloatMetrics())
    val thermalZones = MutableStateFlow<List<ThermalZone>>(emptyList())
    val topProcesses = MutableStateFlow<List<FloatProcessItem>>(emptyList())
    val topThreads = MutableStateFlow<List<ThreadInfo>>(emptyList())
    val isThreadLoaded = MutableStateFlow(false)
    /** Thread overlay target as "Label versionName" (see [appTitle]). */
    val foregroundApp = MutableStateFlow("")
    val hasShellAccess = MutableStateFlow(false)
    val hasRootAccess = MutableStateFlow(false)
    val activeMonitorIds = MutableStateFlow<Set<String>>(emptySet())

    // Interactive process float state
    val processFilterMode = MutableStateFlow(ProcessFilterMode.ALL)
    val selectedProcessPid = MutableStateFlow<Int?>(null)
    val processMinimized = MutableStateFlow(false)
    val processLocked = MutableStateFlow(false)
    val processAppIcons = MutableStateFlow<Map<String, Bitmap?>>(emptyMap())
    // Interactive thread float state (mirrors process-float interaction surface)
    val threadMinimized = MutableStateFlow(false)
    val threadLocked = MutableStateFlow(false)
    val fpsInteracting = MutableStateFlow(false)
    val fpsShowDurationMenu = MutableStateFlow(false)
    val fpsRecordingState get() = fpsRecordingManager.state
    val fpsRecordingInfo get() = fpsRecordingManager.info
    private var fpsInteractionJob: Job? = null
    private var fpsDurationMenuJob: Job? = null
    val loadMonitorCompact = MutableStateFlow(true)
    /** Alpha applied when a window is NOT in a pinned/locked state. */
    val floatAlphaNormal = MutableStateFlow(DEFAULT_FLOAT_ALPHA_NORMAL)
    /** Alpha applied when a window is pinned/locked (process/thread). Other
     *  overlays without a pin concept fall back to [floatAlphaNormal]. */
    val floatAlphaPinned = MutableStateFlow(DEFAULT_FLOAT_ALPHA_PINNED)

    data class ClusterInfo(
        val coreIndices: List<Int>,
        val name: String?,
        val maxFreqKHz: Long = 0L,
        /** Single-letter role derived from max-freq ordering: L/M, P/G/S, etc. */
        val role: String = "",
    )
    val cpuClusters = MutableStateFlow<List<ClusterInfo>>(emptyList())
    val miniShowCpuFreq = MutableStateFlow(false)
    val miniShowGpuFreq = MutableStateFlow(false)
    val tempShowExtended = MutableStateFlow(false)
    val miniShowNetSpeed = MutableStateFlow(false)
    val miniFpsDecimal = MutableStateFlow(true)
    val fpsRecorderDecimal = MutableStateFlow(true)
    val miniNetSpeedMode = MutableStateFlow(0) // 0=combined, 1=split
    // Dark theme for float windows: considers app pref (0=system,1=light,2=dark) + system config
    val floatDarkTheme = MutableStateFlow(false)
    private var prefChangeListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun onMiniCpuFreqToggle() {
        val newVal = !miniShowCpuFreq.value
        miniShowCpuFreq.value = newVal
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { putBoolean(KEY_MINI_CPU_FREQ, newVal) }
    }

    fun onMiniGpuFreqToggle() {
        val newVal = !miniShowGpuFreq.value
        miniShowGpuFreq.value = newVal
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { putBoolean(KEY_MINI_GPU_FREQ, newVal) }
    }

    fun onMiniNetSpeedToggle() {
        val newVal = !miniShowNetSpeed.value
        miniShowNetSpeed.value = newVal
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { putBoolean(KEY_MINI_NET_SPEED, newVal) }
    }

    fun onMiniNetSpeedModeToggle() {
        val newMode = if (miniNetSpeedMode.value == 0) 1 else 0
        miniNetSpeedMode.value = newMode
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { putInt(KEY_MINI_NET_SPEED_MODE, newMode) }
    }

    fun onTempExtendedToggle() {
        val newVal = !tempShowExtended.value
        tempShowExtended.value = newVal
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { putBoolean(KEY_TEMP_EXTENDED, newVal) }
        lifecycleScope.launch {
            delay(50)
            floatWindowManager.refreshWindowLayout(TYPE_TEMPERATURE)
        }
    }

    fun onLoadMonitorModeToggle() {
        val next = !loadMonitorCompact.value
        loadMonitorCompact.value = next
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit { putBoolean(KEY_LOAD_MONITOR_COMPACT, next) }
        lifecycleScope.launch {
            delay(50)
            floatWindowManager.refreshWindowLayout(TYPE_LOAD)
        }
    }

    fun onProcessMinimizeToggle() {
        val nowMinimized = !processMinimized.value
        processMinimized.value = nowMinimized
        // Only the header row is a drag handle when expanded, so touches on the
        // LazyColumn go to list scrolling instead of window drag. When minimized,
        // the whole compact view is draggable.
        floatWindowManager.setWindowDragHandleHeightDp(TYPE_PROCESS, if (nowMinimized) null else 28)
        // Overlay windows with WRAP_CONTENT may not auto-resize when Compose content changes.
        // Post a relayout after Compose recomposes to force the window to remeasure.
        lifecycleScope.launch {
            delay(50)
            floatWindowManager.refreshWindowLayout(TYPE_PROCESS)
        }
    }

    fun onProcessLockToggle() {
        val newLocked = !processLocked.value
        processLocked.value = newLocked
        floatWindowManager.setWindowLocked(TYPE_PROCESS, newLocked)
        floatWindowManager.setWindowTouchable(TYPE_PROCESS, !newLocked)
        floatWindowManager.setWindowAlpha(TYPE_PROCESS, effectiveAlphaFor(TYPE_PROCESS))
        if (newLocked) showPinCompanion(TYPE_PROCESS) else hidePinCompanion(TYPE_PROCESS)
    }

    fun onProcessClose() {
        noteManualLayoutChange()
        removeMonitor(TYPE_PROCESS)
    }

    fun moveProcessWindow(dx: Float, dy: Float) {
        if (processLocked.value) return
        val pos = floatWindowManager.getWindowPosition(TYPE_PROCESS) ?: return
        floatWindowManager.updateWindowPositionBounded(TYPE_PROCESS, pos.first + dx.toInt(), pos.second + dy.toInt())
    }

    fun saveProcessWindowPosition() {
        floatWindowManager.saveWindowPosition(TYPE_PROCESS)
    }

    fun onProcessTapped(process: FloatProcessItem) {
        selectedProcessPid.value = if (selectedProcessPid.value == process.pid) null else process.pid
    }

    fun onProcessKill(process: FloatProcessItem) {
        lifecycleScope.launch(Dispatchers.IO) {
            process.pids.forEach { processRepository.killProcess(it) }
        }
    }

    fun onProcessFilterToggle() {
        processFilterMode.value = when (processFilterMode.value) {
            ProcessFilterMode.ALL -> ProcessFilterMode.APP_ONLY
            ProcessFilterMode.APP_ONLY -> ProcessFilterMode.ALL
        }
    }

    fun onThreadMinimizeToggle() {
        val nowMinimized = !threadMinimized.value
        threadMinimized.value = nowMinimized
        // Expanded thread window has a taller non-list header (title + fg app + column header).
        floatWindowManager.setWindowDragHandleHeightDp(TYPE_THREAD, if (nowMinimized) null else 52)
        lifecycleScope.launch {
            delay(50)
            floatWindowManager.refreshWindowLayout(TYPE_THREAD)
        }
    }

    fun onThreadLockToggle() {
        val newLocked = !threadLocked.value
        threadLocked.value = newLocked
        floatWindowManager.setWindowLocked(TYPE_THREAD, newLocked)
        floatWindowManager.setWindowTouchable(TYPE_THREAD, !newLocked)
        floatWindowManager.setWindowAlpha(TYPE_THREAD, effectiveAlphaFor(TYPE_THREAD))
        if (newLocked) showPinCompanion(TYPE_THREAD) else hidePinCompanion(TYPE_THREAD)
    }

    /**
     * Windows the alpha settings apply to. Includes pinnable overlays
     * (process/thread) as well as non-pinnable ones (load/temperature/
     * control panel). For non-pinnable types the "pinned" alpha is never
     * used — they always resolve to [floatAlphaNormal].
     */
    private val alphaManagedTypes = listOf(
        TYPE_LOAD,
        TYPE_TEMPERATURE,
        TYPE_PROCESS,
        TYPE_THREAD,
        CONTROL_PANEL_ID,
    )

    /** Resolve the alpha a given window should currently be showing. */
    fun effectiveAlphaFor(id: String): Float {
        val pinned = when (id) {
            TYPE_PROCESS -> processLocked.value
            TYPE_THREAD -> threadLocked.value
            else -> false
        }
        return if (pinned) floatAlphaPinned.value else floatAlphaNormal.value
    }

    /** Re-apply the current alpha to every managed window that's alive. */
    private fun applyAlphaToAllWindows() {
        alphaManagedTypes.forEach { id ->
            floatWindowManager.setWindowAlpha(id, effectiveAlphaFor(id))
        }
    }

    private fun miniAnchorBottom(): Boolean =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(KEY_MINI_VERTICAL_ANCHOR, 0) == 1

    private fun miniYOffsetPx(): Int {
        val dp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(KEY_MINI_Y_OFFSET_DP, 0)
        return (dp * resources.displayMetrics.density).toInt()
    }

    /** Push the user's anchor + offset onto the live mini window (no-op when not shown). */
    private fun applyMiniPosition() {
        floatWindowManager.updateWindowVerticalAnchor(TYPE_MINI, miniAnchorBottom(), miniYOffsetPx())
    }

    fun onThreadClose() {
        noteManualLayoutChange()
        removeMonitor(TYPE_THREAD)
    }

    private fun pinCompanionId(mainType: String): String = "_${mainType}_pin"

    private fun showPinCompanion(mainType: String) {
        val companionId = pinCompanionId(mainType)
        val isProcess = mainType == TYPE_PROCESS
        val onUnpin: () -> Unit = if (isProcess) {
            { onProcessLockToggle() }
        } else {
            { onThreadLockToggle() }
        }
        val minimized = if (isProcess) processMinimized else threadMinimized
        // Pass linkedTo so the companion inherits master's flags/gravity/cutout-mode and
        // stays pinned through rotation and status-bar show/hide transitions.
        floatWindowManager.addWindow(
            id = companionId,
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            draggable = false,
            layoutInScreen = true,
            linkedTo = mainType,
            onClick = onUnpin,
            darkTheme = floatDarkTheme,
        ) {
            val mini by minimized.collectAsState()
            FloatPinCompanionContent(isProcess = isProcess, minimized = mini)
        }
    }

    private fun hidePinCompanion(mainType: String) {
        floatWindowManager.removeWindow(pinCompanionId(mainType), immediate = true)
    }

    fun showControlPanel() {
        if (floatWindowManager.isWindowActive(CONTROL_PANEL_ID)) {
            dismissControlPanel()
            return
        }

        val service = this

        // Backdrop: full-screen, semi-transparent, clicking dismisses
        floatWindowManager.addWindow(
            id = CONTROL_PANEL_BACKDROP_ID,
            width = WindowManager.LayoutParams.MATCH_PARENT,
            height = WindowManager.LayoutParams.MATCH_PARENT,
            x = 0, y = 0,
            draggable = false,
            onClick = { dismissControlPanel() },
        ) {
            FloatControlPanelBackdropContent()
        }

        // Update active monitor IDs for the panel to observe
        updateActiveMonitorIds()

        // Control panel: screen center, not draggable
        floatWindowManager.addWindow(
            id = CONTROL_PANEL_ID,
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            centerHorizontal = true,
            centerVertical = true,
            draggable = false,
            onClick = { /* absorb clicks so they don't pass to backdrop */ },
            darkTheme = floatDarkTheme,
            alpha = effectiveAlphaFor(CONTROL_PANEL_ID),
        ) {
            FloatControlPanelContent(service)
        }
    }

    fun dismissControlPanel() {
        floatWindowManager.removeWindow(CONTROL_PANEL_ID)
        floatWindowManager.removeWindow(CONTROL_PANEL_BACKDROP_ID)
        // If the user emptied every monitor from the panel, the service has
        // nothing left to show once the panel closes — shut it down.
        stopIfNothingLeft()
    }

    fun toggleMonitorFromPanel(type: String) {
        noteManualLayoutChange()
        if (floatWindowManager.isWindowActive(type)) {
            removeMonitor(type)
        } else {
            addMonitor(type)
        }
        updateActiveMonitorIds()
    }

    private fun updateActiveMonitorIds() {
        activeMonitorIds.value = floatWindowManager.getActiveWindowIds()
            .filter { !it.startsWith("_") }
            .toSet()
    }

    fun onFpsWindowClick() {
        when (fpsRecordingManager.state.value) {
            com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.IDLE -> {
                // Toggle duration menu
                val show = !fpsShowDurationMenu.value
                fpsShowDurationMenu.value = show
                fpsDurationMenuJob?.cancel()
                if (show) {
                    // Auto-hide after 5s
                    fpsDurationMenuJob = lifecycleScope.launch {
                        delay(5000)
                        fpsShowDurationMenu.value = false
                    }
                }
            }
            com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.COUNTDOWN -> {
                fpsRecordingManager.stopRecording()
                fpsShowDurationMenu.value = false
            }
            com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.RECORDING -> {
                fpsRecordingManager.stopRecording()
                fpsShowDurationMenu.value = false
            }
        }
    }

    fun onFpsDurationSelected(minutes: Int) {
        fpsShowDurationMenu.value = false
        fpsDurationMenuJob?.cancel()
        fpsRecordingManager.startRecording(minutes * 60)
    }

    override fun onCreate() {
        super.onCreate()
        floatWindowManager = FloatWindowManager(this)
        createNotificationChannel()
        updateShellAccess()
        floatDarkTheme.value = computeFloatIsDark()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            when (key) {
                KEY_DARK_MODE -> floatDarkTheme.value = computeFloatIsDark()
                KEY_FLOAT_ALPHA_NORMAL -> {
                    floatAlphaNormal.value = p.getFloat(KEY_FLOAT_ALPHA_NORMAL, DEFAULT_FLOAT_ALPHA_NORMAL)
                    applyAlphaToAllWindows()
                }
                KEY_FLOAT_ALPHA_PINNED -> {
                    floatAlphaPinned.value = p.getFloat(KEY_FLOAT_ALPHA_PINNED, DEFAULT_FLOAT_ALPHA_PINNED)
                    applyAlphaToAllWindows()
                }
                KEY_MINI_VERTICAL_ANCHOR, KEY_MINI_Y_OFFSET_DP -> applyMiniPosition()
                KEY_MINI_FPS_DECIMAL -> miniFpsDecimal.value = p.getBoolean(KEY_MINI_FPS_DECIMAL, true)
                KEY_FPS_RECORDER_DECIMAL -> fpsRecorderDecimal.value = p.getBoolean(KEY_FPS_RECORDER_DECIMAL, true)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
        loadCpuClusters()
    }

    private fun loadCpuClusters() {
        lifecycleScope.launch {
            try {
                val status = cpuDataSource.getStaticStatus()
                // Assign a single-letter role by max-freq tier, so a thread's
                // last-scheduled CPU can be mapped to L/M or P/G/S regardless
                // of whether MIDR decoded distinct microarch names.
                // Secondary sort key (core count asc) handles rare ties.
                val sortedForRoles = status.clusters
                    .sortedWith(compareByDescending<CpuClusterStatus> { it.maxFreqKHz }
                        .thenBy { it.coreIndices.size })
                val roleLetters = when (status.clusters.size) {
                    0, 1 -> listOf("")
                    2 -> listOf("L", "M")
                    3 -> listOf("P", "G", "S")
                    else -> List(status.clusters.size) { i ->
                        when (i) {
                            0 -> "P"
                            status.clusters.size - 1 -> "S"
                            else -> "G$i"
                        }
                    }
                }
                val roleByClusterIdx = sortedForRoles.mapIndexed { rank, c ->
                    c.clusterIndex to (roleLetters.getOrElse(rank) { "" })
                }.toMap()

                cpuClusters.value = status.clusters.map { cluster ->
                    val archName = cluster.coreIndices.firstNotNullOfOrNull { idx ->
                        status.cores.getOrNull(idx)?.microarchName
                    }
                    ClusterInfo(
                        coreIndices = cluster.coreIndices,
                        name = archName,
                        maxFreqKHz = cluster.maxFreqKHz,
                        role = roleByClusterIdx[cluster.clusterIndex].orEmpty(),
                    )
                }
            } catch (e: Exception) {
                Log.d("OM-FloatService", "cluster load failed", e)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        floatDarkTheme.value = computeFloatIsDark()
        // Rotation re-lays out overlays at different times; the insets callback may fire
        // before the window server has committed the new metrics. Run a couple of delayed
        // passes so pinned companions catch up with their master in every scenario
        // (portrait↔landscape, immersive-mode toggle mid-rotation).
        lifecycleScope.launch {
            delay(80)
            floatWindowManager.ensureWindowsWithinBounds()
            delay(240)
            floatWindowManager.ensureWindowsWithinBounds()
        }
    }

    private fun computeFloatIsDark(): Boolean {
        val pref = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(KEY_DARK_MODE, 0)
        return when (pref) {
            1 -> false
            2 -> true
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun updateShellAccess() {
        val mode = permissionManager.currentMode.value
        hasShellAccess.value = mode == PrivilegeMode.ROOT ||
            mode == PrivilegeMode.ADB ||
            mode == PrivilegeMode.SHIZUKU
        hasRootAccess.value = mode == PrivilegeMode.ROOT
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // Every caller reaches us via startForegroundService(), so Android 8+
        // demands startForeground() within ~5s on EVERY entry — including an
        // ADD/REMOVE/SHOW_PANEL action that cold-started the process, and a
        // START_STICKY redelivery with a null intent. Promote unconditionally and
        // idempotently here; stopFloatService() tears the notification back down.
        // Skipping this throws
        // ForegroundServiceDidNotStartInTimeException.
        promoteToForeground()

        when (intent?.action) {
            null -> {
                // START_STICKY recreation after the process was killed: restore
                // from persisted state, otherwise we'd sit in the foreground with
                // a notification and no overlays (which also hides the death from
                // the daemon watchdog, since the process is alive again).
                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val saved = prefs.getStringSet(KEY_ENABLED_MONITORS, emptySet()).orEmpty()
                if (prefs.getBoolean(KEY_SERVICE_ACTIVE, false) && saved.isNotEmpty() &&
                    Settings.canDrawOverlays(this)
                ) {
                    startFloatService(fromStickyRestart = true)
                } else {
                    stopWithoutClearingState()
                }
            }
            ACTION_START -> startFloatService()
            ACTION_STOP -> stopFloatService()
            ACTION_ADD_MONITOR -> {
                val type = intent.getStringExtra(EXTRA_MONITOR_TYPE) ?: return START_STICKY
                // FloatMonitorViewModel re-sends ADD for already-open monitors
                // when its screen opens; only a real change is a manual override.
                if (!floatWindowManager.isWindowActive(type)) noteManualLayoutChange()
                addMonitor(type)
            }
            ACTION_REMOVE_MONITOR -> {
                val type = intent.getStringExtra(EXTRA_MONITOR_TYPE) ?: return START_STICKY
                if (floatWindowManager.isWindowActive(type)) noteManualLayoutChange()
                removeMonitor(type)
            }
            ACTION_SHOW_PANEL -> {
                showControlPanel()
            }
            ACTION_APPLY_PRESET -> {
                val id = intent.getStringExtra(EXTRA_PRESET_ID) ?: return START_STICKY
                val preset = floatPresetStore.config.value.preset(id)
                if (preset == null) {
                    // Deleted in the meantime; don't sit in the foreground with nothing to show.
                    if (!floatStarted) stopWithoutClearingState()
                    return START_STICKY
                }
                // A hand-picked preset wins over auto-switch: no revert when the current app is left.
                noteManualLayoutChange()
                applyPreset(preset)
            }
        }

        return START_STICKY
    }

    /** Guards against re-registering [configCallback] on every ACTION_START
     *  (tile / FPS / float VM all re-send START while we're already alive);
     *  without it every rotation fired N leaked callbacks. */
    private var configCallbackRegistered = false

    private fun registerConfigCallbackOnce() {
        if (configCallbackRegistered) return
        applicationContext.registerComponentCallbacks(configCallback)
        configCallbackRegistered = true
    }

    /** 监听配置变化（屏幕旋转），确保悬浮窗不被系统栏遮挡 */
    private val configCallback = object : android.content.ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            // 延迟让 WindowManager metrics 更新完成
            lifecycleScope.launch {
                delay(350)
                floatWindowManager.ensureWindowsWithinBounds()
            }
        }
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {}
    }

    /** Idempotent foreground promotion. Calling it repeatedly only refreshes the
     *  notification, so it is safe to invoke on every onStartCommand. */
    @android.annotation.SuppressLint("InlinedApi")
    private fun promoteToForeground() {
        startForeground(
            NOTIFICATION_ID,
            buildMinimalNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        ensureNotificationJob()
    }

    private fun startFloatService(fromStickyRestart: Boolean = false) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        miniShowCpuFreq.value = prefs.getBoolean(KEY_MINI_CPU_FREQ, false)
        miniShowGpuFreq.value = prefs.getBoolean(KEY_MINI_GPU_FREQ, false)
        tempShowExtended.value = prefs.getBoolean(KEY_TEMP_EXTENDED, false)
        miniShowNetSpeed.value = prefs.getBoolean(KEY_MINI_NET_SPEED, false)
        miniNetSpeedMode.value = prefs.getInt(KEY_MINI_NET_SPEED_MODE, 0)
        miniFpsDecimal.value = prefs.getBoolean(KEY_MINI_FPS_DECIMAL, true)
        fpsRecorderDecimal.value = prefs.getBoolean(KEY_FPS_RECORDER_DECIMAL, true)
        loadMonitorCompact.value = prefs.getBoolean(KEY_LOAD_MONITOR_COMPACT, true)
        floatAlphaNormal.value = prefs.getFloat(KEY_FLOAT_ALPHA_NORMAL, DEFAULT_FLOAT_ALPHA_NORMAL)
        floatAlphaPinned.value = prefs.getFloat(KEY_FLOAT_ALPHA_PINNED, DEFAULT_FLOAT_ALPHA_PINNED)
        prefs.edit { putBoolean(KEY_SERVICE_ACTIVE, true) }
        floatStarted = true

        registerConfigCallbackOnce()
        ensureAutoSwitchJob()

        // Foreground promotion already happened at the top of onStartCommand.
        // Battery archival moved to the Rust daemon (`om-batt` thread) so
        // sampling keeps running whether or not the app / float service is
        // alive. See `daemon-rust/src/battery/mod.rs`.

        restoreJob?.cancel()
        restoreJob = lifecycleScope.launch {
            // Daemon watchdog restart case: the app process was killed, so
            // the service now runs in a fresh process with an unconnected
            // DaemonClient. Without this, collectSnapshot() falls into the
            // BASIC fallback and every overlay shows zeros until the user
            // opens the app. ensureRunning() is idempotent — if the
            // daemon is already up it just connects and returns.
            monitorLauncher.ensureRunning()
            restoreMonitors()
            // A sticky restart that brought back no window must not linger as a
            // foreground zombie. Only on this path: an explicit ACTION_START is
            // usually followed by ADD_MONITOR / SHOW_PANEL, which we'd race.
            if (fromStickyRestart &&
                floatWindowManager.getActiveWindowIds().none { !it.startsWith("_") }
            ) {
                stopWithoutClearingState()
            }
        }
    }

    /** Tears down the foreground service but keeps KEY_SERVICE_ACTIVE and
     *  KEY_ENABLED_MONITORS, so a later ACTION_START / boot can still restore. */
    private fun stopWithoutClearingState() {
        restoreJob?.cancel()
        autoSwitchJob?.cancel()
        autoSwitchJob = null
        notificationJob?.cancel()
        notificationJob = null
        daemonClient.setInterest(DaemonInterest.OWNER_FLOAT, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun getShowPanelPendingIntent(): PendingIntent {
        val showPanelIntent = Intent(this, FloatMonitorService::class.java)
            .setAction(ACTION_SHOW_PANEL)
        return PendingIntent.getService(
            this, 0, showPanelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildMinimalNotification(
        title: String = getString(R.string.float_channel_name),
        text: String? = null,
    ): Notification {
        val pendingIntent = getShowPanelPendingIntent()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .apply { text?.let { setContentText(it) } }
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    /** Keeps the FGS notification live: title = current foreground app label,
     *  text = "CPU x.x℃ | Battery y.y℃". Fixed slow cadence, and notify()
     *  only fires when the rendered content actually changed, so an idle
     *  device stops touching SystemUI entirely. */
    private fun ensureNotificationJob() {
        if (notificationJob?.isActive == true) return
        notificationJob = lifecycleScope.launch {
            var lastShown: Pair<String, String>? = null
            var lastWidgetPush = 0L
            while (isActive) {
                var snapshot: MonitorSnapshot? = null
                var fgPackage: String? = null
                try {
                    fgPackage = resolveForegroundPackage()
                    // Independent fetch because the metrics loop only runs
                    // while LOAD/MINI/FPS overlays are up.
                    val snap = aggregatedMonitorDataSource.collectSnapshot()
                    snapshot = snap
                    val content = buildLiveNotificationContent(snap, fgPackage)
                    if (content != lastShown) {
                        lastShown = content
                        notifyLiveNotification(content.first, content.second)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "notification refresh failed", e)
                }
                if (snapshot != null) {
                    try {
                        evaluateAlerts(snapshot, fgPackage)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "alert evaluation failed", e)
                    }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastWidgetPush >= WIDGET_UPDATE_INTERVAL_MS) {
                    lastWidgetPush = now
                    pushWidgetRefresh()
                }
                // Screen off: neither the notification nor a widget is
                // visible, so tick slowly until the screen comes back.
                screenAwareDelay(NOTIF_UPDATE_INTERVAL_MS, screenStateTracker.interactive)
            }
        }
    }

    /** Asks the home-screen widget (if any is placed) to re-read the daemon snapshot. */
    private fun pushWidgetRefresh() {
        try {
            val component = ComponentName(packageName, WIDGET_PROVIDER_CLASS)
            val ids = AppWidgetManager.getInstance(this).getAppWidgetIds(component)
            if (ids.isEmpty()) return
            sendBroadcast(Intent(WIDGET_ACTION_REFRESH).setComponent(component))
        } catch (e: Exception) {
            Log.d(TAG, "widget refresh push failed", e)
        }
    }

    /** Foreground app via the cheap paths only (daemon focus cache, then
     *  UsageStats). getForegroundAppPid() would also pull the full process
     *  list, which is overkill for a notification title / game check. */
    private suspend fun resolveForegroundPackage(): String? =
        monitorDataSource.latestForegroundFocus()?.first
            ?: withContext(Dispatchers.IO) { foregroundAppDataSource.getForegroundPackage() }
                .takeIf { it.isNotEmpty() }

    private suspend fun buildLiveNotificationContent(
        snapshot: MonitorSnapshot,
        fgPackage: String?,
    ): Pair<String, String> {
        val title = fgPackage
            ?.let { pkg -> appInfoResolver.resolveLabel(pkg).ifEmpty { pkg } }
            ?: getString(R.string.float_channel_name)

        // Same source + fallback chain as collectMetrics().
        val batteryTemp = snapshot.batteryTempX10?.let { it / 10.0 }
            ?: batteryDataSource.getBatteryStatus().temperatureCelsius
        val text = getString(
            R.string.float_notif_temps,
            snapshot.cpuTempCelsius.formatNotifTemp(),
            batteryTemp.formatNotifTemp(),
        )
        return title to text
    }

    /**
     * Feeds one sample into [alertEvaluator] and posts whatever fired.
     * Daemon snapshot fields win; framework APIs (BatteryManager sticky
     * broadcast, PowerManager thermal status / headroom, world-readable
     * cpufreq nodes) fill the gaps, so BASIC mode is covered too. Sources a
     * disabled rule would need are not queried.
     */
    private suspend fun evaluateAlerts(snapshot: MonitorSnapshot, fgPackage: String?) {
        val config = alertSettingsRepository.config.value
        if (!config.enabled) {
            alertEvaluator.reset()
            return
        }
        val wantsBattery = config.isRuleActive(AlertRuleType.BATTERY_TEMP) ||
            config.isRuleActive(AlertRuleType.BATTERY_LOW)
        val batteryFallback = if (wantsBattery && (snapshot.batteryTempX10 == null ||
                snapshot.batteryCapacity == null || snapshot.batteryStatusCode == null)
        ) {
            batteryDataSource.getBatteryStatus()
        } else {
            null
        }
        val charging = snapshot.batteryStatusCode
            ?.let { it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL }
            ?: batteryFallback?.let { it.isCharging || it.isFull }
        val gaming = config.isRuleActive(AlertRuleType.BATTERY_LOW) &&
            (fgPackage?.let { isGamePackage(it) } == true ||
                fpsRecordingManager.state.value !=
                com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.IDLE)
        val sample = AlertSample(
            batteryTempC = snapshot.batteryTempX10?.let { it / 10.0 }
                ?: batteryFallback?.temperatureCelsius,
            cpuTempC = snapshot.cpuTempCelsius,
            cpuCapPercent = if (config.isRuleActive(AlertRuleType.CPU_THROTTLED)) {
                cpuThrottleReader.minCapPercent()
            } else {
                null
            },
            batteryLevel = snapshot.batteryCapacity ?: batteryFallback?.capacity?.takeIf { it >= 0 },
            charging = charging,
            gaming = gaming,
            thermalStatus = if (config.isRuleActive(AlertRuleType.THERMAL_STATUS)) {
                snapshot.thermalStatus ?: thermalStatusDataSource.currentStatus()
            } else {
                null
            },
            thermalHeadroom = if (config.isRuleActive(AlertRuleType.THERMAL_HEADROOM)) {
                snapshot.thermalHeadroom ?: thermalStatusDataSource.headroom()
            } else {
                null
            },
        )
        val fired = alertEvaluator.evaluate(config, sample, SystemClock.elapsedRealtime())
        if (fired.isEmpty()) return
        fired.forEach { alertNotifier.notify(it) }
        if (config.overlayFlash) flashAlertOverlay()
    }

    @Suppress("DEPRECATION")
    private fun isGamePackage(pkg: String): Boolean = gamePackageCache.getOrPut(pkg) {
        try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            info.category == ApplicationInfo.CATEGORY_GAME ||
                (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        } catch (_: Exception) {
            false
        }
    }

    /** Pulses a red, touch-through frame over the screen for a moment. */
    private fun flashAlertOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        alertFlashJob?.cancel()
        try {
            floatWindowManager.addWindow(
                id = ALERT_FLASH_ID,
                width = WindowManager.LayoutParams.MATCH_PARENT,
                height = WindowManager.LayoutParams.MATCH_PARENT,
                x = 0,
                y = 0,
                draggable = false,
                layoutInScreen = true,
                alpha = ALERT_FLASH_ALPHA,
            ) {
                AlertFlashContent()
            }
        } catch (e: Exception) {
            Log.w(TAG, "alert flash overlay failed", e)
            return
        }
        alertFlashJob = lifecycleScope.launch {
            delay(ALERT_FLASH_DURATION_MS)
            floatWindowManager.removeWindow(ALERT_FLASH_ID)
        }
    }

    private fun Double?.formatNotifTemp(): String =
        if (this == null) "--" else String.format(Locale.US, "%.1f", this)

    private fun notifyLiveNotification(title: String, text: String) {
        // On 13+ notify() is silently dropped without POST_NOTIFICATIONS; the
        // explicit check keeps lint happy and skips pointless builder work.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildMinimalNotification(title, text))
    }

    private suspend fun restoreMonitors() {
        if (!Settings.canDrawOverlays(this@FloatMonitorService)) {
            Log.e(TAG, "no overlay permission, skipping window restore")
            return
        }
        val savedMonitors = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getStringSet(KEY_ENABLED_MONITORS, emptySet()) ?: emptySet()
        withContext(Dispatchers.Main) {
            for (type in savedMonitors) {
                addMonitor(type)
            }
        }
    }

    private fun stopFloatService() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit {
                putBoolean(KEY_SERVICE_ACTIVE, false)
                putStringSet(KEY_ENABLED_MONITORS, emptySet())
            }

        metricsJob?.cancel()
        metricsJob = null
        notificationJob?.cancel()
        notificationJob = null
        autoSwitchJob?.cancel()
        autoSwitchJob = null
        dataCollectionJobs.values.forEach { it.cancel() }
        dataCollectionJobs.clear()
        floatWindowManager.removeAllWindows()
        daemonClient.setInterest(DaemonInterest.OWNER_FLOAT, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun addMonitor(type: String) {
        if (floatWindowManager.isWindowActive(type)) return

        // LOAD, MINI, and FPS share a unified metrics collection loop
        if (type == TYPE_LOAD || type == TYPE_MINI || type == TYPE_FPS) {
            if (type == TYPE_FPS || type == TYPE_MINI) metricsNeedsFps = true
            if (type == TYPE_LOAD || type == TYPE_MINI) metricsNeedsSystem = true
            ensureMetricsJob()
        } else {
            val job = lifecycleScope.launch {
                collectDataForType(type)
            }
            dataCollectionJobs[type] = job
        }

        // Create floating window (catch BadTokenException to avoid crash loop from watchdog)
        val service = this
        try { when (type) {
            TYPE_LOAD -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    y = 200,
                    onClick = { onLoadMonitorModeToggle() },
                    onDoubleTap = { noteManualLayoutChange(); removeMonitor(type) },
                    darkTheme = floatDarkTheme,
                    alpha = effectiveAlphaFor(type),
                ) {
                    FloatLoadMonitorContent(service)
                }
            }
            TYPE_MINI -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    x = 0,
                    y = miniYOffsetPx(),
                    centerHorizontal = true,
                    draggable = false,
                    aboveStatusBar = true,
                    verticalAnchorBottom = miniAnchorBottom(),
                    darkTheme = MutableStateFlow(true), // 迷你监视器始终深色背景
                ) {
                    FloatMiniMonitorContent(service)
                }
            }
            TYPE_FPS -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    y = 300,
                    onInteraction = { touching ->
                        if (touching) {
                            fpsInteractionJob?.cancel()
                            fpsInteracting.value = true
                        } else {
                            fpsInteractionJob?.cancel()
                            fpsInteractionJob = lifecycleScope.launch {
                                delay(1000)
                                fpsInteracting.value = false
                            }
                        }
                    },
                    onClick = { onFpsWindowClick() },
                    darkTheme = floatDarkTheme,
                ) {
                    FloatFpsContent(service)
                }
            }
            TYPE_TEMPERATURE -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    y = 200,
                    alpha = effectiveAlphaFor(type),
                    onDoubleTap = { noteManualLayoutChange(); removeMonitor(type) },
                    darkTheme = floatDarkTheme,
                ) {
                    FloatTemperatureContent(service, showExtended = service.tempShowExtended.collectAsState().value)
                }
            }
            TYPE_PROCESS -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    y = 200,
                    darkTheme = floatDarkTheme,
                    alpha = effectiveAlphaFor(type),
                ) {
                    FloatProcessContent(service)
                }
                floatWindowManager.setWindowDragHandleHeightDp(type, if (processMinimized.value) null else 28)
            }
            TYPE_THREAD -> {
                floatWindowManager.addWindow(
                    id = type,
                    width = WindowManager.LayoutParams.WRAP_CONTENT,
                    height = WindowManager.LayoutParams.WRAP_CONTENT,
                    y = 200,
                    onDoubleTap = { noteManualLayoutChange(); removeMonitor(type) },
                    darkTheme = floatDarkTheme,
                    alpha = effectiveAlphaFor(type),
                ) {
                    FloatThreadContent(service)
                }
                floatWindowManager.setWindowDragHandleHeightDp(type, if (threadMinimized.value) null else 52)
            }
        } } catch (e: Exception) {
            Log.e(TAG, "addMonitor($type) failed to add window, overlay permission may be revoked", e)
            dataCollectionJobs.remove(type)?.cancel()
            return
        }

        saveEnabledMonitors()
        updateDaemonInterest()
    }

    private fun removeMonitor(type: String) {
        // Stop unified metrics job if no remaining monitors need it
        if (type == TYPE_LOAD || type == TYPE_MINI || type == TYPE_FPS) {
            val remaining = listOf(TYPE_LOAD, TYPE_MINI, TYPE_FPS)
                .filter { it != type && floatWindowManager.isWindowActive(it) }
            metricsNeedsFps = remaining.any { it == TYPE_FPS || it == TYPE_MINI }
            metricsNeedsSystem = remaining.any { it == TYPE_LOAD || it == TYPE_MINI }
            if (!metricsNeedsFps && !metricsNeedsSystem) {
                metricsJob?.cancel()
                metricsJob = null
            }
        }

        dataCollectionJobs.remove(type)?.cancel()
        floatWindowManager.removeWindow(type)
        if (type == TYPE_PROCESS || type == TYPE_THREAD) {
            hidePinCompanion(type)
            when (type) {
                TYPE_PROCESS -> processLocked.value = false
                TYPE_THREAD -> threadLocked.value = false
            }
        }

        saveEnabledMonitors()
        updateDaemonInterest()
        stopIfNothingLeft()
    }

    /**
     * Tell the daemon which collectors the open overlays need, so e.g. a
     * lone CPU/load overlay doesn't keep SurfaceFlinger FPS dumps running.
     * Merged with the main UI's declaration inside [DaemonClient.setInterest].
     */
    private fun updateDaemonInterest() {
        val types = floatWindowManager.getActiveWindowIds().filter { !it.startsWith("_") }.toSet()
        daemonClient.setInterest(DaemonInterest.OWNER_FLOAT, daemonInterestFor(types))
    }

    /**
     * Tear the whole foreground service (and its persistent notification) down
     * once the user has closed the last overlay, so it doesn't linger as a
     * zombie with nothing on screen. Guarded on the control panel being closed:
     * removing the final monitor *from* the panel must keep the service alive so
     * the user can re-add one — the service then stops when the panel is
     * dismissed (see [dismissControlPanel]).
     */
    private fun stopIfNothingLeft() {
        val hasRealWindow = floatWindowManager.getActiveWindowIds().any { !it.startsWith("_") }
        val panelOpen = floatWindowManager.isWindowActive(CONTROL_PANEL_ID)
        if (!hasRealWindow && !panelOpen) {
            stopFloatService()
        }
    }

    /**
     * Make the overlay match [preset]: persist it (alpha / mini placement reach
     * live windows through the preference listener), then add and remove
     * windows and move the already-open ones. Before [startFloatService] has
     * run, starting it restores exactly the persisted set instead.
     */
    private fun applyPreset(preset: FloatPreset) {
        if (preset.monitors.isEmpty()) return
        floatPresetStore.writeToSettings(preset)
        if (!floatStarted) {
            startFloatService()
            return
        }
        val desired = preset.monitors
        val active = floatWindowManager.getActiveWindowIds().filterTo(HashSet()) { !it.startsWith("_") }
        // Add before removing: removeMonitor() stops the service once no
        // window is left, which must not happen halfway through a swap.
        // New windows open at the positions just written by writeToSettings().
        for (type in desired - active) addMonitor(type)
        if (desired.none { floatWindowManager.isWindowActive(it) }) {
            // Every add failed (addMonitor swallows BadTokenException, e.g.
            // overlay permission revoked). Removing now would close the last
            // window and stopFloatService() would wipe the saved overlay
            // state; keep what is on screen and re-sync the persisted set.
            Log.e(TAG, "applyPreset(${preset.id}): no preset window could be added, keeping current layout")
            saveEnabledMonitors()
            updateActiveMonitorIds()
            return
        }
        for (type in active - desired) removeMonitor(type)
        for ((type, pos) in preset.positions) {
            if (type in active && type in desired) {
                floatWindowManager.updateWindowPositionBounded(type, pos.x, pos.y)
                floatWindowManager.saveWindowPosition(type)
            }
        }
        floatWindowManager.alignCompanions()
        updateActiveMonitorIds()
    }

    private fun ensureAutoSwitchJob() {
        if (autoSwitchJob?.isActive == true) return
        autoSwitchJob = lifecycleScope.launch {
            while (isActive) {
                val cfg = floatPresetStore.config.value
                if (!cfg.autoSwitchEnabled || cfg.appMappings.isEmpty()) {
                    performAutoSwitch(autoSwitcher.onDisabled(), cfg)
                    delay(AUTO_SWITCH_IDLE_MS)
                    continue
                }
                val pkg = try {
                    currentForegroundPackage()
                } catch (e: Exception) {
                    Log.d(TAG, "auto-switch foreground lookup failed", e)
                    null
                }
                val action = autoSwitcher.onForegroundSample(
                    pkg, SystemClock.elapsedRealtime(), cfg.appMappings, cfg.presetIds,
                )
                performAutoSwitch(action, cfg)
                delay(AUTO_SWITCH_POLL_MS)
            }
        }
    }

    /** Cheap foreground lookup: daemon focus cache, then UsageStats (same chain as the notification). */
    private suspend fun currentForegroundPackage(): String? =
        monitorDataSource.latestForegroundFocus()?.first
            ?: withContext(Dispatchers.IO) { foregroundAppDataSource.getForegroundPackage() }
                .takeIf { it.isNotEmpty() }

    private fun performAutoSwitch(action: FloatPresetAutoSwitcher.Action, cfg: FloatPresetConfig) {
        when (action) {
            FloatPresetAutoSwitcher.Action.None -> Unit
            is FloatPresetAutoSwitcher.Action.Apply -> {
                val preset = cfg.preset(action.presetId) ?: return
                if (action.captureBaseline) {
                    autoSwitchBaseline = floatPresetStore.captureCurrent(AUTO_SWITCH_BASELINE_ID)
                }
                floatPresetStore.saveAutoSwitchState(
                    FloatAutoSwitchState(action.presetId, autoSwitchBaseline),
                )
                Log.i(TAG, "auto-switch: applying preset ${action.presetId}")
                applyPreset(preset)
            }
            FloatPresetAutoSwitcher.Action.Revert -> {
                val target = cfg.preset(cfg.defaultPresetId) ?: autoSwitchBaseline
                autoSwitchBaseline = null
                floatPresetStore.clearAutoSwitchState()
                if (target != null) {
                    Log.i(TAG, "auto-switch: reverting to ${target.id}")
                    applyPreset(target)
                }
            }
        }
    }

    /**
     * The user changed the layout by hand (toggle, close, double-tap, settings
     * switch, preset picked): their choice wins, so leaving the mapped app must
     * not revert it. Not called from addMonitor/removeMonitor themselves —
     * applyPreset() goes through those.
     */
    private fun noteManualLayoutChange() {
        autoSwitcher.onManualOverride()
        autoSwitchBaseline = null
        floatPresetStore.clearAutoSwitchState()
    }

    private fun saveEnabledMonitors() {
        val monitorIds = floatWindowManager.getActiveWindowIds()
            .filter { !it.startsWith("_") }
            .toSet()
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit { putStringSet(KEY_ENABLED_MONITORS, monitorIds) }
    }

    private suspend fun collectDataForType(type: String) {
        // Flow-based streaming: the repositories handle topic toggling
        // internally (on first collector, flip daemon flag on; on cancel,
        // off). We retry on IO failure so a transient daemon disconnect
        // doesn't permanently kill the overlay.
        while (currentCoroutineContext().isActive) {
            try {
                when (type) {
                    TYPE_TEMPERATURE -> collectThermalFlow()
                    TYPE_PROCESS -> collectProcessFlow()
                    TYPE_THREAD -> collectThreadFlow()
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                Log.w(TAG, "collectDataForType($type) failed", e)
            }
            // Brief pause before retrying a broken flow; on clean cancel
            // the `isActive` check above exits first.
            delay(1000L)
        }
    }

    private suspend fun collectThermalFlow() {
        thermalRepository.observeThermalZones().collect { zones ->
            thermalZones.value = zones
        }
    }

    private suspend fun collectProcessFlow() {
        // Filter against the latest daemon list so flipping the All/Apps switch
        // or expanding the window re-renders at once instead of waiting for
        // the next sample. Minimized: skip the work (null).
        combine(processRepository.observeProcessList(), processFilterMode, processMinimized) { list, mode, minimized ->
            if (minimized) null else buildProcessItems(list, mode)
        }.collect { result ->
            if (result == null) return@collect
            topProcesses.value = result

            val iconMap = processAppIcons.value.toMutableMap()
            var changed = false
            result.forEach { item ->
                if (item.packageName.isNotEmpty() && item.packageName !in iconMap) {
                    iconMap[item.packageName] = appInfoResolver.resolveIcon(item.packageName)
                    changed = true
                }
            }
            if (changed) processAppIcons.value = iconMap
        }
    }

    /**
     * Process list: one row per app (its processes' CPU summed) plus,
     * in ALL mode, native processes. Sorted CPU desc, then name — the tie-break
     * keeps the many 0 % rows from reshuffling on every sample. Capped before
     * icons are resolved.
     */
    private fun buildProcessItems(list: List<ProcessInfo>, mode: ProcessFilterMode): List<FloatProcessItem> {
        val apps = list
            .filter { if (mode == ProcessFilterMode.APP_ONLY) it.isUserApp else it.isAndroidApp }
            .groupBy { it.packageName }
            .map { (pkg, procs) ->
                val main = procs.firstOrNull { it.cmdline.substringBefore(' ') == pkg || it.name == pkg }
                    ?: procs.minBy { it.pid }
                FloatProcessItem(
                    key = "app-$pkg",
                    pid = main.pid,
                    pids = procs.map { it.pid },
                    name = procs.firstNotNullOfOrNull { it.appLabel.ifEmpty { null } } ?: main.displayName,
                    packageName = pkg,
                    cpuPercent = procs.sumOf { it.cpuPercent },
                )
            }
        val natives = if (mode == ProcessFilterMode.APP_ONLY) {
            emptyList()
        } else {
            list.filter { !it.isAndroidApp }.map {
                FloatProcessItem("proc-${it.pid}", it.pid, listOf(it.pid), it.displayName, "", it.cpuPercent)
            }
        }
        return (apps + natives)
            .sortedWith(
                compareByDescending<FloatProcessItem> { it.cpuPercent }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.key },
            )
            .take(FLOAT_PROCESS_LIMIT)
    }

    private suspend fun collectThreadFlow() {
        // Poll foreground pid on a timer; when it changes we cancel the
        // current threads subscription and resubscribe via the repo, which
        // toggles the daemon's `threads_pid` topic under the hood.
        var currentJob: Job? = null
        var currentPid: Int? = null
        try {
            while (currentCoroutineContext().isActive) {
                if (!threadMinimized.value) {
                    val fg = getForegroundAppPid()
                    val newPid = fg?.first
                    if (newPid != null && newPid != currentPid) {
                        currentJob?.cancel()
                        currentPid = newPid
                        foregroundApp.value = appTitle(fg.second)
                        currentJob = lifecycleScope.launch {
                            processRepository.observeThreadsForPid(newPid).collect { threads ->
                                // tid tie-break: idle threads keep their order between samples.
                                topThreads.value = threads.sortedWith(
                                    compareByDescending<ThreadInfo> { it.cpuLoadPercent }.thenBy { it.tid },
                                )
                                isThreadLoaded.value = true
                            }
                        }
                    }
                }
                delay(1500L)
            }
        } finally {
            currentJob?.cancel()
        }
    }

    private fun ensureMetricsJob() {
        if (metricsJob?.isActive == true) return
        metricsJob = lifecycleScope.launch {
            while (isActive) {
                try {
                    collectMetrics()
                } catch (e: Exception) {
                    Log.w(TAG, "metrics collection failed", e)
                }
                // Reread per iteration so a settings change takes effect on the
                // next tick without restarting the job. Overlays are invisible
                // with the screen off: slow down until it comes back on.
                screenAwareDelay(refreshIntervalProvider.intervalMs.value, screenStateTracker.interactive)
            }
        }
    }

    private suspend fun collectMetrics() {
        var m = metrics.value

        // FPS: every tick.
        if (metricsNeedsFps) {
            try {
                val data = fpsDataSource.getDaemonFps()
                m = m.copy(
                    currentFps = data?.fps ?: 0.0,
                )
            } catch (e: Exception) {
                Log.w(TAG, "FPS collection failed", e)
            }
        }

        // System metrics: every tick. (Previously gated on `tick % 2 == 0` so
        // they ran half as often as FPS; now both share the same user-chosen
        // interval, so the gate is gone.)
        if (metricsNeedsSystem) {
            try {
                val snapshot = aggregatedMonitorDataSource.collectSnapshot()
                val activityManager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                val memInfo = android.app.ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memInfo)

                // Read battery level / temp / voltage from the daemon snapshot
                // when present — saves a `registerReceiver(ACTION_BATTERY_CHANGED)`
                // sticky-broadcast read every tick. Fall back to the framework
                // path only when the snapshot lacks them (BASIC mode or first
                // tick before the daemon has emitted).
                val batteryLevel: Int = snapshot.batteryCapacity
                    ?: batteryDataSource.getBatteryStatus().capacity
                val batteryTemp: Double = snapshot.batteryTempX10?.let { it / 10.0 }
                    ?: batteryDataSource.getBatteryStatus().temperatureCelsius
                val batteryVoltage: Double = snapshot.batteryVoltageUv?.let { it / 1_000_000.0 }
                    ?: batteryDataSource.getBatteryStatus().voltageV

                m = m.copy(
                    cpuLoad = snapshot.cpuLoadPercent,
                    gpuLoad = snapshot.gpuLoadPercent,
                    cpuTemp = snapshot.cpuTempCelsius,
                    gpuTemp = snapshot.gpuTempCelsius,
                    cpuCoreFreqs = snapshot.cpuCoreFreqs,
                    cpuCoreLoads = snapshot.cpuCoreLoads,
                    cpuCoreCycles = snapshot.cpuCoreCyclesPerSec,
                    gpuFreqMhz = snapshot.gpuFreqMhz,
                    ddrFreqMbps = snapshot.ddrFreqMbps,
                    currentMa = snapshot.batteryCurrentMa,
                    batteryLevel = batteryLevel,
                    batteryTemp = batteryTemp,
                    batteryVoltage = batteryVoltage,
                    memTotalMB = memInfo.totalMem / (1024.0 * 1024.0),
                    memUsedMB = (memInfo.totalMem - memInfo.availMem) / (1024.0 * 1024.0),
                    memUsed = ((memInfo.totalMem - memInfo.availMem).toDouble() / memInfo.totalMem) * 100.0,
                    // Second RAM figure. zram's own RAM is subtracted
                    // so compressed pages aren't counted twice.
                    memVirtualUsed = snapshot.memoryDetail?.takeIf { it.totalKB > 0 && it.swapTotalKB > 0 }?.let { mi ->
                        val usedKb = mi.usedKB + mi.swapUsedKB - (snapshot.zramStats?.memUsedKB ?: 0L)
                        usedKb.coerceAtLeast(0L).toDouble() / mi.totalKB * 100.0
                    },
                )

                if (miniShowNetSpeed.value) {
                    try {
                        // Fast path: kernel-only TrafficStats read, no
                        // ConnectivityManager IPC. The overlay never reads
                        // active connection list / WiFi detail / IP addresses.
                        val (rxSpeed, txSpeed) = networkDataSource.getRxTxSpeed()
                        m = m.copy(
                            netRxSpeed = rxSpeed,
                            netTxSpeed = txSpeed,
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "getRxTxSpeed failed", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "system snapshot failed", e)
            }
        }

        // MutableStateFlow.value = X is a no-op when the new value `equals`
        // the previous one (FloatMetrics is a data class with stable fields),
        // so an idle device stops emitting and float-window composables stop
        // recomposing entirely until something actually changes.
        metrics.value = m
    }

    /** "Label versionName" for the thread overlay header; the package name when unresolvable. */
    private fun appTitle(packageName: String): String {
        val label = appInfoResolver.resolveLabel(packageName).ifEmpty { packageName }
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        return if (version.isNullOrEmpty()) label else "$label $version"
    }

    private suspend fun getForegroundAppPid(): Pair<Int, String>? {
        return try {
            val processes = processRepository.getProcessList()

            // 1. Prefer the daemon snapshot. It resolves the foreground via
            // `dumpsys activity`, which sees all Android users — essential for
            // multi-user clones (ColorOS 分身 → user 999, Work Profile → 10).
            // UsageStatsManager below is per-user and cannot see them without
            // INTERACT_ACROSS_USERS_FULL (signature permission, unavailable).
            val daemonFocus = monitorDataSource.latestForegroundFocus()
            if (daemonFocus != null) {
                val (daemonPkg, targetUserId) = daemonFocus
                val match = processes.firstOrNull {
                    it.packageName == daemonPkg && it.androidUserId() == targetUserId
                } ?: processes.firstOrNull { it.packageName == daemonPkg }
                if (match != null) return match.pid to match.packageName.ifEmpty { daemonPkg }
            }

            // 2. UsageStatsManager fallback — the only option in BASIC mode
            // (no shell / Shizuku, daemon absent). Cannot see non-primary users.
            val fgPackage = withContext(Dispatchers.IO) {
                foregroundAppDataSource.getForegroundPackage()
            }
            if (fgPackage.isNotEmpty()) {
                val match = processes.firstOrNull { it.packageName == fgPackage }
                    ?: processes.firstOrNull { it.name == fgPackage }
                // Also try cmdline prefix match — packageName may be empty for processes whose
                // /proc/status Name was truncated (TASK_COMM_LEN = 15 chars).
                val cmdlineMatch = if (match == null) {
                    processes.firstOrNull { p ->
                        p.cmdline.substringBefore(':').substringBefore(' ').trim() == fgPackage
                    }
                } else null
                val resolved = match ?: cmdlineMatch
                if (resolved != null) return resolved.pid to (resolved.packageName.ifEmpty { fgPackage })
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "getForegroundAppPid failed", e)
            null
        }
    }

    // `ps -o USER` renders Android app users as `u<id>_a<appId>`. Extract the
    // user segment so we can match the daemon-reported userId against a
    // concrete PID when both clone and host have the same package running.
    private fun ProcessInfo.androidUserId(): Int? =
        androidUserIdRegex.find(user)?.groupValues?.getOrNull(1)?.toIntOrNull()

    override fun onDestroy() {
        if (configCallbackRegistered) {
            applicationContext.unregisterComponentCallbacks(configCallback)
            configCallbackRegistered = false
        }
        prefChangeListener?.let {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(it)
        }
        metricsJob?.cancel()
        notificationJob?.cancel()
        floatWindowManager.removeAllWindows()
        dataCollectionJobs.values.forEach { it.cancel() }
        daemonClient.setInterest(DaemonInterest.OWNER_FLOAT, null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        // 删除旧渠道
        manager.deleteNotificationChannel("float_monitor")
        manager.deleteNotificationChannel("float_monitor_v2")
        manager.deleteNotificationChannel("float_monitor_fg")
        manager.deleteNotificationChannel("battery_recording")
        manager.deleteNotificationChannel("monitor_alerts")
        alertNotifier.createChannel()

        // 用户可见渠道 (IMPORTANCE_LOW) — 无弹窗/声音/振动
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.float_channel_name),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = getString(R.string.float_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
        )
    }
}
