package com.cloudorz.openmonitor.feature.process

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.repository.ProcessRepository
import com.cloudorz.openmonitor.core.model.process.ProcessFilterMode
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class SortBy { CPU, MEMORY, NAME, PID }

data class ProcessUiState(
    val processes: List<ProcessInfo> = emptyList(),
    val filteredProcesses: List<ProcessInfo> = emptyList(),
    val selectedProcess: ProcessInfo? = null,
    val threads: List<ThreadInfo> = emptyList(),
    val threadsLoading: Boolean = false,
    val searchQuery: String = "",
    val sortBy: SortBy = SortBy.CPU,
    val filterMode: ProcessFilterMode = ProcessFilterMode.ALL,
    val isLoading: Boolean = true,
)

@HiltViewModel
class ProcessViewModel @Inject constructor(
    private val processRepository: ProcessRepository,
) : ViewModel() {

    private val searchQuery = MutableStateFlow("")
    private val sortBy = MutableStateFlow(SortBy.CPU)
    private val filterMode = MutableStateFlow(ProcessFilterMode.ALL)
    private val selectedProcess = MutableStateFlow<ProcessInfo?>(null)
    private val threads = MutableStateFlow<List<ThreadInfo>>(emptyList())
    private val threadsLoading = MutableStateFlow(false)

    private val processFlow = processRepository.observeProcessList()

    val uiState: StateFlow<ProcessUiState> = combine(
        processFlow,
        searchQuery,
        sortBy,
        selectedProcess,
        combine(threads, threadsLoading, filterMode) { t, tl, f -> Triple(t, tl, f) },
    ) { processes, query, sort, selected, (threadList, threadLoading, filter) ->
        val lowerQuery = query.lowercase()
        val filtered = processes
            .filter { process ->
                if (filter == ProcessFilterMode.APP_ONLY && !process.isUserApp) return@filter false
                if (query.isBlank()) true
                else {
                    process.name.lowercase().contains(lowerQuery) ||
                        process.cmdline.lowercase().contains(lowerQuery) ||
                        process.displayName.lowercase().contains(lowerQuery) ||
                        process.pid.toString().contains(lowerQuery)
                }
            }
            .sortedWith(
                // PID tiebreaker keeps processes with equal CPU/mem/name in
                // a stable order across snapshots — without it, two ties can
                // swap places every tick and the LazyColumn animates the
                // placement back and forth uselessly.
                when (sort) {
                    SortBy.CPU -> compareByDescending<ProcessInfo> { it.cpuPercent }.thenBy { it.pid }
                    SortBy.MEMORY -> compareByDescending<ProcessInfo> { it.rssKB }.thenBy { it.pid }
                    SortBy.NAME -> compareBy<ProcessInfo, String>(String.CASE_INSENSITIVE_ORDER) { it.displayName }.thenBy { it.pid }
                    SortBy.PID -> compareBy { it.pid }
                }
            )

        val refreshedSelected = if (selected != null) {
            processes.firstOrNull { it.pid == selected.pid } ?: selected
        } else null

        ProcessUiState(
            processes = processes,
            filteredProcesses = filtered,
            selectedProcess = refreshedSelected,
            threads = threadList,
            threadsLoading = threadLoading,
            searchQuery = query,
            sortBy = sort,
            filterMode = filter,
            isLoading = false,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ProcessUiState(),
    )

    fun onSearchQueryChanged(query: String) {
        searchQuery.value = query
    }

    fun onSortByChanged(sort: SortBy) {
        sortBy.value = sort
    }

    fun onFilterModeChanged(mode: ProcessFilterMode) {
        filterMode.value = mode
    }

    fun onProcessSelected(process: ProcessInfo) {
        selectedProcess.value = process
        threads.value = emptyList()
        threadsLoading.value = true
        viewModelScope.launch {
            threads.value = processRepository.getThreads(process.pid)
            threadsLoading.value = false
        }
    }

    fun onProcessDismissed() {
        selectedProcess.value = null
        threads.value = emptyList()
        threadsLoading.value = false
    }
}
