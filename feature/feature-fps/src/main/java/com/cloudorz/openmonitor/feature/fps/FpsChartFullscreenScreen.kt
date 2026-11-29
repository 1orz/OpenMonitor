package com.cloudorz.openmonitor.feature.fps

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.ui.hapticClick

@Composable
fun FpsChartFullscreenScreen(
    sessionId: String,
    chartType: String,
    onBack: () -> Unit,
    viewModel: FpsSessionDetailViewModel = hiltViewModel(),
) {
    LaunchedEffect(sessionId) { viewModel.initSessionId(sessionId) }
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Lock to landscape while this screen is active; restore on dispose.
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val original = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = original
        }
    }

    val section = runCatching { ChartSection.valueOf(chartType) }.getOrNull()
    val view = LocalView.current
    // Honour the detail screen's "Session Events" toggle: hidden there means
    // no timeline markers here either.
    val showSessionEvents = remember { !isChartSectionHidden(context, ChartSection.SESSION_EVENTS) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding(),
    ) {
        when {
            state.loading -> {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.records.isEmpty() || section == null -> {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text(
                        stringResource(R.string.no_recording_sessions),
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            else -> {
                val timelineMarkers = rememberTimelineChartMarkers(state.records, state.timelineEvents)
                ProvideVicoThemeWithTimeline(if (showSessionEvents) timelineMarkers else emptyList()) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(start = 56.dp, top = 12.dp, end = 16.dp, bottom = 12.dp),
                    ) {
                        RenderFullscreenChart(section, state)
                    }
                }
            }
        }

        IconButton(
            onClick = { view.hapticClick(); onBack() },
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.nav_back),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
private fun RenderFullscreenChart(section: ChartSection, state: FpsSessionDetailState) {
    val records = state.records
    when (section) {
        ChartSection.FPS_TEMP -> FpsTempChart(records, fullscreen = true)
        ChartSection.FRAME_TIME -> FrameTimeChart(records, fullscreen = true)
        ChartSection.CPU_GPU -> CpuGpuUsageChart(records, state.cpuClusters, fullscreen = true)
        ChartSection.CPU_GPU_FREQ -> CpuGpuFreqChart(records, state.cpuClusters, fullscreen = true)
        ChartSection.CPU_CYCLES -> CpuCyclesChart(records, state.cpuClusters, fullscreen = true)
        ChartSection.GPU_FREQ_USAGE -> GpuFreqUsageChart(records, fullscreen = true)
        ChartSection.JANK -> JankChart(records, fullscreen = true)
        ChartSection.POWER -> PowerBatteryChart(records, fullscreen = true)
        ChartSection.CURRENT -> BatteryCurrentChart(records, fullscreen = true)
        ChartSection.TEMPERATURE -> TemperatureChart(records, fullscreen = true)
        ChartSection.DDR_FREQ -> DdrFreqChart(records, fullscreen = true)
        ChartSection.MEMORY -> MemoryChart(records, fullscreen = true)
        ChartSection.SESSION_EVENTS, ChartSection.THREAD_USAGE -> Unit
    }
}
