package com.cloudorz.openmonitor.ui.log

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.common.AppLogEntry
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.core.ui.hapticClickable
import kotlinx.coroutines.launch

@Composable
fun LogScreen(
    viewModel: LogViewModel = hiltViewModel(),
    onProvideTopBarActions: (@Composable () -> Unit) -> Unit = {},
) {
    DisposableEffect(viewModel) {
        viewModel.startObserving()
        onDispose { viewModel.stopObserving() }
    }

    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val archives by viewModel.archives.collectAsStateWithLifecycle()
    val selected by viewModel.selectedArchive.collectAsStateWithLifecycle()
    val filterLevel by viewModel.filterLevel.collectAsStateWithLifecycle()
    val isPaused by viewModel.paused.collectAsStateWithLifecycle()

    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val listState = rememberLazyListState()

    // List is rendered with `reverseLayout = true`, so the newest entry
    // (last in the chronological list) paints at the top. Users are
    // "pinned to newest" when they've scrolled to the top — i.e. the
    // first visible item's index is at or near the end of the list.
    val isAtNewest by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            if (info.totalItemsCount == 0) true
            else {
                val first = info.visibleItemsInfo.firstOrNull() ?: return@derivedStateOf true
                first.index >= info.totalItemsCount - 2
            }
        }
    }
    LaunchedEffect(logs.size) {
        if (!isPaused && isAtNewest && logs.isNotEmpty()) {
            // With reverseLayout, the newest entry sits at the top — scroll
            // to the last chronological index to pin it in view.
            listState.animateScrollToItem(logs.size - 1)
        }
    }

    var showClearDialog by remember { mutableStateOf(false) }
    var showClearCurrentDialog by remember { mutableStateOf(false) }

    val actions: @Composable () -> Unit = {
        IconButton(onClick = {
            view.hapticClick()
            viewModel.togglePause()
        }) {
            Icon(
                imageVector = if (isPaused) Icons.Outlined.PlayCircle else Icons.Outlined.PauseCircle,
                contentDescription = if (isPaused) stringResource(R.string.log_resume) else stringResource(R.string.log_pause),
                tint = if (isPaused) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary,
            )
        }
        IconButton(onClick = {
            view.hapticClick()
            val text = logs.joinToString("\n") {
                "${it.time} ${levelName(it.level)}/${it.tag}: ${it.message}"
            }
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("logs", text))) }
        }) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.log_copy_all))
        }
        IconButton(onClick = { view.hapticClick(); showClearDialog = true }) {
            Icon(
                Icons.Outlined.DeleteForever,
                contentDescription = stringResource(R.string.log_clear_all),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
    LaunchedEffect(Unit) { onProvideTopBarActions(actions) }
    DisposableEffect(Unit) { onDispose { onProvideTopBarActions {} } }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.log_clear_all)) },
            text = { Text(stringResource(R.string.log_clear_all_message)) },
            confirmButton = {
                TextButton(onClick = {
                    view.hapticClick()
                    viewModel.clearAll()
                    showClearDialog = false
                }) {
                    Text(
                        stringResource(R.string.log_clear_all_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showClearCurrentDialog) {
        AlertDialog(
            onDismissRequest = { showClearCurrentDialog = false },
            title = { Text(stringResource(R.string.log_clear)) },
            text = { Text(stringResource(R.string.log_clear_current_message)) },
            confirmButton = {
                TextButton(onClick = {
                    view.hapticClick()
                    viewModel.clearCurrent()
                    showClearCurrentDialog = false
                }) {
                    Text(
                        stringResource(R.string.log_clear_current_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCurrentDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (isPaused) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .hapticClickable { viewModel.togglePause() }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Outlined.PauseCircle,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
                Spacer(modifier = Modifier.size(6.dp))
                Text(
                    text = stringResource(R.string.log_paused_banner),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        FilterBar(
            archives = archives,
            selected = selected,
            onSelect = { viewModel.selectArchive(it) },
            filterLevel = filterLevel,
            onFilterLevel = { viewModel.setFilterLevel(it) },
            onClear = { view.hapticClick(); showClearCurrentDialog = true },
        )

        if (logs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.log_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            SelectionContainer {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                    // Newest log on top: paint item-0 at the bottom so the
                    // chronologically-last entry renders first on screen.
                    reverseLayout = true,
                ) {
                    itemsIndexed(logs) { _, entry -> LogRow(entry) }
                }
            }
        }
    }
}

@Composable
private fun FilterBar(
    archives: List<LogArchive.Segment>,
    selected: LogArchive,
    onSelect: (LogArchive) -> Unit,
    filterLevel: LogLevelFilter,
    onFilterLevel: (LogLevelFilter) -> Unit,
    onClear: () -> Unit,
) {
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        var archiveOpen by remember { mutableStateOf(false) }
        val archiveLabel = when (selected) {
            LogArchive.Live -> stringResource(R.string.log_realtime)
            is LogArchive.Segment -> LogViewModel.segmentLabel(selected.startMs)
        }
        Text(
            stringResource(R.string.log_source),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box {
            Text(
                text = archiveLabel,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .hapticClickable { archiveOpen = true }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            DropdownMenu(expanded = archiveOpen, onDismissRequest = { archiveOpen = false }) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.log_realtime),
                            fontWeight = if (selected is LogArchive.Live) FontWeight.Bold else FontWeight.Normal,
                        )
                    },
                    onClick = {
                        view.hapticClick()
                        onSelect(LogArchive.Live)
                        archiveOpen = false
                    },
                )
                archives.forEach { seg ->
                    val isSel = (selected as? LogArchive.Segment)?.startMs == seg.startMs
                    DropdownMenuItem(
                        text = {
                            Text(
                                LogViewModel.segmentLabel(seg.startMs),
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            view.hapticClick()
                            onSelect(seg)
                            archiveOpen = false
                        },
                    )
                }
            }
        }

        Text(
            stringResource(R.string.log_level),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        var levelOpen by remember { mutableStateOf(false) }
        Box {
            Text(
                text = filterLevel.displayName,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(levelColor(filterLevel).copy(alpha = 0.2f))
                    .hapticClickable { levelOpen = true }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = levelColor(filterLevel),
            )
            DropdownMenu(expanded = levelOpen, onDismissRequest = { levelOpen = false }) {
                LogLevelFilter.entries.forEach { level ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                level.displayName,
                                color = levelColor(level),
                                fontWeight = if (level == filterLevel) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            view.hapticClick()
                            onFilterLevel(level)
                            levelOpen = false
                        },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        IconButton(
            onClick = onClear,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                Icons.Outlined.ClearAll,
                contentDescription = stringResource(R.string.log_clear),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun levelColor(level: LogLevelFilter): Color = when (level) {
    LogLevelFilter.VERBOSE -> MaterialTheme.colorScheme.outline
    LogLevelFilter.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
    LogLevelFilter.INFO -> MaterialTheme.colorScheme.primary
    LogLevelFilter.WARN -> Color(0xFFFFAB40)
    LogLevelFilter.ERROR -> Color(0xFFFF5252)
}

private fun levelName(c: Char): String = when (c) {
    'V' -> "VERBOSE"
    'D' -> "DEBUG"
    'I' -> "INFO"
    'W' -> "WARN"
    'E' -> "ERROR"
    'F' -> "FATAL"
    else -> c.toString()
}

@Composable
private fun LogRow(entry: AppLogEntry) {
    val color = when (entry.level) {
        'E', 'F' -> Color(0xFFFF5252)
        'W' -> Color(0xFFFFAB40)
        'I' -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SourceBadge(entry.source)
        Text(
            text = "${entry.time} ${levelName(entry.level)}/${entry.tag}: ${entry.message}",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = color,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Tiny `A` / `D` chip telling the reader whether a line came from the
 * App's own log sink or the daemon's logtap. App rows are blue, daemon
 * rows are violet — both subtle so they don't compete with the level
 * colour on the message itself.
 */
@Composable
private fun SourceBadge(source: AppLogEntry.Source) {
    val (label, bg) = when (source) {
        AppLogEntry.Source.App -> "A" to Color(0xFF42A5F5)
        AppLogEntry.Source.Daemon -> "D" to Color(0xFFAB47BC)
    }
    Box(
        modifier = Modifier
            .size(width = 14.dp, height = 14.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(bg.copy(alpha = 0.25f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            lineHeight = 9.sp,
            fontWeight = FontWeight.Bold,
            color = bg,
        )
    }
}
