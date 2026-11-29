package com.cloudorz.openmonitor.feature.events.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.events.EventsDataSource
import com.cloudorz.openmonitor.core.model.events.CellularEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class EventsUiState(
    val events: List<CellularEvent> = emptyList(),
    val selectedId: String? = null,
) {
    val selectedEvent: CellularEvent?
        get() = selectedId?.let { id -> events.firstOrNull { it.id == id } }
}

@HiltViewModel
class EventsViewModel @Inject constructor(
    private val dataSource: EventsDataSource,
) : ViewModel() {

    private val selectedId = MutableStateFlow<String?>(null)

    val uiState: StateFlow<EventsUiState> = combine(
        dataSource.events,
        selectedId,
    ) { events, currentSelectedId ->
        // Defense in depth: even with extra id entropy, the daemon can
        // still emit byte-identical events under burst load (same details
        // hash + same outcome on the same millisecond). LazyColumn crashes
        // on duplicate keys, so we drop dupes here — they're functionally
        // the same event anyway.
        val unique = events.distinctBy { it.id }
        // Drop stale selection if the event rolled out of the ring buffer,
        // so the detail sheet collapses instead of pinning a vanished row.
        val safeSelected = currentSelectedId?.takeIf { id -> unique.any { it.id == id } }
        EventsUiState(
            events = unique,
            selectedId = safeSelected,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = EventsUiState(),
    )

    fun select(id: String?) {
        selectedId.value = id
    }

    /** Row tap handler — opens the detail sheet for [id]. */
    fun handleRowTap(id: String) {
        selectedId.value = id
    }

    /**
     * Idempotent subscribe — called by [EventsScreen] on first composition
     * so the events stream starts only when the user reaches the Events
     * tab. Mirrors `SignalingViewModel.ensureSubscribed`.
     */
    fun ensureSubscribed() {
        dataSource.start()
    }

    // NOTE: subscription lifecycle (start/stop) is owned by the section-level
    // `SignalViewModel`, not here. The Events tab can be composed/disposed
    // repeatedly as the user swipes the HorizontalPager; if we start/stop the
    // data source on this ViewModel's lifecycle the modem stream churns and
    // the buffer resets on every tab switch. We only observe `dataSource`
    // here.
}
