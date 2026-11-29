package com.cloudorz.openmonitor.feature.fps

import com.cloudorz.openmonitor.core.common.logging.Log
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.repository.FpsRepository
import com.cloudorz.openmonitor.core.data.datasource.FpsRecordingManager
import com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState
import com.cloudorz.openmonitor.core.data.datasource.FpsRecordingInfo
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.RefreshRateState
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.model.fps.FpsWatchSession
import com.cloudorz.openmonitor.service.FloatMonitorService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One-shot toast: [res] formatted with [arg] when the string takes one. */
data class FpsToast(@param:StringRes val res: Int, val arg: String? = null)

data class RefreshRateUi(
    /** `null` = daemon unreachable — the card is hidden. */
    val state: RefreshRateState? = null,
    val busy: Boolean = false,
)

data class PerfettoUi(
    val recording: Boolean = false,
    /** [SystemClock.elapsedRealtime] at which the running trace started. */
    val startedAtRealtime: Long = 0L,
    val busy: Boolean = false,
    /** Downloads-relative path of the last exported trace. */
    val lastSaved: String? = null,
)

data class FpsUiState(
    val sessions: List<FpsWatchSession> = emptyList(),
    val recordingState: FpsRecordingState = FpsRecordingState.IDLE,
    val recordingInfo: FpsRecordingInfo = FpsRecordingInfo(),
    val isSelectionMode: Boolean = false,
    val selectedIds: Set<Long> = emptySet(),
    val isFpsFloatEnabled: Boolean = false,
)

