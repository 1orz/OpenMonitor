package com.cloudorz.openmonitor.feature.fps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.datasource.AppInfoResolver
import com.cloudorz.openmonitor.core.data.datasource.DisplayDataSource
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.data.repository.ThermalRepository
import com.cloudorz.openmonitor.core.model.display.LiveDisplayState
import com.cloudorz.openmonitor.core.model.thermal.ThermalStatusInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalThrottleLevel
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.ui.component.thermalHeadroomColor
import com.cloudorz.openmonitor.core.ui.component.thermalLevelColor
import com.cloudorz.openmonitor.core.ui.component.thermalLevelLabelRes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** What the BASIC (no daemon) FPS page can honestly show. */
data class BasicDisplayUi(
    val display: LiveDisplayState = LiveDisplayState(),
    val thermal: ThermalStatusInfo = ThermalStatusInfo(),
    val foregroundLabel: String? = null,
)

/**
 * Root-free stand-in for the FPS page: live panel refresh rate, framework
 * thermal throttling / headroom and the foreground app. Deliberately shows
 * no "FPS" number — other apps' frame rate needs SurfaceFlinger access,
 * which only shell / system have.
 */
@HiltViewModel
class BasicDisplayViewModel @Inject constructor(
    displayDataSource: DisplayDataSource,
    thermalRepository: ThermalRepository,
    monitorDataSource: MonitorDataSource,
    appInfoResolver: AppInfoResolver,
) : ViewModel() {

    val ui: StateFlow<BasicDisplayUi> = combine(
        displayDataSource.observeLiveDisplay()
            .catch { emit(LiveDisplayState()) },
        thermalRepository.observeThermalStatus()
            .onStart { emit(ThermalStatusInfo()) }
            .catch { emit(ThermalStatusInfo()) },
        monitorDataSource.foregroundPackage()
            .map { pkg -> pkg?.let { appInfoResolver.resolveLabel(it).ifEmpty { it } } }
            .flowOn(Dispatchers.IO)
            .onStart { emit(null) }
            .catch { emit(null) },
    ) { display, thermal, fg ->
        BasicDisplayUi(display = display, thermal = thermal, foregroundLabel = fg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BasicDisplayUi())
}

@Composable
internal fun BasicDisplayPanel(viewModel: BasicDisplayViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.basic_fps_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.basic_fps_explain),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))

            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = if (ui.display.refreshRateHz > 0f) "%.0f".format(ui.display.refreshRateHz) else "—",
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Hz · " + stringResource(R.string.basic_fps_panel_refresh),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            if (ui.display.maxRefreshRateHz > 0f) {
                PanelRow(
                    label = stringResource(R.string.basic_fps_max_refresh),
                    value = "%.0f Hz".format(ui.display.maxRefreshRateHz),
                )
            }
            ui.display.hasArrSupport?.let { arr ->
                PanelRow(
                    label = stringResource(R.string.basic_fps_arr),
                    value = stringResource(if (arr) R.string.supported else R.string.not_supported),
                )
            }
            ui.display.hdrSdrRatio?.let { ratio ->
                PanelRow(label = stringResource(R.string.basic_fps_hdr_ratio), value = "%.2f×".format(ratio))
            }
            PanelRow(
                label = stringResource(R.string.basic_fps_foreground),
                value = ui.foregroundLabel ?: stringResource(R.string.basic_usage_access_title),
            )
            val level = ui.thermal.level
            if (level != ThermalThrottleLevel.UNKNOWN) {
                PanelRow(
                    label = stringResource(R.string.basic_thermal_status),
                    value = stringResource(thermalLevelLabelRes(level)),
                    valueColor = thermalLevelColor(level),
                )
            }
            ui.thermal.headroom?.let { headroom ->
                val color = thermalHeadroomColor(headroom)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.basic_thermal_headroom),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(96.dp),
                    )
                    LinearProgressIndicator(
                        progress = { headroom.coerceIn(0f, 1f) },
                        modifier = Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = color,
                        trackColor = MaterialTheme.colorScheme.surface,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "%.0f%%".format(headroom * 100f),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = color,
                    )
                }
                Text(
                    text = stringResource(R.string.basic_thermal_headroom_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

@Composable
private fun PanelRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = if (valueColor == Color.Unspecified) MaterialTheme.colorScheme.onSurface else valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
