package com.cloudorz.openmonitor.feature.fps

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.model.fps.FpsFrameRecord
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.core.ui.theme.ChartGreen
import com.patrykandpatrick.vico.compose.common.ProvideVicoTheme
import com.patrykandpatrick.vico.compose.m3.common.rememberM3VicoTheme
import kotlinx.coroutines.launch

@Composable
fun FpsThreadUsageScreen(
    sessionId: String,
    modifier: Modifier = Modifier,
    viewModel: FpsThreadUsageViewModel = hiltViewModel(),
    onProvideTopBarActions: (@Composable () -> Unit) -> Unit = {},
) {
    LaunchedEffect(sessionId) { viewModel.initSessionId(sessionId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var contentBounds by remember { mutableStateOf(Rect.Zero) }
    var showSaveMenu by remember { mutableStateOf(false) }

    val canShare = state.threads.isNotEmpty()
    val actions: @Composable () -> Unit = {
        Box {
            IconButton(
                onClick = { view.hapticClick(); showSaveMenu = true },
                enabled = canShare,
            ) {
                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.fps_share))
            }
            DropdownMenu(
                expanded = showSaveMenu,
                onDismissRequest = { showSaveMenu = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.fps_share_as_image)) },
                    onClick = {
                        showSaveMenu = false
                        scope.launch {
                            val content = captureLongScreenshot(view, scrollState, contentBounds)
                            val banner = createExportBanner(context, content.width)
                            val composed = prependBanner(banner, content)
                            banner.recycle()
                            content.recycle()
                            viewModel.shareImage(
                                bitmap = composed,
                                onReady = { uri -> launchShareIntent(context, uri, "image/png") },
                                onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.fps_share_as_csv)) },
                    onClick = {
                        showSaveMenu = false
                        viewModel.shareCsv(
                            onReady = { uri -> launchShareIntent(context, uri, "text/csv") },
                            onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.TableChart, contentDescription = null) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.fps_save_as_image)) },
                    onClick = {
                        showSaveMenu = false
                        scope.launch {
                            val content = captureLongScreenshot(view, scrollState, contentBounds)
                            val banner = createExportBanner(context, content.width)
                            val composed = prependBanner(banner, content)
                            banner.recycle()
                            content.recycle()
                            viewModel.saveImageToDownloads(composed) { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Save, contentDescription = null) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.fps_save_as_csv)) },
                    onClick = {
                        showSaveMenu = false
                        viewModel.saveCsvToDownloads { msg ->
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Save, contentDescription = null) },
                )
            }
        }
    }
    LaunchedEffect(Unit) { onProvideTopBarActions(actions) }
    DisposableEffect(Unit) { onDispose { onProvideTopBarActions {} } }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            state.loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.threads.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.fps_thread_usage_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            else -> {
                ProvideVicoTheme(rememberM3VicoTheme()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { coords -> contentBounds = coords.boundsInRoot() }
                            .verticalScroll(scrollState)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        state.threads.forEachIndexed { index, thread ->
                            ThreadRow(thread)
                            if (index < state.threads.lastIndex) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ThreadRow(thread: FpsThreadSeries) {
    val fakeRecords = remember(thread.firstTimestamp, thread.series.size) {
        // VicoLineChart only reads `timestamp` from the records list to drive
        // its bottom-axis formatter. The series is bucketed at 1 Hz, so
        // synthesise one record per bucket with a synthetic 1 s timestamp
        // step rooted at the thread's first sample.
        List(thread.series.size) { i -> emptyFpsRecordAt(thread.firstTimestamp + i * 1000L) }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                thread.name.ifEmpty { "tid:${thread.tid}" },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                "  ${thread.tid}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                "AVG:%.1f%% MAX:%.1f%%".format(thread.avgPct, thread.maxPct),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        VicoLineChart(
            records = fakeRecords,
            seriesData = listOf(thread.series),
            seriesColors = listOf(ChartGreen),
            seriesLabels = listOf(""),
            fixedMaxY = 100.0,
            modifier = Modifier
                .fillMaxWidth()
                .height(100.dp)
                .padding(top = 4.dp),
        )
    }
}

private fun emptyFpsRecordAt(ts: Long): FpsFrameRecord = FpsFrameRecord(
    timestamp = ts,
    fps = 0.0,
    jankCount = 0,
    bigJankCount = 0,
    maxFrameTimeMs = 0,
    frameTimesMs = emptyList(),
    cpuLoad = 0.0,
    cpuTemp = 0.0,
    gpuLoad = 0.0,
    gpuTemp = 0.0,
    gpuFreqMhz = 0,
    batteryCapacity = 0,
    batteryCurrentMa = 0,
    batteryTemp = 0.0,
    powerW = 0.0,
    cpuCoreLoads = emptyList(),
    cpuCoreFreqsMhz = emptyList(),
)
