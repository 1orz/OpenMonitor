package com.cloudorz.openmonitor.feature.process

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import com.cloudorz.openmonitor.core.data.datasource.appInfoResolver
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.platform.LocalView
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.core.ui.hapticClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.model.process.ProcessFilterMode
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.ui.theme.ChartGreen
import com.cloudorz.openmonitor.core.ui.theme.ChartRed

@Composable
fun ProcessScreen(
    onProcessClick: (Int) -> Unit = {},
    viewModel: ProcessViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    ProcessScreenContent(
        uiState = uiState,
        onSearchQueryChanged = viewModel::onSearchQueryChanged,
        onSortByChanged = viewModel::onSortByChanged,
        onFilterModeChanged = viewModel::onFilterModeChanged,
        onProcessSelected = { onProcessClick(it.pid) },
        modifier = Modifier,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProcessScreenContent(
    uiState: ProcessUiState,
    onSearchQueryChanged: (String) -> Unit,
    onSortByChanged: (SortBy) -> Unit,
    onFilterModeChanged: (ProcessFilterMode) -> Unit,
    onProcessSelected: (ProcessInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    Column(modifier = modifier.fillMaxSize()) {
        ProcessSearchBar(
            query = uiState.searchQuery,
            processCount = uiState.filteredProcesses.size,
            onQueryChanged = onSearchQueryChanged,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )

        FilterAndSortChipsRow(
            selectedSort = uiState.sortBy,
            selectedFilter = uiState.filterMode,
            onSortSelected = onSortByChanged,
            onFilterSelected = onFilterModeChanged,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
        )

        // Loading or list
        AnimatedVisibility(
            visible = uiState.isLoading,
            enter = fadeIn(animationSpec = tween(300)),
            exit = fadeOut(animationSpec = tween(300)),
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }

        AnimatedVisibility(
            visible = !uiState.isLoading,
            enter = fadeIn(animationSpec = tween(300)),
            exit = fadeOut(animationSpec = tween(300)),
        ) {
            if (uiState.filteredProcesses.isEmpty()) {
                EmptyState(
                    query = uiState.searchQuery,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                ProcessList(
                    processes = uiState.filteredProcesses,
                    onProcessClick = onProcessSelected,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun ProcessSearchBar(
    query: String,
    processCount: Int,
    onQueryChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier.height(40.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = stringResource(R.string.process_search),
                modifier = Modifier.size(18.dp),
                tint = onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f)) {
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChanged,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.merge(
                        MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.process_search_hint, processCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = onSurfaceVariant,
                    )
                }
            }
            if (query.isNotEmpty()) {
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.process_clear_search),
                    modifier = Modifier
                        .size(18.dp)
                        .clickable { view.hapticClick(); onQueryChanged("") },
                    tint = onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterAndSortChipsRow(
    selectedSort: SortBy,
    selectedFilter: ProcessFilterMode,
    onSortSelected: (SortBy) -> Unit,
    onFilterSelected: (ProcessFilterMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ProcessFilterMode.entries.forEach { mode ->
            FilterChip(
                selected = selectedFilter == mode,
                onClick = { view.hapticClick(); onFilterSelected(mode) },
                label = {
                    Text(
                        text = when (mode) {
                            ProcessFilterMode.ALL -> stringResource(R.string.process_filter_all)
                            ProcessFilterMode.APP_ONLY -> stringResource(R.string.process_filter_app)
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
                modifier = Modifier.height(28.dp),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ),
            )
        }

        SortBy.entries.forEach { sort ->
            FilterChip(
                selected = selectedSort == sort,
                onClick = { view.hapticClick(); onSortSelected(sort) },
                label = {
                    Text(
                        text = when (sort) {
                            SortBy.CPU -> stringResource(R.string.process_sort_cpu)
                            SortBy.MEMORY -> stringResource(R.string.process_sort_memory)
                            SortBy.NAME -> stringResource(R.string.process_sort_name)
                            SortBy.PID -> stringResource(R.string.process_sort_pid)
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
                modifier = Modifier.height(28.dp),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            )
        }
    }
}

@Composable
private fun ProcessList(
    processes: List<ProcessInfo>,
    onProcessClick: (ProcessInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    // Capture pre-layout anchor: with `key` set, LazyColumn pins the previously-first
    // visible row when the sort order changes, which makes a top-anchored user
    // perceive being scrolled down. Snap back to true index 0 when the data refreshes.
    // derivedStateOf ensures we only recompose when the boolean flips, not on every scroll.
    val wasAtTop by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 &&
                listState.firstVisibleItemScrollOffset == 0
        }
    }
    LaunchedEffect(processes) {
        if (wasAtTop) listState.scrollToItem(0)
    }

    LazyColumn(
        modifier = modifier,
        state = listState,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(
            items = processes,
            key = { it.pid },
        ) { process ->
            ProcessListItem(
                process = process,
                onClick = { onProcessClick(process) },
                modifier = Modifier
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ProcessListItem(
    process: ProcessInfo,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appIcon = remember(process.packageName) {
        if (process.isAndroidApp) context.appInfoResolver().resolveIcon(process.packageName) else null
    }

    Row(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .hapticClickable(onClick = onClick)
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                shape = MaterialTheme.shapes.small,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val iconShape = RoundedCornerShape(8.dp)
        if (appIcon != null) {
            Image(
                bitmap = appIcon.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(iconShape),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(iconShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Memory,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Process name and PID
        Column(
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = process.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "PID: ${process.pid}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        // CPU% with color coding
        Column(
            horizontalAlignment = Alignment.End,
        ) {
            Text(
                text = "%.1f%%".format(process.cpuPercent),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = cpuColor(process.cpuPercent),
            )
            Text(
                text = "%.1f MB".format(process.rssMB),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyState(
    query: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (query.isNotEmpty()) stringResource(R.string.process_empty_search, query)
                else stringResource(R.string.process_empty),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun cpuColor(cpuPercent: Double): Color =
    if (cpuPercent >= 75.0) ChartRed else ChartGreen
