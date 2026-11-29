package com.cloudorz.openmonitor.feature.signaling.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.feature.signaling.R
import com.cloudorz.openmonitor.feature.signaling.vm.DirectionFilter
import com.cloudorz.openmonitor.feature.signaling.vm.RecordingState
import com.cloudorz.openmonitor.feature.signaling.vm.SignalingTypeFilter
import com.cloudorz.openmonitor.feature.signaling.vm.SignalingViewModel
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * Signaling tab root.
 *
 * Performance notes:
 *  - The previous auto-scroll [LaunchedEffect] keyed on `state.messages.size`
 *    re-launched on **every** new frame from the daemon. Under the strace-tap
 *    stream that's ~500 frames/sec, each launching an `animateScrollToItem`
 *    that promptly gets cancelled by the next frame's relaunch. The result is
 *    visible scroll jank. We switched to `snapshotFlow + debounce(120ms)` so
 *    auto-scroll only kicks in once a burst settles, and we use plain
 *    `scrollToItem` (no animation) — at this stream rate, animating each
 *    insert is what was killing fluidity.
 *  - The user pin-anchors auto-scroll: if they've dragged away from the tail
 *    we leave them alone until they scroll back to the bottom.
 */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun SignalingScreen(
    viewModel: SignalingViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Raw (un-debounced) query — the text field must not lag behind typing
    // while the filtered list in [state] catches up asynchronously.
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    // Lazy subscribe: only ask the daemon to start streaming once the user
    // actually reaches this tab. The data source's start() is idempotent
    // so swipe-out / swipe-back doesn't re-subscribe.
    LaunchedEffect(Unit) { viewModel.ensureSubscribed() }

    // Auto-follow the tail — debounced so we don't fire scrollToItem
    // hundreds of times per second under the live stream. Triggered by the
    // tail message's identity, not the list size: once the ring buffer is
    // full every new frame evicts one from the head, so the size stays
    // constant. Whether to follow is decided by the user's own drags, not
    // by layout after the list changed (a burst larger than a few rows
    // would otherwise look like "scrolled away").
    var followTail by remember { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(listState) {
        snapshotFlow { isDragged to listState.canScrollForward }
            .collect { (dragging, canScrollForward) ->
                if (dragging) {
                    followTail = !canScrollForward
                } else if (!canScrollForward) {
                    // Reached the tail (e.g. a fling ended there) — resume.
                    followTail = true
                }
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow { state.messages.lastOrNull()?.id }
            .filterNotNull()
            .distinctUntilChanged()
            .debounce(120L)
            .collect {
                val total = state.messages.size
                if (followTail && total > 0) {
                    // Plain scrollToItem is intentional: animate at 500fps is
                    // worse than no animation at all.
                    listState.scrollToItem(total - 1)
                }
            }
    }

    // Surface the most recent recording stop result as a snackbar with a
    // "copy path" action. Driven off the uiState's `lastRecording`; the VM
    // clears it once we've shown the snackbar so subsequent recompositions
    // don't re-show it on configuration change.
    val lastRecording = state.recording.lastRecording
    val recordSavedTemplate = stringResource(R.string.signaling_record_saved)
    val copyPathLabel = stringResource(R.string.signaling_record_copy_path)
    val startedLabel = stringResource(R.string.signaling_record_started)
    LaunchedEffect(lastRecording) {
        val r = lastRecording ?: return@LaunchedEffect
        val message = recordSavedTemplate.format(
            r.records,
            formatBytes(r.bytes),
            r.path,
        )
        val outcome = snackbarHostState.showSnackbar(
            message = message,
            actionLabel = copyPathLabel,
            withDismissAction = true,
        )
        if (outcome == SnackbarResult.ActionPerformed) {
            copyToClipboard(context, r.path)
        }
        viewModel.clearLastRecording()
    }

    val errorMessage = state.recording.errorMessage
    val errorTemplate = stringResource(R.string.signaling_record_error)
    LaunchedEffect(errorMessage) {
        val m = errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message = errorTemplate.format(m))
        viewModel.clearError()
    }

    // Toast when the recording first transitions to active so the user
    // gets a confirmation that their tap landed (the chip itself also
    // changes appearance, but the snackbar is a clearer signal for
    // accessibility readers).
    LaunchedEffect(state.recording.isRecording, state.recording.recordingId) {
        if (state.recording.isRecording && state.recording.recordingId != null) {
            snackbarHostState.showSnackbar(message = startedLabel)
        }
    }

    // Surface export results / errors as snackbars.
    val exportSavedTemplate = stringResource(R.string.signaling_export_saved)
    val exportErrorTemplate = stringResource(R.string.signaling_export_error)
    val exportCopyPathLabel = stringResource(R.string.signaling_export_copy_path)
    LaunchedEffect(state.selection.lastExport) {
        val exp = state.selection.lastExport ?: return@LaunchedEffect
        val msg = exportSavedTemplate.format(exp.count, formatBytes(exp.bytes), exp.path)
        val outcome = snackbarHostState.showSnackbar(
            message = msg,
            actionLabel = exportCopyPathLabel,
            withDismissAction = true,
        )
        if (outcome == SnackbarResult.ActionPerformed) {
            copyToClipboard(context, exp.path)
        }
        viewModel.clearLastExport()
    }
    LaunchedEffect(state.selection.errorMessage) {
        val err = state.selection.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message = exportErrorTemplate.format(err))
        viewModel.clearExportError()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.selection.mode) {
                SelectionActionBar(
                    count = state.selection.ids.size,
                    visibleCount = state.messages.size,
                    exporting = state.selection.exporting,
                    onCancel = viewModel::cancelSelection,
                    onSelectAll = viewModel::selectAllVisible,
                    onExport = viewModel::exportSelected,
                )
            } else {
                var searchExpanded by remember { mutableStateOf(false) }
                FilterAndRecordingChipRow(
                    current = state.filter,
                    onSelect = viewModel::setFilter,
                    direction = state.directionFilter,
                    onCycleDirection = viewModel::cycleDirectionFilter,
                    searchActive = searchQuery.isNotEmpty() || searchExpanded,
                    onToggleSearch = {
                        searchExpanded = !searchExpanded
                        if (!searchExpanded) viewModel.clearSearchQuery()
                    },
                    recording = state.recording,
                    onToggleRecording = viewModel::toggleRecording,
                    onClear = viewModel::clearMessages,
                    clearEnabled = state.messages.isNotEmpty(),
                    onRefresh = viewModel::refresh,
                )
                if (searchExpanded || searchQuery.isNotEmpty()) {
                    SearchInputRow(
                        query = searchQuery,
                        onQueryChange = viewModel::setSearchQuery,
                        onClose = {
                            viewModel.clearSearchQuery()
                            searchExpanded = false
                        },
                    )
                }
            }
            if (state.messages.isEmpty()) {
                EmptyState(modifier = Modifier.fillMaxSize())
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(
                        items = state.messages,
                        key = { it.id },
                        // Row identity is stable per (timestamp + log_code + …);
                        // contentType lets LazyColumn reuse compose slots between
                        // structurally-identical rows for smoother scroll.
                        contentType = { "signaling-row" },
                    ) { message ->
                        SignalingMessageRow(
                            message = message,
                            onClick = { viewModel.handleRowTap(message.id) },
                            onLongClick = { viewModel.toggleSelection(message.id) },
                            selectionMode = state.selection.mode,
                            selected = message.id in state.selection.ids,
                        )
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        ) { data -> Snackbar(snackbarData = data) }
    }

    val selected = state.selectedMessage
    if (selected != null && !state.selection.mode) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { viewModel.select(null) },
            sheetState = sheetState,
        ) {
            SignalingDetailScreen(message = selected)
        }
    }
}

