package com.cloudorz.openmonitor.feature.floatmonitor

import androidx.lifecycle.ViewModel
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.alert.AlertConfig
import com.cloudorz.openmonitor.core.data.alert.AlertRuleType
import com.cloudorz.openmonitor.core.data.alert.AlertSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class AlertSettingsViewModel @Inject constructor(
    private val repository: AlertSettingsRepository,
    private val permissionManager: PermissionManager,
) : ViewModel() {

    val config: StateFlow<AlertConfig> = repository.config

    /** CPU temperature comes from the daemon; BASIC mode usually has none. */
    val isBasicMode: Boolean
        get() = permissionManager.currentMode.value == PrivilegeMode.BASIC

    fun setEnabled(enabled: Boolean) = repository.setEnabled(enabled)

    fun setRuleEnabled(type: AlertRuleType, enabled: Boolean) = repository.setRuleEnabled(type, enabled)

    fun setRuleThreshold(type: AlertRuleType, threshold: Float) = repository.setRuleThreshold(type, threshold)

    fun setBatteryLowOnlyWhileGaming(value: Boolean) =
        repository.update { it.copy(batteryLowOnlyWhileGaming = value) }

    fun setCooldownMinutes(minutes: Int) = repository.update { it.copy(cooldownMinutes = minutes) }

    fun setOverlayFlash(value: Boolean) = repository.update { it.copy(overlayFlash = value) }
}
