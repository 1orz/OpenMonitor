package com.cloudorz.openmonitor.feature.process

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.repository.CpuRepository
import com.cloudorz.openmonitor.core.data.repository.ProcessRepository
import com.cloudorz.openmonitor.core.model.cpu.CpuClusterStatus
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ProcessDetailViewModel @Inject constructor(
    private val processRepository: ProcessRepository,
    private val cpuRepository: CpuRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private var pid: Int = savedStateHandle.get<String>("pid")?.toIntOrNull() ?: 0

    private val _process = MutableStateFlow<ProcessInfo?>(null)
    val process: StateFlow<ProcessInfo?> = _process.asStateFlow()

    private val _threads = MutableStateFlow<List<ThreadInfo>>(emptyList())
    val threads: StateFlow<List<ThreadInfo>> = _threads.asStateFlow()

    private val _clusters = MutableStateFlow<List<CpuClusterStatus>>(emptyList())
    val clusters: StateFlow<List<CpuClusterStatus>> = _clusters.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _killed = MutableStateFlow(false)
    val killed: StateFlow<Boolean> = _killed.asStateFlow()

    private var initialized = false

    fun killProcess() {
        viewModelScope.launch {
            val success = processRepository.killProcess(pid)
            if (success) _killed.value = true
        }
    }

    /** Called from composable when pid comes from Navigation3 NavKey. */
    fun initPid(pidStr: String) {
        val parsed = pidStr.toIntOrNull() ?: return
        if (parsed == pid && initialized) return
        pid = parsed
        loadProcess()
    }

    private fun loadProcess() {
        initialized = true
        viewModelScope.launch {
            val detail = processRepository.getProcessDetail(pid)
            _process.value = detail
            if (detail != null) {
                _threads.value = processRepository.getThreads(pid)
            }
            _loading.value = false
        }
    }

    init {
        viewModelScope.launch {
            _clusters.value = runCatching { cpuRepository.getCpuStatus().clusters }.getOrDefault(emptyList())
        }
        if (pid > 0) loadProcess()
    }
}