/**
 * Replaces [FilterAndRecordingChipRow] while the user is in multi-select
 * mode. Shows the running count + Cancel / SelectAll / Export buttons.
 */
@Composable
private fun SelectionActionBar(
    count: Int,
    visibleCount: Int,
    exporting: Boolean,
    onCancel: () -> Unit,
    onSelectAll: () -> Unit,
    onExport: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onCancel) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.signaling_selection_cancel),
                )
            }
            Text(
                text = stringResource(R.string.signaling_selection_count).format(count, visibleCount),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onSelectAll) {
                Text(text = stringResource(R.string.signaling_selection_select_all), fontSize = 13.sp)
            }
            TextButton(
                onClick = onExport,
                enabled = count > 0 && !exporting,
            ) {
                Text(
                    text = if (exporting) {
                        stringResource(R.string.signaling_selection_exporting)
                    } else {
                        stringResource(R.string.signaling_selection_export)
                    },
                    fontSize = 13.sp,
                )
            }
        }
    }
}

/**
 * Horizontal chip row above the list. Single-select filter chips + a
 * trailing "record" toggle. Horizontally scrollable so all chips remain
 * reachable on narrow screens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterAndRecordingChipRow(
    current: SignalingTypeFilter,
    onSelect: (SignalingTypeFilter) -> Unit,
    direction: DirectionFilter,
    onCycleDirection: () -> Unit,
    searchActive: Boolean,
    onToggleSearch: () -> Unit,
    recording: RecordingState,
    onToggleRecording: () -> Unit,
    onClear: () -> Unit,
    clearEnabled: Boolean,
    onRefresh: () -> Unit,
) {
    val hScroll = rememberScrollState()
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(hScroll)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalingTypeFilter.entries.forEach { filter ->
            FilterChip(
                selected = current == filter,
                onClick = { onSelect(filter) },
                label = {
                    Text(text = filter.displayLabel, fontSize = 12.sp)
                },
                modifier = Modifier.height(28.dp),
                colors = FilterChipDefaults.filterChipColors(),
            )
        }

        // Direction-cycle chip — tap cycles ALL → ↑ → ↓ → ? → ALL. Glyph
        // alone keeps the chip narrow.
        FilterChip(
            selected = direction != DirectionFilter.ALL,
            onClick = onCycleDirection,
            label = {
                Text(text = direction.glyph, fontSize = 12.sp)
            },
            modifier = Modifier.height(28.dp),
            colors = FilterChipDefaults.filterChipColors(),
        )

        // Search-toggle chip — expands a TextField below this row.
        FilterChip(
            selected = searchActive,
            onClick = onToggleSearch,
            label = {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = stringResource(R.string.signaling_search_toggle),
                    modifier = Modifier.size(14.dp),
                )
            },
            modifier = Modifier.height(28.dp),
            colors = FilterChipDefaults.filterChipColors(),
        )

        RecordingChip(state = recording, onToggle = onToggleRecording)

        // Manual clear button — disabled when the list is already empty.
        // Lives at the end of the row so the user has to reach across the
        // filter chips to hit it, slightly raising the "are you sure?" bar
        // without resorting to a confirmation dialog.
        IconButton(
            onClick = onClear,
            enabled = clearEnabled,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.DeleteOutline,
                contentDescription = stringResource(R.string.signaling_clear_list),
                modifier = Modifier.size(18.dp),
            )
        }

        // Manual refresh — clears the list and asks the daemon to re-run
        // its DCI init handshake. Use when another DIAG consumer
        // (e.g. QXDM) hijacked the modem's MD session and
        // frames stopped flowing.
        IconButton(
            onClick = onRefresh,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = stringResource(R.string.signaling_refresh_dci),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Inline search input shown below the chip row when the user taps the
 * 🔍 chip. Filters the visible list against every text-bearing field
 * on the message (see `matchesQuery` in the VM).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchInputRow(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        placeholder = {
            Text(
                text = stringResource(R.string.signaling_search_hint),
                fontSize = 12.sp,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        },
        trailingIcon = {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.signaling_search_close),
                    modifier = Modifier.size(16.dp),
                )
            }
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall,
        colors = TextFieldDefaults.colors(),
    )
}

/**
 * The recording toggle chip. Renders one of two visual states:
 *  - **idle** — outlined chip with a hollow ring and label "录制"
 *  - **active** — filled chip tinted by `errorContainer` (the M3 colour
 *    role that maps to the canonical "danger / recording" accent),
 *    with a solid red dot, label "录制中", and a ticking mm:ss timer
 *    sourced from [RecordingState.startedAtMs].
 *
 * Built on `FilterChip` to match the surrounding filter row aesthetic.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordingChip(
    state: RecordingState,
    onToggle: () -> Unit,
) {
    // Elapsed-time ticker — re-ticks once per second while recording.
    // Held in a single mutableLongState so recomposition is cheap.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.isRecording, state.startedAtMs) {
        while (state.isRecording && state.startedAtMs != null) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val elapsedText = if (state.isRecording && state.startedAtMs != null) {
        formatElapsed(nowMs - state.startedAtMs)
    } else {
        null
    }

    val activeLabel = stringResource(R.string.signaling_record_chip_active)
    val idleLabel = stringResource(R.string.signaling_record_chip_idle)

    FilterChip(
        selected = state.isRecording,
        onClick = onToggle,
        // Disabled while a start/stop RPC is in flight (see RecordingState.busy).
        enabled = !state.busy,
        label = {
            val text = if (state.isRecording && elapsedText != null) {
                "$activeLabel · $elapsedText"
            } else if (state.isRecording) {
                activeLabel
            } else {
                idleLabel
            }
            Text(text = text, fontSize = 12.sp)
        },
        leadingIcon = {
            // Hollow ring vs filled red dot to differentiate states at a
            // glance. The dot tracks the chip's selected state directly so
            // we don't need a separate AnimatedContent here — the chip's
            // own state transition already handles the colour swap.
            val dotColor = if (state.isRecording) {
                MaterialTheme.colorScheme.error
            } else {
                Color.Transparent
            }
            val borderColor = MaterialTheme.colorScheme.error
            Surface(
                modifier = Modifier.size(10.dp),
                shape = CircleShape,
                color = dotColor,
                border = if (state.isRecording) null else androidx.compose.foundation.BorderStroke(
                    width = 1.dp,
                    color = borderColor,
                ),
                content = {},
            )
        },
        modifier = Modifier.height(28.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    )
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.feature_signaling_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.feature_signaling_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * mm:ss formatter that clamps to 99:59 to keep the chip label width
 * stable — a long-running capture would otherwise let the timer push the
 * rest of the chip row off-screen.
 */
private fun formatElapsed(deltaMs: Long): String {
    if (deltaMs <= 0L) return "00:00"
    val totalSeconds = (deltaMs / 1_000L).coerceAtMost(99L * 60L + 59L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d".format(minutes, seconds)
}

/**
 * Compact human-readable byte count: "1.2 MB", "734 KB". Avoids pulling
 * in `android.text.format.Formatter` so this stays unit-testable from
 * the host JVM.
 */
private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.size - 1) {
        value /= 1024.0
        unitIndex += 1
    }
    return "%.1f %s".format(value, units[unitIndex])
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return
    cm.setPrimaryClip(ClipData.newPlainText("OpenMonitor PCAP path", text))
}
