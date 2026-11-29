package com.cloudorz.openmonitor.ui.user

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.PermissionGranter
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.RootFrameworkDetector
import com.cloudorz.openmonitor.core.common.CollectionInterval
import com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
import com.cloudorz.openmonitor.core.model.process.CpuCalcMode
import com.cloudorz.openmonitor.core.ui.HapticFeedbackManager
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.MonitorLauncher
import com.cloudorz.openmonitor.core.ui.theme.ColorMode
import com.cloudorz.openmonitor.data.repository.ThemeSettingsRepository
import com.cloudorz.openmonitor.ui.util.DownloadMirror
import com.cloudorz.openmonitor.ui.util.UpdateChannel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit
import javax.inject.Inject

@HiltViewModel
class UserViewModel @Inject constructor(
    private val daemonClient: DaemonClient,
    private val monitorLauncher: MonitorLauncher,
    private val themeRepo: ThemeSettingsRepository,
    private val rootFrameworkDetector: RootFrameworkDetector,
    private val refreshIntervalProvider: RefreshIntervalProvider,
    private val permissionGranter: PermissionGranter,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    data class DaemonStatus(
        val checking: Boolean = false,
        val connected: Boolean = false,
        val checkedOnce: Boolean = false,
        val daemonVersion: String = "",
        val gitCommit: String = "",
        /** "root" | "shell" — daemon's effective uid identity. */
        val runner: String = "",
        /**
         * Daemon-reported launcher: "libsu" / "kernelsu" / "magisk" / "root" /
         * "shizuku" / "adb" / "sui" / "shell" / "unknown". Empty while
         * disconnected. This is the source of truth for the Daemon-detail
         * "启动方式" row, replacing the App's local `PrivilegeMode` memory.
         */
        val launcher: String = "",
        val pid: Int = 0,
        /** UNIX epoch ms when the daemon process was started. 0 = unknown. */
        val startTimeEpochMs: Long = 0L,
    )

    companion object {
        const val KEY_DARK_MODE = "dark_mode"
        private const val SWITCH_TIMEOUT_MS = 15_000L
    }

    private val prefs = context.getSharedPreferences("monitor_settings", Context.MODE_PRIVATE)

    private val _daemonStatus = MutableStateFlow(DaemonStatus())
    val daemonStatus: StateFlow<DaemonStatus> = _daemonStatus.asStateFlow()

    private val _darkMode = MutableStateFlow(prefs.getInt(KEY_DARK_MODE, 0))
    val darkMode: StateFlow<Int> = _darkMode.asStateFlow()

    private val _hapticEnabled = MutableStateFlow(prefs.getBoolean("haptic_enabled", true))
    val hapticEnabled: StateFlow<Boolean> = _hapticEnabled.asStateFlow()

    private var refreshJob: Job? = null
    private var adbWatcherJob: Job? = null
    private var screenVisible = false

    init {
        viewModelScope.launch {
            daemonClient.connected.collect { connected ->
                _daemonStatus.update {
                    it.copy(connected = connected, checkedOnce = true)
                }
                if (connected && screenVisible) startRefreshLoop()
                if (!connected) stopRefreshLoop()
            }
        }
        viewModelScope.launch {
            daemonClient.daemonInfo.collect { info ->
                _daemonStatus.update {
                    if (info == null) {
                        it.copy(
                            daemonVersion = "",
                            gitCommit = "",
                            runner = "",
                            launcher = "",
                            pid = 0,
                            startTimeEpochMs = 0L,
                        )
                    } else {
                        it.copy(
                            daemonVersion = info.daemonVersion,
                            gitCommit = info.gitCommit,
                            runner = info.runner,
                            launcher = info.launcher,
                            pid = info.pid,
                            startTimeEpochMs = info.startTimeEpochMs,
                        )
                    }
                }
            }
        }
    }

    fun startObserving() {
        screenVisible = true
        if (daemonClient.connected.value) startRefreshLoop()
    }

    fun stopObserving() {
        screenVisible = false
        stopRefreshLoop()
    }

    private fun startRefreshLoop() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1000)
                _daemonStatus.update { it.copy(connected = daemonClient.connected.value) }
            }
        }
    }

    private fun stopRefreshLoop() {
        refreshJob?.cancel()
        refreshJob = null
    }

    fun startAdbWatcher() {
        if (adbWatcherJob?.isActive == true) return
        adbWatcherJob = viewModelScope.launch(Dispatchers.IO) {
            monitorLauncher.ensureRunning()
            while (isActive) {
                delay(3000)
                if (daemonClient.connected.value) break
                monitorLauncher.ensureRunning()
            }
        }
    }

    fun stopAdbWatcher() {
        adbWatcherJob?.cancel()
        adbWatcherJob = null
    }

    /**
     * Runnable `adb shell ...` command the user pastes into their host
     * terminal. Bundles the canonical permission-grant chain ahead of
     * the daemon binary so a single paste both grants permissions and
     * starts the daemon — matches the auto-grant banner UX from
     * Root / Shizuku modes. `;` (not `&&`) so a quirky `appops` op on
     * one device doesn't abort the daemon launch.
     */
    fun adbLaunchCommand(): String =
        "adb shell \"${permissionGranter.shellOneLiner()} ; ${monitorLauncher.adbLaunchCommand()}\""

    fun checkDaemon() {
        if (_daemonStatus.value.checking) return
        viewModelScope.launch {
            _daemonStatus.update { it.copy(checking = true) }
            monitorLauncher.ensureRunning()
            delay(1000)
            _daemonStatus.update {
                it.copy(checking = false, connected = daemonClient.connected.value, checkedOnce = true)
            }
        }
    }

    fun restartDaemon() {
        if (_daemonStatus.value.checking) return
        viewModelScope.launch {
            _daemonStatus.update { it.copy(checking = true) }
            monitorLauncher.shutdown()
            delay(500)
            monitorLauncher.ensureRunning()
            delay(1500)
            _daemonStatus.update {
                it.copy(checking = false, connected = daemonClient.connected.value, checkedOnce = true)
            }
        }
    }

    fun switchMode(
        oldMode: PrivilegeMode,
        newMode: PrivilegeMode,
        applyNewMode: () -> Unit,
        onComplete: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            _daemonStatus.update { it.copy(checking = true) }
            monitorLauncher.shutdown()
            delay(500)
            applyNewMode()
            if (newMode != PrivilegeMode.BASIC) {
                withTimeoutOrNull(SWITCH_TIMEOUT_MS) {
                    monitorLauncher.ensureRunning()
                }
            }
            delay(500)
            val connected = daemonClient.connected.value
            _daemonStatus.update { it.copy(checking = false, connected = connected, checkedOnce = true) }
            onComplete(connected || newMode == PrivilegeMode.BASIC)
        }
    }

    @Deprecated("Use setColorMode() instead")
    fun setDarkMode(mode: Int) {
        prefs.edit { putInt(KEY_DARK_MODE, mode) }
        _darkMode.value = mode
    }

    private val _colorMode = MutableStateFlow(themeRepo.colorMode)
    val colorMode: StateFlow<Int> = _colorMode.asStateFlow()

    private val _keyColor = MutableStateFlow(themeRepo.keyColor)
    val keyColor: StateFlow<Int> = _keyColor.asStateFlow()

    private val _colorStyle = MutableStateFlow(themeRepo.colorStyle)
    val colorStyle: StateFlow<String> = _colorStyle.asStateFlow()

    private val _colorSpec = MutableStateFlow(themeRepo.colorSpec)
    val colorSpec: StateFlow<String> = _colorSpec.asStateFlow()

    private val _pageScale = MutableStateFlow(themeRepo.pageScale)
    val pageScale: StateFlow<Float> = _pageScale.asStateFlow()

    private val _updateChannel = MutableStateFlow(UpdateChannel.fromValue(themeRepo.updateChannel))
    val updateChannel: StateFlow<UpdateChannel> = _updateChannel.asStateFlow()

    private val _downloadMirror = MutableStateFlow(DownloadMirror.fromValue(themeRepo.downloadMirror))
    val downloadMirror: StateFlow<DownloadMirror> = _downloadMirror.asStateFlow()

    private val _dualCellEnabled = MutableStateFlow(themeRepo.dualCellEnabled)
    val dualCellEnabled: StateFlow<Boolean> = _dualCellEnabled.asStateFlow()

    private val _cpuCalcMode = MutableStateFlow(CpuCalcMode.fromValue(themeRepo.cpuCalcMode))
    val cpuCalcMode: StateFlow<CpuCalcMode> = _cpuCalcMode.asStateFlow()

    private val _hideFromRecents = MutableStateFlow(themeRepo.hideFromRecents)
    val hideFromRecents: StateFlow<Boolean> = _hideFromRecents.asStateFlow()

    private val _collectionIntervalOrdinal = MutableStateFlow(refreshIntervalProvider.ordinal)
    val collectionIntervalOrdinal: StateFlow<Int> = _collectionIntervalOrdinal.asStateFlow()

    private val _rootFramework = MutableStateFlow<RootFrameworkDetector.Framework?>(null)
    val rootFramework: StateFlow<RootFrameworkDetector.Framework?> = _rootFramework.asStateFlow()

    init {
        viewModelScope.launch {
            _rootFramework.value = rootFrameworkDetector.detect().framework
        }
    }

    fun setColorMode(mode: ColorMode) {
        themeRepo.colorMode = mode.value
        _colorMode.value = mode.value
    }

    fun setKeyColor(color: Int) {
        themeRepo.keyColor = color
        _keyColor.value = color
    }

    fun setColorStyle(style: String) {
        themeRepo.colorStyle = style
        _colorStyle.value = style
    }

    fun setColorSpec(spec: String) {
        themeRepo.colorSpec = spec
        _colorSpec.value = spec
    }

    fun setPageScale(scale: Float) {
        themeRepo.pageScale = scale
        _pageScale.value = scale
    }

    fun setUpdateChannel(channel: UpdateChannel) {
        themeRepo.updateChannel = channel.value
        _updateChannel.value = channel
    }

    fun setDownloadMirror(mirror: DownloadMirror) {
        themeRepo.downloadMirror = mirror.value
        _downloadMirror.value = mirror
    }

    fun setDualCellEnabled(enabled: Boolean) {
        themeRepo.dualCellEnabled = enabled
        _dualCellEnabled.value = enabled
    }

    fun setCpuCalcMode(mode: CpuCalcMode) {
        themeRepo.cpuCalcMode = mode.value
        _cpuCalcMode.value = mode
    }

    fun setHideFromRecents(enabled: Boolean) {
        themeRepo.hideFromRecents = enabled
        _hideFromRecents.value = enabled
    }

    fun setCollectionIntervalOrdinal(ordinal: Int) {
        refreshIntervalProvider.setOrdinal(ordinal)
        _collectionIntervalOrdinal.value = refreshIntervalProvider.ordinal
    }

    /**
     * "提高数据采样率" quick toggle. It's a shortcut over the same collection
     * interval the dropdown controls: on → FAST (500 ms), off → MEDIUM (1000 ms).
     * The dropdown and this switch stay coherent because both read/write
     * [collectionIntervalOrdinal]; the switch is simply "is interval == FAST".
     */
    fun setHighSampling(enabled: Boolean) {
        val target = if (enabled) CollectionInterval.FAST else CollectionInterval.MEDIUM
        setCollectionIntervalOrdinal(target.ordinal)
    }

    fun setHapticEnabled(enabled: Boolean) {
        HapticFeedbackManager.setEnabled(context, enabled)
        _hapticEnabled.value = enabled
    }
}