@HiltViewModel
class FpsViewModel @Inject constructor(
    private val application: Application,
    private val fpsRepository: FpsRepository,
    private val fpsRecordingManager: FpsRecordingManager,
    private val daemonClient: DaemonClient,
) : ViewModel() {

    companion object {
        private const val PREFS_NAME = "monitor_settings"
        private const val KEY_ENABLED_MONITORS = "enabled_monitors"
        private const val FPS_RECORDER_TYPE = "FPS_RECORDER"
    }

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _selectionMode = MutableStateFlow(false)
    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val _fpsFloatEnabled = MutableStateFlow(isFpsMonitorEnabled())

    private val _toastEvent = MutableSharedFlow<FpsToast>(extraBufferCapacity = 1)
    val toastEvent: SharedFlow<FpsToast> = _toastEvent.asSharedFlow()

    private val _refreshRate = MutableStateFlow(RefreshRateUi())
    val refreshRate: StateFlow<RefreshRateUi> = _refreshRate.asStateFlow()

    private val _perfetto = MutableStateFlow(PerfettoUi())
    val perfetto: StateFlow<PerfettoUi> = _perfetto.asStateFlow()

    val daemonConnected: StateFlow<Boolean> = daemonClient.connected

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_ENABLED_MONITORS) {
            _fpsFloatEnabled.value = isFpsMonitorEnabled()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onCleared() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    private val _localState = combine(_selectionMode, _selectedIds, _fpsFloatEnabled) { sel, ids, fps ->
        Triple(sel, ids, fps)
    }

    val uiState: StateFlow<FpsUiState> = combine(
        fpsRepository.getAllSessions().catch { e ->
            Log.w("OM-FpsVM", "sessions flow error", e)
        },
        fpsRecordingManager.state,
        fpsRecordingManager.info,
        _localState,
    ) { sessions, recState, recInfo, (selMode, selIds, fpsFloat) ->
        FpsUiState(
            sessions = sessions,
            recordingState = recState,
            recordingInfo = recInfo,
            isSelectionMode = selMode,
            selectedIds = selIds,
            isFpsFloatEnabled = fpsFloat,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FpsUiState())

    fun toggleFpsFloat(enabled: Boolean) {
        if (enabled && !Settings.canDrawOverlays(application)) {
            _toastEvent.tryEmit(FpsToast(R.string.permission_required_toast))
            return
        }

        val context = application.applicationContext
        if (enabled) {
            context.startForegroundService(FloatMonitorService.startIntent(context))
            context.startService(FloatMonitorService.addMonitorIntent(context, FPS_RECORDER_TYPE))
        } else {
            context.startService(FloatMonitorService.removeMonitorIntent(context, FPS_RECORDER_TYPE))
        }

        val currentSet = prefs.getStringSet(KEY_ENABLED_MONITORS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enabled) currentSet.add(FPS_RECORDER_TYPE) else currentSet.remove(FPS_RECORDER_TYPE)
        prefs.edit { putStringSet(KEY_ENABLED_MONITORS, currentSet) }
    }

    fun deleteSession(sessionId: Long) {
        viewModelScope.launch {
            fpsRepository.deleteSession(sessionId)
        }
    }

    fun renameSession(sessionId: Long, desc: String) {
        viewModelScope.launch {
            fpsRepository.renameSession(sessionId, desc)
        }
    }

    fun toggleSelectionMode() {
        val newMode = !_selectionMode.value
        _selectionMode.value = newMode
        if (!newMode) _selectedIds.value = emptySet()
    }

    fun exitSelectionMode() {
        _selectionMode.value = false
        _selectedIds.value = emptySet()
    }

    fun toggleSelection(sessionId: Long) {
        _selectedIds.value = _selectedIds.value.let { ids ->
            if (ids.contains(sessionId)) ids - sessionId else ids + sessionId
        }
    }

    fun selectAll(sessions: List<FpsWatchSession>) {
        _selectedIds.value = sessions.mapNotNull { it.sessionId.toLongOrNull() }.toSet()
    }

    fun deleteSelected() {
        val ids = _selectedIds.value.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            fpsRepository.deleteSessionsByIds(ids)
            _selectedIds.value = emptySet()
            _selectionMode.value = false
        }
    }

    // -- Refresh rate --------------------------------------------------------

    /** Polled by the screen while visible; the live rate changes under LTPO. */
    fun loadRefreshRate() {
        if (_refreshRate.value.busy) return
        viewModelScope.launch {
            val state = daemonClient.refreshRateState()
            _refreshRate.update { if (it.busy) it else it.copy(state = state) }
        }
    }

    /** `null` = back to system policy. */
    fun lockRefreshRate(hz: Int?) = refreshRateAction {
        if (hz == null) daemonClient.refreshRateUnlock() else daemonClient.refreshRateLock(hz)
    }

    fun setLtpo(enabled: Boolean) = refreshRateAction { daemonClient.refreshRateSetLtpo(enabled) }

    private fun refreshRateAction(block: suspend () -> Result<RefreshRateState>) {
        if (_refreshRate.value.busy) return
        _refreshRate.update { it.copy(busy = true) }
        viewModelScope.launch {
            block().fold(
                onSuccess = { state -> _refreshRate.value = RefreshRateUi(state = state) },
                onFailure = { e ->
                    _refreshRate.update { it.copy(busy = false) }
                    _toastEvent.tryEmit(FpsToast(R.string.refresh_rate_action_failed, e.message ?: e.javaClass.simpleName))
                },
            )
        }
    }

    // -- Perfetto ------------------------------------------------------------

    /** Re-attach to a trace still running from an earlier visit. */
    fun loadPerfettoStatus() {
        if (_perfetto.value.busy) return
        viewModelScope.launch {
            val elapsed = daemonClient.perfettoElapsedMs()
            _perfetto.update {
                when {
                    it.busy -> it
                    elapsed != null -> it.copy(recording = true, startedAtRealtime = SystemClock.elapsedRealtime() - elapsed)
                    else -> it.copy(recording = false)
                }
            }
        }
    }

    fun togglePerfetto() {
        val cur = _perfetto.value
        if (cur.busy) return
        _perfetto.value = cur.copy(busy = true)
        viewModelScope.launch {
            if (!cur.recording) {
                daemonClient.perfettoStart().fold(
                    onSuccess = {
                        _perfetto.value = PerfettoUi(recording = true, startedAtRealtime = SystemClock.elapsedRealtime())
                    },
                    onFailure = { e -> perfettoFailed(cur, e) },
                )
                return@launch
            }
            daemonClient.perfettoStop().fold(
                onSuccess = { path ->
                    val saved = withContext(Dispatchers.IO) { exportTraceToDownloads(path) }
                    if (saved == null) {
                        perfettoFailed(PerfettoUi(), IllegalStateException("export failed: $path"))
                    } else {
                        _perfetto.value = PerfettoUi(lastSaved = saved)
                    }
                },
                onFailure = { e -> perfettoFailed(PerfettoUi(), e) },
            )
        }
    }

    private fun perfettoFailed(state: PerfettoUi, e: Throwable) {
        _perfetto.value = state.copy(busy = false)
        _toastEvent.tryEmit(FpsToast(R.string.perfetto_failed, e.message ?: e.javaClass.simpleName))
    }

    /**
     * Stream the daemon-side trace into `Downloads/OpenMonitor` via MediaStore
     * (no storage permission on API 29+). The daemon's trace dir isn't
     * readable by the App, so the bytes come over IPC. Returns the
     * user-facing relative path, or `null` (and no half-written file).
     */
    private suspend fun exportTraceToDownloads(daemonPath: String): String? {
        val fileName = daemonPath.substringAfterLast('/')
        val relativeDir = Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor"
        val resolver = application.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        val ok = runCatching {
            resolver.openOutputStream(uri, "w")?.use { daemonClient.perfettoRead(daemonPath, it) } == true
        }.getOrDefault(false)
        if (!ok) {
            resolver.delete(uri, null, null)
            return null
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "$relativeDir/$fileName"
    }

    private fun isFpsMonitorEnabled(): Boolean {
        val saved = prefs.getStringSet(KEY_ENABLED_MONITORS, emptySet()) ?: emptySet()
        return FPS_RECORDER_TYPE in saved
    }
}
