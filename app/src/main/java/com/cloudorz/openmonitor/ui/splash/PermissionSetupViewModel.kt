package com.cloudorz.openmonitor.ui.splash

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.PermissionGranter
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * VM backing the auto-grant banner on [PermissionSetupScreen]. Pulls
 * the current privilege mode from [PermissionManager], runs the
 * canonical grant chain via [PermissionGranter] when asked, and
 * exposes "in flight" + "last run results" state for the UI.
 *
 * Kept minimal — the screen still owns the per-permission state
 * (computed reactively from the OS via `refreshTick`), this VM only
 * adds the auto-grant bookkeeping.
 */
@HiltViewModel
class PermissionSetupViewModel @Inject constructor(
    private val permissionManager: PermissionManager,
    private val granter: PermissionGranter,
) : ViewModel() {

    /**
     * Mirrors [PermissionManager.currentMode]. Drives whether the
     * auto-grant banner is shown at all — Basic mode has no privileged
     * channel so we hide the banner and force manual cards.
     */
    val currentMode: StateFlow<PrivilegeMode> = permissionManager.currentMode

    private val _autoGrantInFlight = MutableStateFlow(false)
    val autoGrantInFlight: StateFlow<Boolean> = _autoGrantInFlight.asStateFlow()

    /**
     * Has the auto-grant ever been attempted in this session? Drives
     * the banner copy ("Try auto-grant" vs "Auto-grant complete —
     * remaining items need manual approval").
     */
    private val _autoGrantAttempted = MutableStateFlow(false)
    val autoGrantAttempted: StateFlow<Boolean> = _autoGrantAttempted.asStateFlow()

    /**
     * Fire-and-forget — kicks the granter then bumps the
     * [autoGrantAttempted] flag. The screen observes `currentMode` and
     * re-reads OS permission state via its `refreshTick`, so we don't
     * need to expose per-op outcomes here.
     *
     * Idempotent: while one is in flight, repeated taps are no-ops.
     * Refresh tick on the screen is bumped by [onCompleted] so the UI
     * re-evaluates `Settings.canDrawOverlays` etc. after the daemon
     * finishes flipping bits.
     */
    fun runAutoGrant(onCompleted: () -> Unit) {
        if (_autoGrantInFlight.value) return
        val executor = permissionManager.getExecutor()
        if (executor.mode == PrivilegeMode.BASIC) return
        viewModelScope.launch {
            _autoGrantInFlight.value = true
            try {
                granter.grantAll(executor)
                _autoGrantAttempted.value = true
            } finally {
                _autoGrantInFlight.value = false
                onCompleted()
            }
        }
    }
}
