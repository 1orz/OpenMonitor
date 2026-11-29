package com.cloudorz.openmonitor.feature.events.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.feature.events.R
import com.cloudorz.openmonitor.feature.events.vm.EventsViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * Events tab root. Plain auto-scrolling LazyColumn — no category filter
 * chips: per-row colouring already distinguishes NAS / RRC outcomes,
 * and a chip row would just steal vertical space the stream needs.
 *
 * Tapping a row opens a [ModalBottomSheet] rather than a navigation
 * push because the event ring is volatile (eviction would orphan a
 * route argument), and the sheet keeps the user on the same scroll
 * position on dismiss.
 */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun EventsScreen(
    viewModel: EventsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    // Lazy subscribe — section ViewModel no longer auto-starts the events
    // stream; we ask it here so the daemon only pushes once the user
    // actually opens the Events tab.
    LaunchedEffect(Unit) { viewModel.ensureSubscribed() }


    // Auto-follow the tail — debounced (mirrors SignalingScreen). The old
    // LaunchedEffect(state.events.size) re-launched animateScrollToItem on every
    // new event from the shared daemon stream, causing scroll jank. snapshotFlow
    // + debounce(120ms) + plain scrollToItem only snaps once a burst settles.
    // Keyed on the tail event's id rather than the list size, which stays
    // constant once the ring buffer is full. If the user has dragged away
    // from the tail we leave them alone until they scroll back down.
    var followTail by remember { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(listState) {
        snapshotFlow { isDragged to listState.canScrollForward }
            .collect { (dragging, canScrollForward) ->
                if (dragging) {
                    followTail = !canScrollForward
                } else if (!canScrollForward) {
                    followTail = true
                }
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow { state.events.lastOrNull()?.id }
            .filterNotNull()
            .distinctUntilChanged()
            .debounce(120L)
            .collect {
                val total = state.events.size
                if (followTail && total > 0) {
                    listState.scrollToItem(total - 1)
                }
            }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (state.events.isEmpty()) {
            EmptyState(modifier = Modifier.fillMaxSize())
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(
                    items = state.events,
                    key = { it.id },
                ) { ev ->
                    EventRow(
                        event = ev,
                        onClick = { viewModel.handleRowTap(ev.id) },
                    )
                }
            }
        }
    }

    val selected = state.selectedEvent
    if (selected != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { viewModel.select(null) },
            sheetState = sheetState,
        ) {
            EventDetailScreen(event = selected)
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.feature_events_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.feature_events_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
