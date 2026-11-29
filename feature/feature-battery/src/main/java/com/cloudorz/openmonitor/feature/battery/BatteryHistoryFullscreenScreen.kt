package com.cloudorz.openmonitor.feature.battery

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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

/**
 * Landscape-locked host for [BatteryHistoryChart]. Mirrors the pattern in
 * `feature-fps/FpsChartFullscreenScreen` — rotate on enter, restore on
 * exit, back button top-left, chart fills the rest. Reuses the caller's
 * subscription: it spins up its own [BatteryViewModel] via Hilt so the
 * same ChartData / BatteryStatus flows feed this screen independently
 * of whatever else is subscribed.
 */
@Composable
fun BatteryHistoryFullscreenScreen(
    onBack: () -> Unit,
    viewModel: BatteryViewModel = hiltViewModel(),
) {
    val chartData by viewModel.chartData.collectAsStateWithLifecycle()
    val battery by viewModel.batteryStatus.collectAsStateWithLifecycle()
    val estimation by viewModel.estimation.collectAsStateWithLifecycle()
    val selectedRange by viewModel.timeRange.collectAsStateWithLifecycle()
    val appUsageList by viewModel.appUsageList.collectAsStateWithLifecycle()

    // Icon cache — same reduction as BatteryScreen so the chart's app
    // markers resolve their PNGs.
    val appIcons = appUsageList.mapNotNull { e -> e.iconBitmap?.let { e.packageName to it } }.toMap()

    val context = LocalContext.current
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val original = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        onDispose { activity?.requestedOrientation = original }
    }

    val view = LocalView.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 56.dp, top = 8.dp, end = 16.dp, bottom = 8.dp),
        ) {
            BatteryHistoryChart(
                points = chartData,
                battery = battery,
                estimation = estimation,
                selectedRange = selectedRange,
                appIcons = appIcons,
                onRangeSelected = { viewModel.setTimeRange(it) },
                fullscreen = true,
            )
        }

        IconButton(
            onClick = { view.hapticClick(); onBack() },
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.nav_back),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}
