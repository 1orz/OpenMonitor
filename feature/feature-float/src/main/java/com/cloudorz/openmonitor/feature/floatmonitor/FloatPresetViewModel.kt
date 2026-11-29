package com.cloudorz.openmonitor.feature.floatmonitor

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.datasource.AppInfoResolver
import com.cloudorz.openmonitor.core.data.datasource.ForegroundAppDataSource
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetConfig
import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetStore
import com.cloudorz.openmonitor.service.FloatMonitorService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.cloudorz.openmonitor.core.ui.R as UiR

/** An installed, launchable app the user can map to a preset. */
data class PresetAppEntry(val packageName: String, val label: String)

/** One package -> preset rule, with the app label resolved for display. */
data class PresetAppRule(val packageName: String, val label: String, val presetId: String)

/** Floating-overlay presets + per-app auto-switch rules (float settings screen). */
@HiltViewModel
class FloatPresetViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: FloatPresetStore,
    private val appInfoResolver: AppInfoResolver,
    private val foregroundAppDataSource: ForegroundAppDataSource,
    private val permissionManager: PermissionManager,
) : ViewModel() {

    val config: StateFlow<FloatPresetConfig> = store.config

    val appRules: StateFlow<List<PresetAppRule>> = store.config
        .map { cfg ->
            cfg.appMappings.map { (pkg, id) ->
                PresetAppRule(pkg, appInfoResolver.resolveLabel(pkg).ifEmpty { pkg }, id)
            }.sortedBy { it.label.lowercase() }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Launchable apps for the picker; null until [loadInstalledApps] finishes. */
    private val _installedApps = MutableStateFlow<List<PresetAppEntry>?>(null)
    val installedApps: StateFlow<List<PresetAppEntry>?> = _installedApps.asStateFlow()

    /**
     * Without the daemon (BASIC mode) the foreground app only comes from
     * UsageStats, so auto-switch silently does nothing until Usage access is
     * granted.
     */
    private val _usageAccessMissing = MutableStateFlow(false)
    val usageAccessMissing: StateFlow<Boolean> = _usageAccessMissing.asStateFlow()

    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val messages: SharedFlow<Int> = _messages.asSharedFlow()

    fun refreshUsageAccess() {
        _usageAccessMissing.value = permissionManager.currentMode.value == PrivilegeMode.BASIC &&
            !foregroundAppDataSource.hasUsageStatsPermission()
    }

    fun applyPreset(id: String) {
        if (!Settings.canDrawOverlays(context)) {
            emit(UiR.string.permission_required_toast)
            return
        }
        // The service persists the preset and starts itself up if needed.
        context.startForegroundService(FloatMonitorService.applyPresetIntent(context, id))
        emit(R.string.float_preset_applied)
    }

    fun saveCurrent(name: String) {
        val saved = store.saveCurrentAs(name)
        emit(if (saved != null) R.string.float_preset_saved else R.string.float_preset_save_empty)
    }

    fun deletePreset(id: String) = store.deletePreset(id)

    fun setAppPreset(packageName: String, presetId: String?) = store.setAppMapping(packageName, presetId)

    fun setAutoSwitchEnabled(enabled: Boolean) {
        store.setAutoSwitchEnabled(enabled)
        if (enabled) refreshUsageAccess()
    }

    fun setDefaultPreset(id: String?) = store.setDefaultPresetId(id)

    fun loadInstalledApps() {
        if (_installedApps.value != null) return
        viewModelScope.launch {
            _installedApps.value = withContext(Dispatchers.IO) { queryLaunchableApps() }
        }
    }

    private fun queryLaunchableApps(): List<PresetAppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos: List<ResolveInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (_: Exception) {
            emptyList()
        }
        return infos.asSequence()
            .map { it.activityInfo.packageName }
            .filter { it != context.packageName }
            .distinct()
            .map { pkg -> PresetAppEntry(pkg, appInfoResolver.resolveLabel(pkg).ifEmpty { pkg }) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    private fun emit(@StringRes res: Int) {
        _messages.tryEmit(res)
    }
}
