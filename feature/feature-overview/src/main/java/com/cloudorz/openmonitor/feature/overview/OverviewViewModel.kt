package com.cloudorz.openmonitor.feature.overview

import com.cloudorz.openmonitor.core.common.logging.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.repository.BatteryRepository
import com.cloudorz.openmonitor.core.data.repository.CpuRepository
import com.cloudorz.openmonitor.core.data.repository.GpuRepository
import com.cloudorz.openmonitor.core.data.repository.MemoryRepository
import com.cloudorz.openmonitor.core.model.battery.BatteryStatus
import com.cloudorz.openmonitor.core.model.cpu.CpuGlobalStatus
import com.cloudorz.openmonitor.core.model.gpu.GpuInfo
import com.cloudorz.openmonitor.core.model.memory.MemoryInfo
import com.cloudorz.openmonitor.core.model.memory.SwapInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class OverviewUiState(
    val cpuStatus: CpuGlobalStatus = CpuGlobalStatus(),
    val memoryInfo: MemoryInfo = MemoryInfo(),
    val swapInfo: SwapInfo = SwapInfo(),
    val gpuInfo: GpuInfo = GpuInfo(),
    val batteryStatus: BatteryStatus = BatteryStatus(),
    val isBasicMode: Boolean = false,
    val isLoading: Boolean = true,
)

@HiltViewModel
class OverviewViewModel @Inject constructor(
    cpuRepository: CpuRepository,
    memoryRepository: MemoryRepository,
    gpuRepository: GpuRepository,
    batteryRepository: BatteryRepository,
    permissionManager: PermissionManager,
) : ViewModel() {

    // BASIC mode has no daemon, so any flow that's pure-daemon (proc_top,
    // thermal_zones) never emits — including those in this combine would
    // pin the spinner forever. The five flows below all seed an initial
    // value before subscribing to the daemon snapshot stream, so the
    // combine fires immediately and isLoading drops on first frame.
    val uiState: StateFlow<OverviewUiState> = combine(
        cpuRepository.observeCpuStatus()
            .catch { e -> Log.w("OM-OverviewVM", "cpu flow error", e); emit(CpuGlobalStatus()) },
        memoryRepository.observeMemoryInfo()
            .catch { e -> Log.w("OM-OverviewVM", "memory flow error", e); emit(MemoryInfo()) },
        memoryRepository.observeSwapInfo()
            .catch { e -> Log.w("OM-OverviewVM", "swap flow error", e); emit(SwapInfo()) },
        gpuRepository.observeGpuInfo()
            .catch { e -> Log.w("OM-OverviewVM", "gpu flow error", e); emit(GpuInfo()) },
        batteryRepository.observeBatteryStatus()
            .catch { e -> Log.w("OM-OverviewVM", "battery flow error", e); emit(BatteryStatus()) },
        permissionManager.currentMode,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        OverviewUiState(
            cpuStatus = values[0] as CpuGlobalStatus,
            memoryInfo = values[1] as MemoryInfo,
            swapInfo = values[2] as SwapInfo,
            gpuInfo = values[3] as GpuInfo,
            batteryStatus = values[4] as BatteryStatus,
            isBasicMode = values[5] as PrivilegeMode == PrivilegeMode.BASIC,
            isLoading = false,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = OverviewUiState(),
    )
}
