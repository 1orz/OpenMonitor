package com.cloudorz.openmonitor.feature.fps

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.set
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withSave
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import com.cloudorz.openmonitor.core.data.datasource.appInfoResolver
import com.cloudorz.openmonitor.core.data.fps.FpsMetricsSample
import com.cloudorz.openmonitor.core.data.fps.FpsSessionMetrics
import com.cloudorz.openmonitor.core.data.fps.FpsSessionMetricsResult
import com.cloudorz.openmonitor.core.data.fps.JankSource
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.model.fps.FpsFrameRecord
import com.cloudorz.openmonitor.core.model.fps.FpsWatchSession
import com.cloudorz.openmonitor.core.ui.R
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.core.ui.hapticClickable
import com.cloudorz.openmonitor.core.ui.theme.ChartGreen
import com.cloudorz.openmonitor.core.ui.theme.ChartRed
import com.cloudorz.openmonitor.core.ui.theme.ChartYellow
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.Scroll
import com.patrykandpatrick.vico.compose.cartesian.Zoom
import com.patrykandpatrick.vico.compose.cartesian.axis.Axis
import com.patrykandpatrick.vico.compose.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.compose.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.compose.cartesian.data.lineModel
import com.patrykandpatrick.vico.compose.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.marker.CartesianMarkerController
import com.patrykandpatrick.vico.compose.cartesian.marker.rememberDefaultCartesianMarker
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.compose.common.Fill
import com.patrykandpatrick.vico.compose.common.Insets
import com.patrykandpatrick.vico.compose.common.LegendItem
import com.patrykandpatrick.vico.compose.common.component.ShapeComponent
import com.patrykandpatrick.vico.compose.common.component.rememberLineComponent
import com.patrykandpatrick.vico.compose.common.component.rememberTextComponent
import com.patrykandpatrick.vico.compose.common.data.ExtraStore
import com.patrykandpatrick.vico.compose.common.rememberHorizontalLegend
import com.patrykandpatrick.vico.compose.common.vicoTheme
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianLayerRangeProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.Context
import androidx.core.content.edit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val FpsColor = Color(0xFF42A5F5)
private val TempColor = Color(0xFFFF7043)
private val CpuColor = Color(0xFFAB47BC)
private val GpuColor = Color(0xFF26A69A)
private val PowerColor = Color(0xFF5C6BC0)
private val BatteryColor = Color(0xFF66BB6A)
private val CurrentColor = Color(0xFF29B6F6)
private val BatTempColor = Color(0xFFFFA726)
private val GpuTempColor = Color(0xFFEC407A)
private val DdrColor = Color(0xFF7E57C2)
private val MemUsageColor = Color(0xFF8D6E63)
private val MemUsedColor = Color(0xFFBCAAA4)

private val CoreColors = listOf(
    Color(0xFF42A5F5), Color(0xFFFF7043), Color(0xFF66BB6A),
    Color(0xFFAB47BC), Color(0xFFFFA726), Color(0xFFEF5350),
    Color(0xFF26C6DA), Color(0xFF8D6E63),
)

private val ClusterColors = listOf(
    Color(0xFF42A5F5), Color(0xFFFF7043), Color(0xFF66BB6A),
    Color(0xFFAB47BC),
)

private val LegendLabelKey = ExtraStore.Key<List<String>>()

private const val CHART_PREFS = "fps_chart_prefs"

/** Whether the user hid [section] via the detail screen's section options ("section_vis"). */
internal fun isChartSectionHidden(context: android.content.Context, section: ChartSection): Boolean =
    context.getSharedPreferences(CHART_PREFS, android.content.Context.MODE_PRIVATE)
        .getStringSet("section_vis", null)
        ?.contains(section.name) == true

@Composable
private fun rememberPersistedVisibility(
    prefKey: String,
    allKeys: List<String>,
): SnapshotStateMap<String, Boolean> {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(CHART_PREFS, android.content.Context.MODE_PRIVATE) }
    return remember(prefKey) {
        mutableStateMapOf<String, Boolean>().apply {
            val hidden = prefs.getStringSet("series_$prefKey", null)
            if (hidden != null) {
                allKeys.forEach { put(it, it !in hidden) }
            }
        }
    }
}

private fun persistVisibility(
    context: android.content.Context,
    prefKey: String,
    visibility: Map<String, Boolean>,
) {
    val prefs = context.getSharedPreferences(CHART_PREFS, android.content.Context.MODE_PRIVATE)
    val hidden = visibility.filterValues { !it }.keys
    prefs.edit { putStringSet("series_$prefKey", hidden) }
}

internal enum class ChartSection(val labelRes: Int) {
    FPS_TEMP(R.string.fps_section_fps_temp),
    FRAME_TIME(R.string.fps_section_frame_time),
    CPU_GPU(R.string.fps_section_cpu_gpu),
    CPU_GPU_FREQ(R.string.fps_section_cpu_gpu_freq),
    CPU_CYCLES(R.string.fps_section_cpu_cycles),
    GPU_FREQ_USAGE(R.string.fps_section_gpu_freq_usage),
    JANK(R.string.fps_section_jank),
    POWER(R.string.fps_section_power),
    CURRENT(R.string.fps_section_current),
    TEMPERATURE(R.string.fps_section_temperature),
    DDR_FREQ(R.string.fps_section_ddr_freq),
    MEMORY(R.string.fps_section_memory),
    SESSION_EVENTS(R.string.fps_section_session_events),
    THREAD_USAGE(R.string.fps_section_thread_usage),
}

@Composable
fun FpsSessionDetailScreen(
    sessionId: String? = null,
    viewModel: FpsSessionDetailViewModel = hiltViewModel(),
    onProvideTopBarActions: (@Composable () -> Unit) -> Unit = {},
    onFullscreenChart: (chartType: String) -> Unit = {},
    onNavigateThreadUsage: (sessionId: String) -> Unit = {},
) {
    if (sessionId != null) {
        androidx.compose.runtime.LaunchedEffect(sessionId) { viewModel.initSessionId(sessionId) }
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    var showSectionOptions by remember { mutableStateOf(false) }
    var showSaveMenu by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    var contentBounds by remember { mutableStateOf(Rect.Zero) }
    val scope = rememberCoroutineScope()

    val actions: @Composable () -> Unit = {
        IconButton(onClick = { view.hapticClick(); showSectionOptions = true }) {
            Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.fps_chart_options))
        }
        Box {
            IconButton(onClick = { view.hapticClick(); showSaveMenu = true }) {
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

    FpsSessionDetailContent(
        state = state,
        scrollState = scrollState,
        onContentPositioned = { contentBounds = it },
        showSectionOptions = showSectionOptions,
        onDismissSectionOptions = { showSectionOptions = false },
        onFullscreenChart = onFullscreenChart,
        sessionIdArg = sessionId,
        onNavigateThreadUsage = onNavigateThreadUsage,
    )
}

internal fun launchShareIntent(context: android.content.Context, uri: android.net.Uri, mimeType: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newRawUri(null, uri)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = android.content.Intent.createChooser(
        intent,
        context.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_share),
    ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
    context.startActivity(chooser)
}

internal suspend fun captureLongScreenshot(
    view: android.view.View,
    scrollState: ScrollState,
    contentBounds: Rect,
): Bitmap {
    val rootView = view.rootView
    val contentTop = contentBounds.top.toInt()
    val contentLeft = contentBounds.left.toInt()
    val viewportH = contentBounds.height.toInt()
    val contentW = contentBounds.width.toInt()
    val totalH = viewportH + scrollState.maxValue

    if (totalH <= 0 || contentW <= 0) {
        return createBitmap(1, 1)
    }

    val result = createBitmap(contentW, totalH)
    val resultCanvas = Canvas(result)
    val originalScroll = scrollState.value
    var resultY = 0

    // One reusable viewport-sized frame instead of allocating+recycling a full
    // ~window-sized bitmap on every scroll step (that churn is what risked OOM
    // / GC stalls on long sessions). eraseColor() clears it before each redraw.
    val frame = createBitmap(rootView.width, rootView.height)
    val frameCanvas = Canvas(frame)
    try {
        while (resultY < totalH) {
            scrollState.scrollTo(resultY)
            delay(200)
            val actualScroll = scrollState.value

            val offsetInViewport = resultY - actualScroll
            val captureH = minOf(viewportH - offsetInViewport, totalH - resultY)

            frame.eraseColor(0)
            rootView.draw(frameCanvas)

            val src = android.graphics.Rect(
                contentLeft, contentTop + offsetInViewport,
                contentLeft + contentW, contentTop + offsetInViewport + captureH,
            )
            val dst = android.graphics.Rect(0, resultY, contentW, resultY + captureH)
            resultCanvas.drawBitmap(frame, src, dst, null)

            resultY += captureH
        }
    } finally {
        frame.recycle()
    }

    scrollState.scrollTo(originalScroll)
    return result
}

@Composable
private fun FpsSessionDetailContent(
    state: FpsSessionDetailState,
    scrollState: ScrollState,
    onContentPositioned: (Rect) -> Unit,
    showSectionOptions: Boolean = false,
    onDismissSectionOptions: () -> Unit = {},
    onFullscreenChart: (chartType: String) -> Unit = {},
    sessionIdArg: String? = null,
    onNavigateThreadUsage: (sessionId: String) -> Unit = {},
) {
    val session = state.session
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val context = LocalContext.current
    val sectionVisibility = remember {
        val prefs = context.getSharedPreferences(CHART_PREFS, android.content.Context.MODE_PRIVATE)
        val hidden = prefs.getStringSet("section_vis", null) ?: emptySet()
        mutableStateMapOf<ChartSection, Boolean>().apply {
            ChartSection.entries.forEach { put(it, it.name !in hidden) }
        }
    }

    if (showSectionOptions) {
        SectionOptionsDialog(
            visibility = sectionVisibility,
            onDismiss = {
                onDismissSectionOptions()
                val prefs = context.getSharedPreferences(CHART_PREFS, android.content.Context.MODE_PRIVATE)
                val hidden = sectionVisibility.filterValues { !it }.keys.map { it.name }.toSet()
                prefs.edit { putStringSet("section_vis", hidden) }
            },
        )
    }

    if (state.loading) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val records = state.records
    if (records.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            Text(stringResource(R.string.no_recording_sessions), color = MaterialTheme.colorScheme.outline)
        }
        return
    }

    // Session metrics walk every stored frame (hundreds of thousands for a long
    // session): compute once, off the main thread, and share with both cards.
    val fpsStats by produceState<FpsStats?>(null, records) {
        value = withContext(Dispatchers.Default) { computeFpsStats(records) }
    }

    var chartsReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(400)
        chartsReady = true
    }

    // Session-timeline markers drawn on every chart below (hidden together
    // with the event list via the "Session Events" section toggle).
    val showSessionEvents = sectionVisibility[ChartSection.SESSION_EVENTS] != false
    val allTimelineMarkers = rememberTimelineChartMarkers(records, state.timelineEvents)
    val timelineMarkers = if (showSessionEvents) allTimelineMarkers else emptyList()

    ProvideVicoThemeWithTimeline(timelineMarkers) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords -> onContentPositioned(coords.boundsInRoot()) }
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.deviceInfo?.let { DeviceInfoCard(it) }
            if (session != null) SessionHeaderCard(session, dateFormat)
            fpsStats?.let { stats ->
                PerformanceScoreCard(records, stats)
                StatsGridCard(stats)
            }
            AppSwitchTimeline(records)
            if (sectionVisibility[ChartSection.FPS_TEMP] != false) {
                if (chartsReady) FpsTempChart(records, onFullscreen = { onFullscreenChart(ChartSection.FPS_TEMP.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.FRAME_TIME] != false) {
                if (chartsReady) {
                    FrameTimeChart(records, onFullscreen = { onFullscreenChart(ChartSection.FRAME_TIME.name) })
                    PerFrameBarCard(records)
                } else {
                    ChartSkeleton()
                }
            }
            if (sectionVisibility[ChartSection.CPU_GPU] != false) {
                if (chartsReady) CpuGpuUsageChart(records, state.cpuClusters, onFullscreen = { onFullscreenChart(ChartSection.CPU_GPU.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.CPU_GPU_FREQ] != false) {
                if (chartsReady) CpuGpuFreqChart(records, state.cpuClusters, onFullscreen = { onFullscreenChart(ChartSection.CPU_GPU_FREQ.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.CPU_CYCLES] != false) {
                if (chartsReady) CpuCyclesChart(records, state.cpuClusters, onFullscreen = { onFullscreenChart(ChartSection.CPU_CYCLES.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.GPU_FREQ_USAGE] != false) {
                if (chartsReady) GpuFreqUsageChart(records, onFullscreen = { onFullscreenChart(ChartSection.GPU_FREQ_USAGE.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.JANK] != false) {
                if (chartsReady) JankChart(records, onFullscreen = { onFullscreenChart(ChartSection.JANK.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.POWER] != false) {
                if (chartsReady) PowerBatteryChart(records, onFullscreen = { onFullscreenChart(ChartSection.POWER.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.CURRENT] != false) {
                if (chartsReady) BatteryCurrentChart(records, onFullscreen = { onFullscreenChart(ChartSection.CURRENT.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.TEMPERATURE] != false) {
                if (chartsReady) TemperatureChart(records, onFullscreen = { onFullscreenChart(ChartSection.TEMPERATURE.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.DDR_FREQ] != false) {
                if (chartsReady) DdrFreqChart(records, onFullscreen = { onFullscreenChart(ChartSection.DDR_FREQ.name) }) else ChartSkeleton()
            }
            if (sectionVisibility[ChartSection.MEMORY] != false) {
                if (chartsReady) MemoryChart(records, onFullscreen = { onFullscreenChart(ChartSection.MEMORY.name) }) else ChartSkeleton()
            }
            if (showSessionEvents) {
                SessionTimelineCard(records, state.timelineEvents)
            }
            if (sectionVisibility[ChartSection.THREAD_USAGE] != false) {
                val resolvedId = state.session?.sessionId ?: sessionIdArg
                if (!resolvedId.isNullOrBlank()) {
                    ThreadUsageEntryCard(onClick = { onNavigateThreadUsage(resolvedId) })
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ChartSkeleton() {
    Card(
        Modifier.fillMaxWidth().height(220.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
            )
        }
    }
}

// ---- Device Info Card ----

@Composable
private fun DeviceInfoCard(info: SessionDeviceInfo) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            DeviceInfoCell(stringResource(R.string.fps_detail_platform), info.cpuName)
            DeviceInfoCell(stringResource(R.string.fps_detail_model), info.deviceName)
            DeviceInfoCell(stringResource(R.string.fps_detail_os), info.osVersion)
        }
    }
}

@Composable
private fun DeviceInfoCell(label: String, value: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.widthIn(max = 120.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            fontSize = 10.sp,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---- Session Header ----

@Composable
private fun SessionHeaderCard(session: FpsWatchSession, dateFormat: SimpleDateFormat) {
    val context = LocalContext.current
    val bitmap = remember(session.packageName) {
        if (session.packageName.isEmpty()) null
        else context.appInfoResolver().resolveIcon(session.packageName)
    }

    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            if (bitmap != null) {
                Image(
                    painter = BitmapPainter(bitmap.asImageBitmap()),
                    contentDescription = null,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // App name + version on same line
                val appDisplayName = session.appName.ifEmpty { session.packageName.ifEmpty { stringResource(R.string.fps_unknown_app) } }
                val nameWithVersion = if (session.packageVersion.isNotEmpty()) "$appDisplayName  ${session.packageVersion}" else appDisplayName
                Text(
                    nameWithVersion,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Package name
                if (session.packageName.isNotEmpty()) {
                    Text(
                        session.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(4.dp))
                if (session.viewSize.isNotEmpty()) {
                    InfoRow(stringResource(R.string.fps_detail_resolution), session.viewSize)
                }
                InfoRow(stringResource(R.string.fps_detail_created), dateFormat.format(Date(session.beginTime)))
                InfoRow(stringResource(R.string.duration), formatDuration(session.durationSeconds))
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "$label:",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            fontSize = 10.sp,
        )
        Text(
            value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 10.sp,
        )
    }
}

private data class FpsStats(
    val avgFps: Double = 0.0, val maxFps: Double = 0.0, val minFps: Double = 0.0,
    val stdDev: Double = 0.0, val cv: Double = 0.0, val smoothness: Double = 0.0,
    val fivePercentLow: Double = 0.0, val onePercentLow: Double = 0.0,
    val avgTemp: Double = 0.0, val maxTemp: Double = 0.0,
    val avgPower: Double = 0.0, val maxPower: Double = 0.0,
    /** Full session metrics (jank / stutter / target FPS / frame-time lows). */
    val metrics: FpsSessionMetricsResult = FpsSessionMetricsResult(),
)

private fun FpsFrameRecord.toMetricsSample() = FpsMetricsSample(
    timestampMs = timestamp,
    fps = fps,
    jankCount = jankCount,
    bigJankCount = bigJankCount,
    frameTimesMs = frameTimesMs,
    powerW = displayPowerW,
    packageName = packageName,
)

private fun computeFpsStats(records: List<FpsFrameRecord>): FpsStats {
    if (records.isEmpty()) return FpsStats()
    val m = FpsSessionMetrics.compute(records.map { it.toMetricsSample() })
    val validTemps = records.map { it.batteryTemp }.filter { it > 0.0 }
    val avgTemp = if (validTemps.isNotEmpty()) validTemps.average() else 0.0
    val maxTemp = validTemps.maxOrNull() ?: 0.0
    // The score keeps the per-window lows it was calibrated against; the stats
    // grid shows the frame-time based lows from `metrics` when available.
    return FpsStats(m.avgFps, m.maxFps, m.minFps, m.stdDev, m.cv, m.smoothness,
                    m.windowFivePercentLowFps, m.windowOnePercentLowFps, avgTemp, maxTemp,
                    m.avgPowerW, m.maxPowerW, m)
}

private fun computeScore(stats: FpsStats): Int {
    if (stats.avgFps <= 0) return 0
    val fpsScore = minOf(stats.avgFps / 60.0 * 100.0, 100.0)
    val stabilityScore = (100.0 - stats.cv * 5.0).coerceIn(0.0, 100.0)
    val lowRatio = if (stats.avgFps > 0) stats.onePercentLow / stats.avgFps else 0.0
    val lowScore = ((lowRatio - 0.3) * 143.0).coerceIn(0.0, 100.0)
    val thermalScore = when {
        stats.maxTemp <= 0  -> 80.0
        stats.maxTemp <= 37 -> 100.0
        stats.maxTemp <= 42 -> 80.0
        stats.maxTemp <= 45 -> 60.0
        stats.maxTemp <= 50 -> 40.0
        else                -> 0.0
    }
    return (0.35 * fpsScore + 0.30 * stabilityScore + 0.25 * lowScore + 0.10 * thermalScore).roundToInt()
}

private fun scoreGrade(score: Int): String = when {
    score >= 90 -> "S"
    score >= 80 -> "A"
    score >= 70 -> "B"
    score >= 60 -> "C"
    else        -> "D"
}

@Composable
private fun gradeColor(grade: String): Color = when (grade) {
    "S"  -> Color(0xFF4CAF50)
    "A"  -> Color(0xFF8BC34A)
    "B"  -> MaterialTheme.colorScheme.tertiary
    "C"  -> Color(0xFFFF9800)
    else -> MaterialTheme.colorScheme.error
}

@Composable
private fun PerformanceScoreCard(records: List<FpsFrameRecord>, stats: FpsStats) {
    val view = LocalView.current
    var showBetaInfo by remember { mutableStateOf(false) }
    if (showBetaInfo) {
        AlertDialog(
            onDismissRequest = { showBetaInfo = false },
            title = { Text(stringResource(R.string.fps_score_title)) },
            text = { Text(stringResource(R.string.fps_score_beta_disclaimer)) },
            confirmButton = {
                TextButton(onClick = { view.hapticClick(); showBetaInfo = false }) {
                    Text(stringResource(R.string.fps_confirm))
                }
            },
        )
    }
    val score = remember(stats) { computeScore(stats) }
    val grade = scoreGrade(score)
    val color = gradeColor(grade)
    val gradeDesc = when (grade) {
        "S"  -> stringResource(R.string.fps_score_grade_s_desc)
        "A"  -> stringResource(R.string.fps_score_grade_a_desc)
        "B"  -> stringResource(R.string.fps_score_grade_b_desc)
        "C"  -> stringResource(R.string.fps_score_grade_c_desc)
        else -> stringResource(R.string.fps_score_grade_d_desc)
    }

    val fpsSubScore = minOf(stats.avgFps / 60.0 * 100.0, 100.0).roundToInt()
    val stabilitySubScore = (100.0 - stats.cv * 5.0).coerceIn(0.0, 100.0).roundToInt()
    val lowRatio = if (stats.avgFps > 0) stats.onePercentLow / stats.avgFps else 0.0
    val lowSubScore = ((lowRatio - 0.3) * 143.0).coerceIn(0.0, 100.0).roundToInt()
    val thermalSubScore = when {
        stats.maxTemp <= 0  -> 80
        stats.maxTemp <= 37 -> 100
        stats.maxTemp <= 42 -> 80
        stats.maxTemp <= 45 -> 60
        stats.maxTemp <= 50 -> 40
        else                -> 0
    }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.fps_score_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    fontSize = 9.sp,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { view.hapticClick(); showBetaInfo = true },
                    modifier = Modifier.size(20.dp),
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = stringResource(R.string.fps_score_beta_info),
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Left: large total score
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        score.toString(),
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Black,
                        color = color,
                    )
                    Text(
                        "/ 100",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                // Center: grade circle + description
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(56.dp)
                            .background(color.copy(alpha = 0.15f), CircleShape),
                    ) {
                        Text(
                            grade,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Black,
                            color = color,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        gradeDesc,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        fontSize = 10.sp,
                    )
                }
                // Right: sub-score breakdown
                Column(
                    Modifier.weight(2f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ScoreDetailRow("FPS", fpsSubScore, 35)
                    ScoreDetailRow(stringResource(R.string.fps_score_label_stability), stabilitySubScore, 30)
                    ScoreDetailRow(stringResource(R.string.fps_score_label_low), lowSubScore, 25)
                    ScoreDetailRow(stringResource(R.string.fps_score_label_thermal), thermalSubScore, 10)
                }
            }
            if (records.size < 20) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.fps_score_insufficient_data),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    fontSize = 9.sp,
                )
            }
        }
    }
}

@Composable
private fun ScoreDetailRow(label: String, subScore: Int, weight: Int) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontSize = 9.sp, modifier = Modifier.weight(1f))
        Text(subScore.toString(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 9.sp)
        Text(" ×$weight%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontSize = 9.sp)
    }
}

// ---- Stats Grid ----

@Composable
private fun StatsGridCard(stats: FpsStats) {
    val m = stats.metrics

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Row 1: core FPS
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StatCell(stringResource(R.string.fps_stat_avg), "%.1f".format(stats.avgFps), "FPS", fpsStatColor(stats.avgFps), Modifier.weight(1f), isHighlight = true)
                // Frame-time based lows when the recording kept per-frame data.
                val lowUnit = if (m.lowFromFrames) stringResource(R.string.fps_stat_frame_time_based) else "FPS"
                StatCell(stringResource(R.string.fps_stat_one_percent_low), "%.1f".format(m.onePercentLowFps), lowUnit, fpsStatColor(m.onePercentLowFps), Modifier.weight(1f))
                StatCell(stringResource(R.string.fps_stat_low), "%.1f".format(m.fivePercentLowFps), lowUnit, fpsStatColor(m.fivePercentLowFps), Modifier.weight(1f))
                StatCell(
                    stringResource(R.string.fps_stat_smoothness_at_least, formatFpsThreshold(m.smoothThresholdFps)),
                    "%.1f%%".format(stats.smoothness),
                    stringResource(R.string.fps_stat_smoothness_unit),
                    smoothnessColor(stats.smoothness),
                    Modifier.weight(1f),
                )
            }
            // Row 2: stability
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StatCell(stringResource(R.string.fps_stat_variance), "%.1f".format(stats.stdDev), "FPS", MaterialTheme.colorScheme.onSurfaceVariant, Modifier.weight(1f))
                StatCell(stringResource(R.string.fps_stat_cv), "%.1f%%".format(stats.cv), "", MaterialTheme.colorScheme.onSurfaceVariant, Modifier.weight(1f))
                StatCell(stringResource(R.string.fps_stat_max), "%.1f".format(stats.maxFps), "FPS", fpsStatColor(stats.maxFps), Modifier.weight(1f))
                StatCell(stringResource(R.string.fps_stat_min), "%.1f".format(stats.minFps), "FPS", fpsStatColor(stats.minFps), Modifier.weight(1f))
            }
            // Row 3: thermal & power (show "--" when no data)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StatCell(
                    stringResource(R.string.fps_stat_avg_temp),
                    if (stats.avgTemp > 0) "%.1f°C".format(stats.avgTemp) else "--",
                    if (stats.avgTemp > 0) stringResource(R.string.fps_stat_source_battery) else "",
                    if (stats.avgTemp > 0) tempStatColor(stats.avgTemp) else MaterialTheme.colorScheme.outline,
                    Modifier.weight(1f),
                )
                StatCell(
                    stringResource(R.string.fps_stat_max_temp),
                    if (stats.maxTemp > 0) "%.1f°C".format(stats.maxTemp) else "--",
                    if (stats.maxTemp > 0) stringResource(R.string.fps_stat_source_battery) else "",
                    if (stats.maxTemp > 0) tempStatColor(stats.maxTemp) else MaterialTheme.colorScheme.outline,
                    Modifier.weight(1f),
                )
                StatCell(
                    stringResource(R.string.fps_stat_power),
                    if (stats.avgPower > 0) "%.2fW".format(stats.avgPower) else "--",
                    if (stats.avgPower > 0) stringResource(R.string.fps_stat_average) else "",
                    if (stats.avgPower > 0) PowerColor else MaterialTheme.colorScheme.outline,
                    Modifier.weight(1f),
                )
                StatCell(
                    stringResource(R.string.fps_stat_max_power),
                    if (stats.maxPower > 0) "%.2fW".format(stats.maxPower) else "--",
                    "",
                    if (stats.maxPower > 0) PowerColor else MaterialTheme.colorScheme.outline,
                    Modifier.weight(1f),
                )
            }
            JankStatsRows(m)
        }
    }
}

@Composable
private fun JankStatsRows(m: FpsSessionMetricsResult) {
    val hasJank = m.jankSource != JankSource.NONE
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    val absent = MaterialTheme.colorScheme.outline
    val jankLabel = stringResource(R.string.fps_series_jank)
    val bigJankLabel = stringResource(R.string.fps_series_big_jank)
    // Row 4: jank counts and normalised rates (PerfDog definitions)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        StatCell(
            jankLabel,
            if (hasJank) m.jankCount.toString() else "--",
            if (hasJank) stringResource(R.string.fps_stat_per_10min, "%.1f".format(m.jankPer10Min)) else "",
            if (hasJank) neutral else absent,
            Modifier.weight(1f),
        )
        StatCell(
            bigJankLabel,
            if (hasJank) m.bigJankCount.toString() else "--",
            if (hasJank) stringResource(R.string.fps_stat_per_10min, "%.1f".format(m.bigJankPer10Min)) else "",
            if (hasJank) neutral else absent,
            Modifier.weight(1f),
        )
        StatCell(
            stringResource(R.string.fps_stat_jank_per_hour),
            if (hasJank) "%.1f".format(m.jankPerHour) else "--",
            "",
            if (hasJank) neutral else absent,
            Modifier.weight(1f),
        )
        StatCell(
            stringResource(R.string.fps_stat_big_jank_per_hour),
            if (hasJank) "%.1f".format(m.bigJankPerHour) else "--",
            "",
            if (hasJank) neutral else absent,
            Modifier.weight(1f),
        )
    }
    // Row 5: stutter, target, efficiency
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val stutter = m.stutterPct
        StatCell(
            stringResource(R.string.fps_stat_stutter),
            if (stutter != null) "%.2f%%".format(stutter) else "--",
            if (stutter != null) stringResource(R.string.fps_stat_stutter_unit) else "",
            if (stutter != null) neutral else absent,
            Modifier.weight(1f),
        )
        StatCell(
            stringResource(R.string.fps_stat_target_fps),
            if (m.targetFps > 0) m.targetFps.toString() else "--",
            if (m.targetFps > 0) "FPS" else "",
            if (m.targetFps > 0) neutral else absent,
            Modifier.weight(1f),
        )
        val fpw = m.fpsPerWatt
        StatCell(
            stringResource(R.string.fps_stat_fps_per_watt),
            if (fpw != null) "%.1f".format(fpw) else "--",
            if (fpw != null) stringResource(R.string.fps_stat_average) else "",
            if (fpw != null) PowerColor else absent,
            Modifier.weight(1f),
        )
        StatCell(
            stringResource(R.string.fps_stat_frames_analyzed),
            if (m.frameCount > 0) m.frameCount.toString() else "--",
            "",
            if (m.frameCount > 0) neutral else absent,
            Modifier.weight(1f),
        )
    }
    Text(
        stringResource(
            if (m.jankSource == JankSource.COUNTER) R.string.fps_metrics_counter_source
            else R.string.fps_metrics_definition,
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.outline,
        fontSize = 9.sp,
    )
}

/** "45" for whole thresholds, "67.5" otherwise. */
private fun formatFpsThreshold(fps: Double): String =
    if (fps == kotlin.math.floor(fps)) fps.toInt().toString() else "%.1f".format(fps)

@Composable
private fun StatCell(
    label: String,
    value: String,
    unit: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
    isHighlight: Boolean = false,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontSize = 9.sp)
        Text(
            value,
            style = if (isHighlight) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = valueColor,
        )
        if (unit.isNotEmpty()) Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontSize = 9.sp)
    }
}

// ---- App Switch Timeline ----

/**
 * Shows a horizontal timeline of app switches during the recording.
 * Each segment shows the app icon + name and relative time range.
 */
@Composable
private fun AppSwitchTimeline(records: List<FpsFrameRecord>) {
    // Build list of app segments: (packageName, startIndex, endIndex)
    val segments = remember(records) {
        if (records.isEmpty()) return@remember emptyList()
        val result = mutableListOf<Triple<String, Int, Int>>()
        var currentPkg = records.first().packageName
        var startIdx = 0
        for (i in records.indices) {
            val pkg = records[i].packageName
            if (pkg != currentPkg && pkg.isNotEmpty()) {
                if (currentPkg.isNotEmpty()) result.add(Triple(currentPkg, startIdx, i - 1))
                currentPkg = pkg
                startIdx = i
            }
        }
        if (currentPkg.isNotEmpty()) result.add(Triple(currentPkg, startIdx, records.size - 1))
        result
    }

    if (segments.size < 2) return // No app switch — nothing to show

    val context = LocalContext.current
    val startTs = records.first().timestamp

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                stringResource(R.string.fps_app_timeline),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val resolver = remember(context) { context.appInfoResolver() }
                // key(startIdx) gives each segment a stable slot identity. Without
                // it, the positional remember(pkg) below could re-attach a cached
                // icon/label to the wrong row when the segment list changes order
                // or length (e.g. a repeated A→B→A package).
                segments.forEach { (pkg, startIdx, endIdx) ->
                    key(startIdx) {
                        val icon: Bitmap? = remember(pkg) { resolver.resolveIcon(pkg) }
                        val appName = remember(pkg) {
                            resolver.resolveLabel(pkg).ifEmpty { pkg.substringAfterLast('.') }
                        }
                        val fromSec = (records[startIdx].timestamp - startTs) / 1000
                        val toSec = (records[endIdx].timestamp - startTs) / 1000
                        val timeLabel = "${fromSec}s-${toSec}s"

                        Row(
                            modifier = Modifier
                                .background(
                                    MaterialTheme.colorScheme.surface,
                                    RoundedCornerShape(4.dp),
                                )
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            if (icon != null) {
                                Image(
                                    painter = BitmapPainter(icon.asImageBitmap()),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)),
                                )
                            }
                            Column {
                                Text(
                                    appName,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    timeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 8.sp,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- Vico Chart Core ----

private fun timeFormatter(records: List<FpsFrameRecord>): CartesianValueFormatter {
    if (records.isEmpty()) return CartesianValueFormatter.decimal()
    val startTs = records.first().timestamp
    return CartesianValueFormatter { _, x, _ ->
        val sec = ((records.getOrNull(x.toInt())?.timestamp ?: startTs) - startTs) / 1000
        when {
            sec >= 3600 -> "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
            sec >= 60 -> "%dm%02ds".format(sec / 60, sec % 60)
            else -> "${sec}s"
        }
    }
}

@Composable
private fun ChartCard(
    title: String,
    subtitle: String? = null,
    allLabels: List<String>? = null,
    allColors: List<Color>? = null,
    seriesVisibility: SnapshotStateMap<String, Boolean>? = null,
    prefKey: String? = null,
    allKeys: List<String>? = null,
    onFullscreen: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val context = LocalContext.current
    @Suppress("AssignedValueIsNeverRead")
    var showSeriesDialog by remember { mutableStateOf(false) }

    if (showSeriesDialog && allLabels != null && allColors != null && seriesVisibility != null) {
        SeriesSelectDialog(
            keys = allKeys ?: allLabels,
            labels = allLabels,
            colors = allColors,
            visibility = seriesVisibility,
            onDismiss = {
                showSeriesDialog = false
                if (prefKey != null) persistVisibility(context, prefKey, seriesVisibility)
            },
        )
    }

    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!subtitle.isNullOrEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            subtitle,
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            letterSpacing = 0.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (allLabels != null && allLabels.size > 1 && seriesVisibility != null) {
                    IconButton(
                        onClick = { view.hapticClick(); showSeriesDialog = true },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.fps_series_options),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (onFullscreen != null) {
                    IconButton(
                        onClick = { view.hapticClick(); onFullscreen() },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            Icons.Default.Fullscreen,
                            contentDescription = stringResource(R.string.fps_chart_fullscreen),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            content()
        }
    }
}

@Composable
private fun SeriesSelectDialog(
    keys: List<String>,
    labels: List<String>,
    colors: List<Color>,
    visibility: SnapshotStateMap<String, Boolean>,
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fps_chart_series_options)) },
        text = {
            Column {
                val checkedCount = keys.count { visibility[it] != false }
                keys.forEachIndexed { idx, key ->
                    val label = labels[idx]
                    val checked = visibility[key] != false
                    val isLast = checked && checkedCount == 1
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .hapticClickable { if (!isLast) visibility[key] = !checked },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { if (!isLast || it) visibility[key] = it },
                        )
                        Spacer(Modifier.width(4.dp))
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(colors[idx]),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { view.hapticClick(); onDismiss() }) { Text(stringResource(R.string.fps_confirm)) } },
    )
}

@Suppress("ModifierParameter")
@Composable
internal fun VicoLineChart(
    records: List<FpsFrameRecord>,
    seriesData: List<List<Number>>,
    seriesColors: List<Color>,
    seriesLabels: List<String>,
    yAxisSuffix: String = "",
    fixedMaxY: Double? = null,
    legendEntryCount: Int = seriesLabels.size,
    seriesOnEndAxis: List<Boolean>? = null,
    endAxisSuffix: String = yAxisSuffix,
    endAxisFixedMaxY: Double? = null,
    integerStartAxis: Boolean = false,
    seriesThickness: List<Dp>? = null,
    modifier: Modifier = Modifier.fillMaxWidth().height(220.dp),
) {
    val rawEndFlags = seriesOnEndAxis ?: List(seriesData.size) { false }
    // When every visible series is on the end axis (user hid the start-axis
    // ones, or e.g. no power data), move them all to the start axis and take
    // the end axis's suffix/range. Vico rejects a line layer with zero series.
    val allOnEnd = seriesData.isNotEmpty() && seriesData.indices.all { rawEndFlags.getOrElse(it) { false } }
    val endFlags = if (allOnEnd) List(seriesData.size) { false } else rawEndFlags
    val startSuffix = if (allOnEnd) endAxisSuffix else yAxisSuffix
    val startMaxY = if (allOnEnd) endAxisFixedMaxY else fixedMaxY
    val integerStart = integerStartAxis && !allOnEnd
    val startIndices = seriesData.indices.filter { !endFlags.getOrElse(it) { false } }
    val endIndices = seriesData.indices.filter { endFlags.getOrElse(it) { false } }
    val useDualAxis = endIndices.isNotEmpty() && startIndices.isNotEmpty()

    val modelProducer = remember { CartesianChartModelProducer() }
    val bottomFormatter = remember(records) { timeFormatter(records) }
    // Session-timeline markers share the x axis (record index) with the series.
    val timelineDecoration = rememberTimelineMarkerDecoration(LocalSessionTimelineMarkers.current)
    val decorations = remember(timelineDecoration) { listOfNotNull(timelineDecoration) }
    val startFormatter = if (integerStart || startSuffix.isNotEmpty()) {
        CartesianValueFormatter { _, value, _ -> value.toInt().toString() }
    } else {
        CartesianValueFormatter.decimal()
    }
    val startItemPlacer = if (integerStart) {
        remember { VerticalAxis.ItemPlacer.step({ _ -> 1.0 }) }
    } else {
        remember { VerticalAxis.ItemPlacer.step() }
    }
    val endFormatter = if (endAxisSuffix.isNotEmpty()) {
        CartesianValueFormatter { _, value, _ -> value.toInt().toString() }
    } else {
        CartesianValueFormatter.decimal()
    }

    LaunchedEffect(seriesData, useDualAxis, startIndices) {
        if (seriesData.isEmpty() || seriesData.all { it.isEmpty() }) return@LaunchedEffect
        if (startIndices.isEmpty()) return@LaunchedEffect
        modelProducer.runTransaction {
            lineModel { startIndices.forEach { series(seriesData[it]) } }
            if (useDualAxis) {
                lineModel { endIndices.forEach { series(seriesData[it]) } }
            }
            extras { it[LegendLabelKey] = seriesLabels }
        }
    }

    val legendLabel = rememberTextComponent(
        style = androidx.compose.ui.text.TextStyle(color = vicoTheme.textColor, fontSize = 11.sp),
    )

    val markerLabelColor = MaterialTheme.colorScheme.onSurface
    val guidelineColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
    val gridLineColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
    val marker = rememberDefaultCartesianMarker(
        label = rememberTextComponent(
            style = androidx.compose.ui.text.TextStyle(color = markerLabelColor, fontSize = 10.sp),
        ),
        indicator = { color -> ShapeComponent(Fill(color), CircleShape) },
        indicatorSize = 6.dp,
        guideline = rememberLineComponent(fill = Fill(guidelineColor), thickness = 1.dp),
    )

    val axisLabel = rememberTextComponent(
        style = androidx.compose.ui.text.TextStyle(color = vicoTheme.textColor, fontSize = 8.sp),
    )

    val startLayer = rememberLineCartesianLayer(
        LineCartesianLayer.LineProvider.series(
            startIndices.map { idx ->
                LineCartesianLayer.rememberLine(
                    fill = LineCartesianLayer.LineFill.single(Fill(seriesColors[idx])),
                    stroke = LineCartesianLayer.LineStroke.Continuous(thickness = seriesThickness?.getOrNull(idx) ?: 0.75.dp),
                )
            }
        ),
        rangeProvider = if (startMaxY != null)
            CartesianLayerRangeProvider.fixed(maxY = startMaxY)
        else
            CartesianLayerRangeProvider.auto(),
        verticalAxisPosition = if (useDualAxis) Axis.Position.Vertical.Start else null,
    )
    val endLayer = if (useDualAxis) {
        rememberLineCartesianLayer(
            LineCartesianLayer.LineProvider.series(
                endIndices.map { idx ->
                    LineCartesianLayer.rememberLine(
                        fill = LineCartesianLayer.LineFill.single(Fill(seriesColors[idx])),
                        stroke = LineCartesianLayer.LineStroke.Continuous(thickness = seriesThickness?.getOrNull(idx) ?: 0.75.dp),
                    )
                }
            ),
            rangeProvider = if (endAxisFixedMaxY != null)
                CartesianLayerRangeProvider.fixed(maxY = endAxisFixedMaxY)
            else
                CartesianLayerRangeProvider.auto(),
            verticalAxisPosition = Axis.Position.Vertical.End,
        )
    } else null

    val layers: Array<com.patrykandpatrick.vico.compose.cartesian.layer.CartesianLayer<*>> =
        if (endLayer != null) arrayOf(startLayer, endLayer) else arrayOf(startLayer)

    CartesianChartHost(
        chart = rememberCartesianChart(
            *layers,
            startAxis = VerticalAxis.rememberStart(
                label = axisLabel,
                valueFormatter = startFormatter,
                guideline = rememberLineComponent(fill = Fill(gridLineColor), thickness = 1.dp),
                itemPlacer = startItemPlacer,
            ),
            endAxis = if (useDualAxis) VerticalAxis.rememberEnd(
                label = axisLabel,
                valueFormatter = endFormatter,
                guideline = null,
            ) else null,
            bottomAxis = HorizontalAxis.rememberBottom(
                label = axisLabel,
                valueFormatter = bottomFormatter,
                guideline = null,
            ),
            marker = marker,
            markerController = CartesianMarkerController.rememberToggleOnTap(),
            decorations = decorations,
            legend = rememberHorizontalLegend(
                items = { extraStore ->
                    // The chart draws series in layer order (start first, then end).
                    // Rebuild the legend label/color in the same order so icons match.
                    val orderedIndices = startIndices + endIndices
                    val storeLabels = extraStore[LegendLabelKey]
                    orderedIndices.take(legendEntryCount).forEach { idx ->
                        val baseLabel = seriesLabels.getOrNull(idx) ?: storeLabels.getOrNull(idx) ?: return@forEach
                        // Caller can opt out per-series by passing a blank label
                        // (thread-usage screen draws its own header above the chart).
                        if (baseLabel.isBlank()) return@forEach
                        val suffix = if (endFlags.getOrElse(idx) { false }) endAxisSuffix else startSuffix
                        val label = if (suffix.isNotEmpty()) "$baseLabel ($suffix)" else baseLabel
                        add(
                            LegendItem(
                                icon = ShapeComponent(Fill(seriesColors[idx]), CircleShape),
                                labelComponent = legendLabel,
                                label = label,
                            )
                        )
                    }
                },
                iconSize = 8.dp,
                iconLabelSpacing = 4.dp,
                rowSpacing = 4.dp,
                columnSpacing = 12.dp,
                padding = Insets(top = 8.dp),
            ),
        ),
        modelProducer = modelProducer,
        modifier = modifier,
        scrollState = rememberVicoScrollState(scrollEnabled = true, initialScroll = Scroll.Absolute.Start),
        zoomState = rememberVicoZoomState(zoomEnabled = true, initialZoom = Zoom.Content),
    )
}

// ---- Individual Charts ----

@Composable
internal fun FpsTempChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val hasTemp = records.any { it.cpuTemp > 0.0 }
    val hasCpu = records.any { it.cpuLoad > 0.0 }
    val hasGpu = records.any { it.gpuLoad > 0.0 }
    val hasGpuTemp = records.any { it.gpuTemp > 0.0 }

    val cpuTempLabel = stringResource(R.string.fps_series_cpu_temp)
    val cpuUsageLabel = stringResource(R.string.fps_series_cpu_usage)
    val gpuUsageLabel = stringResource(R.string.fps_series_gpu_usage)
    val gpuTempLabel = stringResource(R.string.fps_series_gpu_temp)

    val allKeys = mutableListOf("FPS")
    val allLabels = mutableListOf("FPS")
    val allColors = mutableListOf(FpsColor)
    if (hasTemp) { allKeys.add("cpu_temp"); allLabels.add(cpuTempLabel); allColors.add(TempColor) }
    if (hasCpu) { allKeys.add("cpu_usage"); allLabels.add(cpuUsageLabel); allColors.add(CpuColor) }
    if (hasGpu) { allKeys.add("gpu_usage"); allLabels.add(gpuUsageLabel); allColors.add(GpuColor) }
    if (hasGpuTemp) { allKeys.add("gpu_temp"); allLabels.add(gpuTempLabel); allColors.add(GpuTempColor) }

    val seriesVis = rememberPersistedVisibility("fps_temp", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    if (seriesVis["FPS"] != false) { visLabels.add("FPS"); visColors.add(FpsColor); visData.add(records.map { it.fps }) }
    if (hasTemp && seriesVis["cpu_temp"] != false) { visLabels.add(cpuTempLabel); visColors.add(TempColor); visData.add(records.map { it.cpuTemp }) }
    if (hasCpu && seriesVis["cpu_usage"] != false) { visLabels.add(cpuUsageLabel); visColors.add(CpuColor); visData.add(records.map { it.cpuLoad }) }
    if (hasGpu && seriesVis["gpu_usage"] != false) { visLabels.add(gpuUsageLabel); visColors.add(GpuColor); visData.add(records.map { it.gpuLoad }) }
    if (hasGpuTemp && seriesVis["gpu_temp"] != false) { visLabels.add(gpuTempLabel); visColors.add(GpuTempColor); visData.add(records.map { it.gpuTemp }) }

    if (visData.isEmpty()) return

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(records, visData, visColors, visLabels, modifier = Modifier.fillMaxSize())
        }
    } else {
        ChartCard("FPS", allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis, prefKey = "fps_temp", allKeys = allKeys, onFullscreen = onFullscreen) {
            key(visLabels.joinToString()) {
                VicoLineChart(records, visData, visColors, visLabels)
            }
        }
    }
}

/** Cap the per-frame bar canvas so a long session can't build a huge Canvas. */
private const val MAX_PER_FRAME_BARS = 2000

/**
 * PerfDog-style per-frame bar chart of the real present-to-present times the
 * daemon captured this session (1x/2x vsync reference lines, jank coloring). Only
 * appears when per-frame data was recorded (empty for pre-per-frame sessions).
 */
@Composable
private fun PerFrameBarCard(records: List<FpsFrameRecord>) {
    val frames = remember(records) {
        val all = records.flatMap { it.frameTimesMs }
        if (all.size > MAX_PER_FRAME_BARS) all.takeLast(MAX_PER_FRAME_BARS) else all
    }
    if (frames.isEmpty()) return
    val maxFt = frames.maxOrNull() ?: 0
    val avgFt = frames.average()
    val avgLabel = stringResource(R.string.fps_stat_avg)
    val maxLabel = stringResource(R.string.fps_stat_max)
    val subtitle = "$avgLabel: %.1fms  $maxLabel: ${maxFt}ms".format(avgFt)
    ChartCard(stringResource(R.string.fps_chart_per_frame), subtitle = subtitle) {
        val vsyncMs = remember(frames) { estimateVsyncMs(frames) }
        FrameTimeChart(frameTimes = frames.toIntArray(), targetFrameTimeMs = vsyncMs)
    }
}

@Composable
internal fun FrameTimeChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.maxFrameTimeMs > 0 }) return
    val maxFt = records.maxOfOrNull { it.maxFrameTimeMs } ?: 0
    // Baseline: real per-window avg when present; fall back to per-sample max
    // for sessions recorded before the avg column existed (defaults to 0.0).
    val hasAvg = records.any { it.avgFrameTimeMs > 0.0 }
    val avgSource = if (hasAvg) {
        records.filter { it.avgFrameTimeMs > 0.0 }.map { it.avgFrameTimeMs }
    } else {
        records.filter { it.maxFrameTimeMs > 0 }.map { it.maxFrameTimeMs.toDouble() }
    }
    val avgFt = if (avgSource.isNotEmpty()) avgSource.average() else 0.0
    // "1% high" stutter tail: 99th percentile of the per-window worst frames.
    val sortedMax = records.map { it.maxFrameTimeMs }.filter { it > 0 }.sorted()
    val p99Ft = if (sortedMax.isNotEmpty()) sortedMax[(sortedMax.size - 1) * 99 / 100] else 0

    val maxLabel = stringResource(R.string.fps_stat_max)
    val avgLabel = stringResource(R.string.fps_stat_avg)
    val subtitle = "$avgLabel: %.1fms  $maxLabel: ${maxFt}ms  p99: ${p99Ft}ms".format(avgFt)

    // New recordings: avg (baseline) + max (spikes). Old recordings without an
    // avg column: a single real max line.
    val series: List<List<Number>> = if (hasAvg) {
        listOf(records.map { it.avgFrameTimeMs }, records.map { it.maxFrameTimeMs })
    } else {
        listOf(records.map { it.maxFrameTimeMs })
    }
    val colors = if (hasAvg) listOf(ChartGreen, ChartRed) else listOf(ChartRed)
    val labels = if (hasAvg) listOf(avgLabel, maxLabel) else listOf(maxLabel)

    if (fullscreen) {
        VicoLineChart(
            records, series, colors, labels,
            yAxisSuffix = "ms",
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        ChartCard(stringResource(R.string.fps_chart_frame_time), subtitle = subtitle, onFullscreen = onFullscreen) {
            VicoLineChart(
                records, series, colors, labels,
                yAxisSuffix = "ms",
            )
        }
    }
}

@Composable
internal fun CpuGpuUsageChart(
    records: List<FpsFrameRecord>,
    cpuClusters: List<CpuClusterInfo>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.cpuLoad > 0.0 || it.cpuCoreLoads.isNotEmpty() }) return
    val hasGpu = records.any { it.gpuLoad > 0.0 }
    val hasTotal = records.any { it.cpuLoad > 0.0 }
    val maxCores = records.maxOfOrNull { it.cpuCoreLoads.size } ?: 0
    val clusters = if (maxCores > 0) cpuClusters.ifEmpty { fallbackClusters(maxCores) } else emptyList()

    val cpuUsageLabel = stringResource(R.string.fps_series_cpu_usage)
    val gpuUsageLabel = stringResource(R.string.fps_series_gpu_usage)
    val perCoreLabel = stringResource(R.string.fps_series_per_core_curves)
    val hasMultiCoreCluster = clusters.any { it.coreIndices.size > 1 }

    val allKeys = mutableListOf<String>()
    val allLabels = mutableListOf<String>()
    val allColors = mutableListOf<Color>()
    if (hasTotal) { allKeys.add("cpu_total"); allLabels.add(cpuUsageLabel); allColors.add(CpuColor) }
    if (hasGpu) { allKeys.add("gpu_total"); allLabels.add(gpuUsageLabel); allColors.add(GpuColor) }
    clusters.forEachIndexed { ci, info ->
        val cl = clusterLabel(ci, info)
        allKeys.add(cl)
        allLabels.add(cl)
        allColors.add(ClusterColors[ci % ClusterColors.size])
    }
    if (hasMultiCoreCluster) {
        allKeys.add("per_core")
        allLabels.add(perCoreLabel)
        allColors.add(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f))
    }

    val seriesVis = rememberPersistedVisibility("cpu_gpu_usage", allKeys)

    // Each core in a cluster gets its own shade so the per-core lines are
    // individually traceable instead of a faint same-colored tangle.
    val coreColorMap: Map<Int, Color> = remember(cpuClusters, maxCores) {
        buildMap {
            clusters.forEachIndexed { ci, info ->
                if (info.coreIndices.size > 1) {
                    val shades = coreShades(ClusterColors[ci % ClusterColors.size], info.coreIndices.size)
                    info.coreIndices.forEachIndexed { k, coreIdx -> put(coreIdx, shades[k]) }
                }
            }
        }
    }
    var focusedCore by remember { mutableStateOf<Int?>(null) }

    val visKeys = mutableListOf<String>()
    val visLabels = mutableListOf<String>()
    val visBase = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    val visIsCore = mutableListOf<Boolean>()

    if (hasTotal && seriesVis["cpu_total"] != false) {
        visKeys.add("cpu_total"); visLabels.add(cpuUsageLabel); visBase.add(CpuColor)
        visData.add(records.map { it.cpuLoad }); visIsCore.add(false)
    }
    if (hasGpu && seriesVis["gpu_total"] != false) {
        visKeys.add("gpu_total"); visLabels.add(gpuUsageLabel); visBase.add(GpuColor)
        visData.add(records.map { it.gpuLoad }); visIsCore.add(false)
    }
    clusters.forEachIndexed { ci, info ->
        val cl = clusterLabel(ci, info)
        if (seriesVis[cl] != false) {
            visKeys.add(cl); visLabels.add(cl); visBase.add(ClusterColors[ci % ClusterColors.size])
            visData.add(records.map { r ->
                info.coreIndices.map { r.cpuCoreLoads.getOrElse(it) { 0.0 } }.average()
            })
            visIsCore.add(false)
        }
    }
    // Legend shows only the aggregate lines (totals + cluster averages);
    // individual cores are surfaced through the focus chip row instead.
    val legendCount = visLabels.size

    val perCoreOn = seriesVis["per_core"] != false
    if (perCoreOn) {
        clusters.forEachIndexed { ci, info ->
            val cl = clusterLabel(ci, info)
            if (seriesVis[cl] != false && info.coreIndices.size > 1) {
                for (coreIdx in info.coreIndices) {
                    visKeys.add("C$coreIdx"); visLabels.add("C$coreIdx")
                    visBase.add(coreColorMap[coreIdx] ?: ClusterColors[ci % ClusterColors.size])
                    visData.add(records.map { r -> r.cpuCoreLoads.getOrElse(coreIdx) { 0.0 } })
                    visIsCore.add(true)
                }
            }
        }
    }

    if (visData.isEmpty()) return

    // Focus: tapping a core chip emphasises that one line and dims the rest.
    val effFocus = focusedCore?.takeIf { "C$it" in visKeys }
    val focusKey = effFocus?.let { "C$it" }
    val visColors = visBase.indices.map { i ->
        val base = visBase[i]
        when {
            focusKey == null -> if (visIsCore[i]) base.copy(alpha = 0.6f) else base
            visKeys[i] == focusKey -> base.copy(alpha = 1f)
            else -> base.copy(alpha = 0.15f)
        }
    }
    val visThickness: List<Dp> = visBase.indices.map { i ->
        when {
            focusKey == null -> if (visIsCore[i]) 0.6.dp else 0.9.dp
            visKeys[i] == focusKey -> 2.2.dp
            else -> 0.5.dp
        }
    }

    // Chip groups: only the cores actually drawn, grouped by cluster.
    val chipGroups: List<CoreChipGroup> = if (perCoreOn) {
        clusters.mapIndexedNotNull { ci, info ->
            val cl = clusterLabel(ci, info)
            if (info.coreIndices.size > 1 && seriesVis[cl] != false) {
                CoreChipGroup(
                    name = info.microarchName,
                    cores = info.coreIndices.map { it to (coreColorMap[it] ?: ClusterColors[ci % ClusterColors.size]) },
                )
            } else null
        }
    } else emptyList()

    val chart: @Composable (Modifier) -> Unit = { chartModifier ->
        key(visLabels.joinToString()) {
            VicoLineChart(
                records, visData, visColors, visLabels,
                seriesThickness = visThickness,
                yAxisSuffix = "%", fixedMaxY = 100.0,
                legendEntryCount = legendCount,
                modifier = chartModifier,
            )
        }
    }

    if (fullscreen) {
        Column(Modifier.fillMaxSize()) {
            if (chipGroups.isNotEmpty()) {
                CoreFocusChips(chipGroups, effFocus, { focusedCore = it }, Modifier.fillMaxWidth().padding(bottom = 6.dp))
            }
            chart(Modifier.fillMaxWidth().weight(1f))
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_chart_cpu_usage),
            allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis,
            prefKey = "cpu_gpu_usage", allKeys = allKeys, onFullscreen = onFullscreen,
        ) {
            if (chipGroups.isNotEmpty()) {
                CoreFocusChips(chipGroups, effFocus, { focusedCore = it }, Modifier.fillMaxWidth().padding(bottom = 6.dp))
            }
            chart(Modifier.fillMaxWidth().height(220.dp))
        }
    }
}

@Composable
internal fun CpuGpuFreqChart(
    records: List<FpsFrameRecord>,
    cpuClusters: List<CpuClusterInfo>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val hasGpuFreq = records.any { it.gpuFreqMhz > 0 }
    val hasCpuFreq = records.any { it.cpuCoreFreqsMhz.isNotEmpty() }
    if (!hasGpuFreq && !hasCpuFreq) return

    val maxCores = records.maxOfOrNull { it.cpuCoreFreqsMhz.size } ?: 0
    val clusters = if (maxCores > 0) cpuClusters.ifEmpty { fallbackClusters(maxCores) } else emptyList()

    val allLabels = mutableListOf<String>()
    val allColors = mutableListOf<Color>()
    if (hasGpuFreq) { allLabels.add("GPU"); allColors.add(GpuColor) }
    clusters.forEachIndexed { ci, info ->
        allLabels.add(clusterLabel(ci, info))
        allColors.add(ClusterColors[ci % ClusterColors.size])
    }

    val seriesVis = rememberPersistedVisibility("cpu_gpu_freq", allLabels)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    if (hasGpuFreq && seriesVis["GPU"] != false) {
        visLabels.add("GPU"); visColors.add(GpuColor); visData.add(records.map { it.gpuFreqMhz })
    }
    clusters.forEachIndexed { ci, info ->
        val label = clusterLabel(ci, info)
        if (seriesVis[label] != false) {
            visLabels.add(label); visColors.add(ClusterColors[ci % ClusterColors.size])
            visData.add(records.map { r -> r.cpuCoreFreqsMhz.getOrElse(info.coreIndices.first()) { 0L } })
        }
    }

    if (visData.isEmpty()) return

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "MHz", modifier = Modifier.fillMaxSize())
        }
    } else {
        ChartCard(stringResource(R.string.fps_chart_cpu_gpu_freq), allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis, prefKey = "cpu_gpu_freq", onFullscreen = onFullscreen) {
            key(visLabels.joinToString()) {
                VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "MHz")
            }
        }
    }
}

private fun clusterLabel(index: Int, info: CpuClusterInfo): String {
    val cores = info.coreIndices.joinToString(",") { "C$it" }
    val name = info.microarchName
    return if (name != null) "$name ($cores)" else "Cluster $index ($cores)"
}

/**
 * Builds [count] perceptually-distinct shades around a cluster's base color by
 * fanning hue and stepping lightness. Keeps cores in the same cluster visually
 * related (same hue family) while making each individual core traceable.
 */
private fun coreShades(base: Color, count: Int): List<Color> {
    if (count <= 1) return listOf(base)
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(base.toArgb(), hsl)
    return (0 until count).map { i ->
        val t = i / (count - 1f)
        val h = ((hsl[0] + (t - 0.5f) * 30f) % 360f + 360f) % 360f
        val s = (hsl[1] * (0.9f + 0.1f * t)).coerceIn(0f, 1f)
        val l = (hsl[2] + (t - 0.5f) * 0.28f).coerceIn(0.32f, 0.74f)
        Color.hsl(h, s, l)
    }
}

/** One cluster's worth of focus chips: the microarch name + its cores. */
private data class CoreChipGroup(val name: String?, val cores: List<Pair<Int, Color>>)

/**
 * A horizontally-scrollable row of per-core chips, grouped by cluster. Tapping a
 * chip focuses that core (handled by the caller, which re-styles the lines);
 * tapping the focused chip again clears the focus.
 */
@Composable
private fun CoreFocusChips(
    groups: List<CoreChipGroup>,
    focusedCore: Int?,
    onFocus: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    // First time the (overflowing) row scrolls into view, nudge it sideways and
    // back so it's obvious the chips can be dragged horizontally.
    var hinted by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .horizontalScroll(scrollState)
            .onGloballyPositioned { coords ->
                if (!hinted && scrollState.maxValue > 0) {
                    val top = coords.boundsInRoot().top
                    if (top >= 0f && top < view.height) {
                        hinted = true
                        scope.launch {
                            scrollState.animateScrollTo(scrollState.maxValue.coerceAtMost(96))
                            delay(140)
                            scrollState.animateScrollTo(0)
                        }
                    }
                }
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        groups.forEachIndexed { gi, group ->
            if (gi > 0) Spacer(Modifier.width(6.dp))
            group.name?.let { name ->
                Text(
                    name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    fontSize = 9.sp,
                    maxLines = 1,
                )
            }
            group.cores.forEach { (coreIdx, color) ->
                CoreChip(
                    label = "C$coreIdx",
                    color = color,
                    selected = focusedCore == coreIdx,
                    onClick = { onFocus(if (focusedCore == coreIdx) null else coreIdx) },
                )
            }
        }
    }
}

@Composable
private fun CoreChip(label: String, color: Color, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    val bg = if (selected) color.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surface
    val fg = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor = if (selected) color else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
    Row(
        modifier = Modifier
            .shadow(if (selected) 2.dp else 1.dp, shape, clip = false)
            .clip(shape)
            .background(bg)
            .border(if (selected) 1.dp else 0.5.dp, borderColor, shape)
            .hapticClickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(label, color = fg, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}

/** Cycles/sec is unwieldy in raw form (~10 to 10^11) — show as GHz·core. */
private const val CYCLES_PER_GHZ = 1_000_000_000.0

/** Honest method label for the cycles chart: PMU=measured, residency=effective,
 *  else load×freq estimate. */
@Composable
private fun cpuCyclesSubtitle(source: Int): String = stringResource(
    when (source) {
        2 -> R.string.fps_cpu_cycles_src_measured
        1 -> R.string.fps_cpu_cycles_src_effective
        else -> R.string.fps_cpu_cycles_src_estimated
    },
)

@Composable
internal fun CpuCyclesChart(
    records: List<FpsFrameRecord>,
    cpuClusters: List<CpuClusterInfo>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val clusterCount = records.maxOfOrNull { it.cpuClusterCyclesPerSec.size } ?: 0
    if (clusterCount == 0) return

    // Which method produced these cycles (best across the session) → honest label.
    val cycleSrc = records.maxOfOrNull { it.cycleSource } ?: 0

    // Map persisted cluster index → display label/color. If real cluster info
    // wasn't captured at session-load time, fall back to numeric labels so the
    // chart still renders.
    val labelFor: (Int) -> String = { idx ->
        val info = cpuClusters.getOrNull(idx)
        if (info != null) clusterLabel(idx, info) else "Cluster $idx"
    }
    val totalLabel = stringResource(R.string.fps_series_cpu_cycles_total)
    val totalColor = MaterialTheme.colorScheme.onSurface

    val allKeys = mutableListOf("cycles_total")
    val allLabels = mutableListOf(totalLabel)
    val allColors = mutableListOf(totalColor)
    for (i in 0 until clusterCount) {
        allKeys.add("cluster_$i")
        allLabels.add(labelFor(i))
        allColors.add(ClusterColors[i % ClusterColors.size])
    }

    val seriesVis = rememberPersistedVisibility("cpu_cycles", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()

    if (seriesVis["cycles_total"] != false) {
        visLabels.add(totalLabel)
        visColors.add(totalColor)
        visData.add(records.map { r -> r.cpuClusterCyclesPerSec.sum() / CYCLES_PER_GHZ })
    }
    for (i in 0 until clusterCount) {
        val key = "cluster_$i"
        if (seriesVis[key] != false) {
            visLabels.add(labelFor(i))
            visColors.add(ClusterColors[i % ClusterColors.size])
            visData.add(records.map { r ->
                (r.cpuClusterCyclesPerSec.getOrNull(i) ?: 0L) / CYCLES_PER_GHZ
            })
        }
    }

    if (visData.isEmpty()) return

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "Gc/s", modifier = Modifier.fillMaxSize())
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_section_cpu_cycles),
            subtitle = cpuCyclesSubtitle(cycleSrc),
            allLabels = allLabels,
            allColors = allColors,
            seriesVisibility = seriesVis,
            prefKey = "cpu_cycles",
            allKeys = allKeys,
            onFullscreen = onFullscreen,
        ) {
            key(visLabels.joinToString()) {
                VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "Gc/s")
            }
        }
    }
}

/** Fallback: one cluster per core when real cluster info is unavailable. */
private fun fallbackClusters(maxCores: Int): List<CpuClusterInfo> =
    listOf(CpuClusterInfo(coreIndices = (0 until maxCores).toList(), microarchName = null))

@Composable
internal fun GpuFreqUsageChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val hasFreq = records.any { it.gpuFreqMhz > 0 }
    val hasUsage = records.any { it.gpuLoad > 0.0 }
    if (!hasFreq || !hasUsage) return

    val freqLabel = "GPU"
    val usageLabel = stringResource(R.string.fps_series_gpu_usage)

    val allKeys = listOf("gpu_freq", "gpu_usage")
    val allLabels = listOf(freqLabel, usageLabel)
    val allColors = listOf(GpuColor, GpuTempColor)

    val seriesVis = rememberPersistedVisibility("gpu_freq_usage", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    val visOnEnd = mutableListOf<Boolean>()
    if (seriesVis["gpu_freq"] != false) {
        visLabels.add(freqLabel); visColors.add(GpuColor)
        visData.add(records.map { it.gpuFreqMhz })
        visOnEnd.add(false)
    }
    if (seriesVis["gpu_usage"] != false) {
        visLabels.add(usageLabel); visColors.add(GpuTempColor)
        visData.add(records.map { it.gpuLoad })
        visOnEnd.add(true)
    }

    if (visData.isEmpty()) return

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(
                records, visData, visColors, visLabels,
                yAxisSuffix = "MHz",
                seriesOnEndAxis = visOnEnd,
                endAxisSuffix = "%",
                endAxisFixedMaxY = 100.0,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_chart_gpu_freq_usage),
            allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis,
            prefKey = "gpu_freq_usage", allKeys = allKeys,
            onFullscreen = onFullscreen,
        ) {
            key(visLabels.joinToString()) {
                VicoLineChart(
                    records, visData, visColors, visLabels,
                    yAxisSuffix = "MHz",
                    seriesOnEndAxis = visOnEnd,
                    endAxisSuffix = "%",
                    endAxisFixedMaxY = 100.0,
                )
            }
        }
    }
}

@Composable
internal fun JankChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.jankCount > 0 || it.bigJankCount > 0 }) return

    // Daemon stores cumulative jank counts since last app switch.
    // Convert to per-window increments so spikes appear at the moment jank occurred.
    // First sample's count is the historical accumulation that already happened
    // before the user hit "start recording" — emitting it as a delta dumps that
    // backlog into the first chart bar. Treat the first window as a baseline
    // (0) and accept the small data loss; subsequent bars are correct deltas.
    fun toDelta(selector: (FpsFrameRecord) -> Int): List<Int> =
        records.indices.map { i ->
            if (i == 0) 0
            else maxOf(0, records[i].let(selector) - records[i - 1].let(selector))
        }

    val jankDeltas = remember(records) { toDelta { it.jankCount } }
    val bigJankDeltas = remember(records) { toDelta { it.bigJankCount } }
    val hasBig = bigJankDeltas.any { it > 0 }

    val jankLabel = stringResource(R.string.fps_series_jank)
    val bigJankLabel = stringResource(R.string.fps_series_big_jank)
    val totalLabel = stringResource(R.string.fps_stat_total)

    val allKeys = mutableListOf("jank")
    val allLabels = mutableListOf(jankLabel)
    val allColors = mutableListOf(ChartRed)
    if (hasBig) { allKeys.add("big_jank"); allLabels.add(bigJankLabel); allColors.add(Color(0xFFD32F2F)) }

    val seriesVis = rememberPersistedVisibility("jank", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    if (seriesVis["jank"] != false) { visLabels.add(jankLabel); visColors.add(ChartRed); visData.add(jankDeltas) }
    if (hasBig && seriesVis["big_jank"] != false) { visLabels.add(bigJankLabel); visColors.add(Color(0xFFD32F2F)); visData.add(bigJankDeltas) }

    if (visData.isEmpty()) return

    val totalJank = jankDeltas.sum()
    val totalBig = bigJankDeltas.sum()
    val subtitle = if (hasBig) "$totalLabel: $jankLabel=$totalJank  $bigJankLabel=$totalBig" else "$totalLabel: $totalJank"

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(records, visData, visColors, visLabels, integerStartAxis = true, modifier = Modifier.fillMaxSize())
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_chart_jank),
            subtitle = subtitle,
            allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis, prefKey = "jank", allKeys = allKeys,
            onFullscreen = onFullscreen,
        ) {
            key(visLabels.joinToString()) {
                VicoLineChart(
                    records, visData, visColors, visLabels,
                    integerStartAxis = true,
                    modifier = Modifier.fillMaxWidth().height(140.dp),
                )
            }
        }
    }
}

@Composable
internal fun PowerBatteryChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val hasPower = records.any { it.powerW != 0.0 }
    val hasBattery = records.any { it.batteryCapacity > 0 }
    if (!hasPower && !hasBattery) return

    val powerLabel = stringResource(R.string.fps_series_power)
    val capacityLabel = stringResource(R.string.fps_series_capacity)
    val maxLabel = stringResource(R.string.fps_stat_max)
    val minLabel = stringResource(R.string.fps_stat_min)
    val avgLabel = stringResource(R.string.fps_stat_avg)

    val allKeys = mutableListOf<String>()
    val allLabels = mutableListOf<String>()
    val allColors = mutableListOf<Color>()
    if (hasPower) { allKeys.add("power"); allLabels.add(powerLabel); allColors.add(PowerColor) }
    if (hasBattery) { allKeys.add("capacity"); allLabels.add(capacityLabel); allColors.add(BatteryColor) }

    val seriesVis = rememberPersistedVisibility("power_battery", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    val visOnEnd = mutableListOf<Boolean>()
    if (hasPower && seriesVis["power"] != false) {
        visLabels.add(powerLabel); visColors.add(PowerColor)
        visData.add(records.map { kotlin.math.abs(it.displayPowerW) })
        visOnEnd.add(false)
    }
    if (hasBattery && seriesVis["capacity"] != false) {
        visLabels.add(capacityLabel); visColors.add(BatteryColor)
        visData.add(records.map { it.batteryCapacity })
        visOnEnd.add(true)
    }

    if (visData.isEmpty()) return

    val subtitle = if (hasPower) {
        val pws = records.map { kotlin.math.abs(it.displayPowerW) }.filter { it > 0 }
        if (pws.isNotEmpty()) "$maxLabel: %.2fW  $minLabel: %.2fW  $avgLabel: %.2fW".format(pws.max(), pws.min(), pws.average()) else ""
    } else ""

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(
                records, visData, visColors, visLabels,
                yAxisSuffix = "W",
                seriesOnEndAxis = visOnEnd,
                endAxisSuffix = "%",
                endAxisFixedMaxY = 100.0,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        ChartCard(stringResource(R.string.fps_chart_power), subtitle = subtitle.takeIf { it.isNotEmpty() }, allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis, prefKey = "power_battery", allKeys = allKeys, onFullscreen = onFullscreen) {
            key(visLabels.joinToString()) {
                VicoLineChart(
                    records, visData, visColors, visLabels,
                    yAxisSuffix = "W",
                    seriesOnEndAxis = visOnEnd,
                    endAxisSuffix = "%",
                    endAxisFixedMaxY = 100.0,
                )
            }
        }
    }
}

@Composable
internal fun BatteryCurrentChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.batteryCurrentMa != 0 }) return
    val curData = records.map { kotlin.math.abs(it.batteryCurrentMa) }
    val maxLabel = stringResource(R.string.fps_stat_max)
    val minLabel = stringResource(R.string.fps_stat_min)
    val avgLabel = stringResource(R.string.fps_stat_avg)
    val currentLabel = stringResource(R.string.fps_series_current)
    val subtitle = "$maxLabel: ${curData.max()}mA  $minLabel: ${curData.min()}mA  $avgLabel: ${curData.average().toInt()}mA"

    if (fullscreen) {
        VicoLineChart(records, listOf(curData), listOf(CurrentColor), listOf(currentLabel), yAxisSuffix = "mA", modifier = Modifier.fillMaxSize())
    } else {
        ChartCard(stringResource(R.string.fps_chart_battery_current), subtitle = subtitle, onFullscreen = onFullscreen) {
            VicoLineChart(records, listOf(curData), listOf(CurrentColor), listOf(currentLabel), yAxisSuffix = "mA")
        }
    }
}

@Composable
internal fun TemperatureChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val hasCpu = records.any { it.cpuTemp > 0.0 }
    val hasBat = records.any { it.batteryTemp > 0.0 }
    val hasGpu = records.any { it.gpuTemp > 0.0 }
    if (!hasCpu && !hasBat && !hasGpu) return

    val cpuTempLabel = stringResource(R.string.fps_series_cpu_temp)
    val gpuTempLabel = stringResource(R.string.fps_series_gpu_temp)
    val batTempLabel = stringResource(R.string.fps_series_bat_temp)
    val maxLabel = stringResource(R.string.fps_stat_max)
    val minLabel = stringResource(R.string.fps_stat_min)
    val avgLabel = stringResource(R.string.fps_stat_avg)

    val allKeys = mutableListOf<String>()
    val allLabels = mutableListOf<String>()
    val allColors = mutableListOf<Color>()
    if (hasCpu) { allKeys.add("cpu_temp"); allLabels.add(cpuTempLabel); allColors.add(TempColor) }
    if (hasGpu) { allKeys.add("gpu_temp"); allLabels.add(gpuTempLabel); allColors.add(GpuTempColor) }
    if (hasBat) { allKeys.add("bat_temp"); allLabels.add(batTempLabel); allColors.add(BatTempColor) }

    val seriesVis = rememberPersistedVisibility("temperature", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    if (hasCpu && seriesVis["cpu_temp"] != false) { visLabels.add(cpuTempLabel); visColors.add(TempColor); visData.add(records.map { it.cpuTemp }) }
    if (hasGpu && seriesVis["gpu_temp"] != false) { visLabels.add(gpuTempLabel); visColors.add(GpuTempColor); visData.add(records.map { it.gpuTemp }) }
    if (hasBat && seriesVis["bat_temp"] != false) { visLabels.add(batTempLabel); visColors.add(BatTempColor); visData.add(records.map { it.batteryTemp }) }

    if (visData.isEmpty()) return

    val cpuTemps = records.map { it.cpuTemp }.filter { it > 0 }
    val subtitle = if (cpuTemps.isNotEmpty()) {
        "$maxLabel: %.1f\u00B0C  $minLabel: %.1f\u00B0C  $avgLabel: %.1f\u00B0C".format(cpuTemps.max(), cpuTemps.min(), cpuTemps.average())
    } else ""

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "\u00B0C", modifier = Modifier.fillMaxSize())
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_chart_temperature),
            subtitle = subtitle.takeIf { it.isNotEmpty() },
            allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis, prefKey = "temperature", allKeys = allKeys,
            onFullscreen = onFullscreen,
        ) {
            key(visLabels.joinToString()) {
                VicoLineChart(records, visData, visColors, visLabels, yAxisSuffix = "\u00B0C")
            }
        }
    }
}

@Composable
internal fun DdrFreqChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.ddrFreqMbps > 0 }) return
    val ddrData = records.map { it.ddrFreqMbps }
    val maxLabel = stringResource(R.string.fps_stat_max)
    val minLabel = stringResource(R.string.fps_stat_min)
    val avgLabel = stringResource(R.string.fps_stat_avg)
    val ddrLabel = stringResource(R.string.fps_series_ddr_freq)
    val nonZero = ddrData.filter { it > 0 }
    val subtitle = if (nonZero.isNotEmpty()) {
        "$maxLabel: ${nonZero.max()} Mbps  $minLabel: ${nonZero.min()} Mbps  $avgLabel: ${nonZero.average().toInt()} Mbps"
    } else ""

    if (fullscreen) {
        VicoLineChart(records, listOf(ddrData), listOf(DdrColor), listOf(ddrLabel), yAxisSuffix = "Mbps", modifier = Modifier.fillMaxSize())
    } else {
        ChartCard(stringResource(R.string.fps_chart_ddr_freq), subtitle = subtitle.takeIf { it.isNotEmpty() }, onFullscreen = onFullscreen) {
            VicoLineChart(records, listOf(ddrData), listOf(DdrColor), listOf(ddrLabel), yAxisSuffix = "Mbps")
        }
    }
}

@Composable
internal fun MemoryChart(
    records: List<FpsFrameRecord>,
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    if (records.none { it.memTotalMb > 0 && it.memUsedMb > 0 }) return

    val usageLabel = stringResource(R.string.fps_series_mem_usage)
    val usedLabel = stringResource(R.string.fps_series_mem_used)
    val maxLabel = stringResource(R.string.fps_stat_max)
    val minLabel = stringResource(R.string.fps_stat_min)
    val avgLabel = stringResource(R.string.fps_stat_avg)

    val usagePct = records.map { r ->
        if (r.memTotalMb > 0) r.memUsedMb.toDouble() / r.memTotalMb * 100.0 else 0.0
    }
    val usedMb = records.map { it.memUsedMb }

    val allKeys = mutableListOf("usage", "used")
    val allLabels = mutableListOf(usageLabel, usedLabel)
    val allColors = mutableListOf(MemUsageColor, MemUsedColor)

    val seriesVis = rememberPersistedVisibility("memory", allKeys)

    val visLabels = mutableListOf<String>()
    val visColors = mutableListOf<Color>()
    val visData = mutableListOf<List<Number>>()
    val visOnEnd = mutableListOf<Boolean>()
    if (seriesVis["usage"] != false) {
        visLabels.add(usageLabel); visColors.add(MemUsageColor); visData.add(usagePct); visOnEnd.add(false)
    }
    if (seriesVis["used"] != false) {
        visLabels.add(usedLabel); visColors.add(MemUsedColor); visData.add(usedMb); visOnEnd.add(true)
    }

    if (visData.isEmpty()) return

    val nonZero = usedMb.filter { it > 0 }
    val totalMb = records.firstOrNull { it.memTotalMb > 0 }?.memTotalMb ?: 0
    val subtitle = if (nonZero.isNotEmpty()) {
        "$maxLabel: ${nonZero.max()} MB  $minLabel: ${nonZero.min()} MB  $avgLabel: ${nonZero.average().toInt()} MB / $totalMb MB"
    } else ""

    if (fullscreen) {
        key(visLabels.joinToString()) {
            VicoLineChart(
                records, visData, visColors, visLabels,
                yAxisSuffix = "%",
                fixedMaxY = 100.0,
                seriesOnEndAxis = visOnEnd,
                endAxisSuffix = "MB",
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        ChartCard(
            stringResource(R.string.fps_chart_memory),
            subtitle = subtitle.takeIf { it.isNotEmpty() },
            allLabels = allLabels, allColors = allColors, seriesVisibility = seriesVis,
            prefKey = "memory", allKeys = allKeys,
            onFullscreen = onFullscreen,
        ) {
            key(visLabels.joinToString()) {
                VicoLineChart(
                    records, visData, visColors, visLabels,
                    yAxisSuffix = "%",
                    fixedMaxY = 100.0,
                    seriesOnEndAxis = visOnEnd,
                    endAxisSuffix = "MB",
                )
            }
        }
    }
}

// ---- Section Options Dialog ----

@Composable
private fun SectionOptionsDialog(
    visibility: MutableMap<ChartSection, Boolean>,
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fps_chart_options_title)) },
        text = {
            Column {
                val checkedCount = ChartSection.entries.count { visibility[it] != false }
                ChartSection.entries.forEach { section ->
                    val checked = visibility[section] != false
                    val isLast = checked && checkedCount == 1
                    Row(
                        Modifier.fillMaxWidth().hapticClickable { if (!isLast) visibility[section] = !checked },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { if (!isLast || it) visibility[section] = it },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(section.labelRes), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { view.hapticClick(); onDismiss() }) { Text(stringResource(R.string.fps_confirm)) } },
    )
}

// ---- Helpers ----

private fun fpsStatColor(fps: Double): Color = when {
    fps >= 50.0 -> ChartGreen; fps >= 30.0 -> ChartYellow; else -> ChartRed
}

private fun smoothnessColor(pct: Double): Color = when {
    pct >= 80.0 -> ChartGreen; pct >= 50.0 -> ChartYellow; else -> ChartRed
}

private fun tempStatColor(temp: Double): Color = when {
    temp < 45.0 -> ChartGreen; temp < 60.0 -> ChartYellow; else -> ChartRed
}

private fun formatDuration(seconds: Long): String {
    val h = seconds / 3600; val m = (seconds % 3600) / 60; val s = seconds % 60
    return when {
        h > 0 -> "%d:%02d:%02d".format(h, m, s); m > 0 -> "%d:%02d".format(m, s); else -> "${s}s"
    }
}

// ---- Export Banner ----

private const val BANNER_BASE_URL = "https://om.cloudorz.com/"

internal fun createExportBanner(context: Context, width: Int): Bitmap {
    val qrUrl = BANNER_BASE_URL
    val bannerH = (width * 0.08f).toInt().coerceIn(72, 140)
    val bitmap = createBitmap(width, bannerH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val pad = bannerH * 0.2f

    canvas.drawColor("#0D1B2A".toColorInt())

    // Accent line at bottom
    val linePaint = Paint().apply { color = "#1B6CA8".toColorInt(); style = Paint.Style.FILL }
    canvas.drawRect(0f, bannerH - 2f, width.toFloat(), bannerH.toFloat(), linePaint)

    // ---- Left: App Icon ----
    val iconSize = (bannerH * 0.55f).toInt()
    val iconTop = (bannerH - iconSize) / 2f
    val icon = try {
        context.packageManager.getApplicationIcon(context.packageName)
    } catch (_: Exception) { null }
    if (icon != null) {
        val iconBmp = icon.toBitmapSafe(iconSize, iconSize)
        val iconLeft = pad
        canvas.withSave {
            val iconRect = RectF(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            val path = android.graphics.Path().apply { addRoundRect(iconRect, iconSize * 0.22f, iconSize * 0.22f, android.graphics.Path.Direction.CW) }
            clipPath(path)
            drawBitmap(iconBmp, iconLeft, iconTop, null)
        }
        iconBmp.recycle()
    }

    // ---- Text: "OpenMonitor" + version + url ----
    val textLeft = pad + iconSize + pad * 0.6f
    val centerY = bannerH / 2f

    val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = bannerH * 0.28f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    val version = try {
        "v" + (context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "")
    } catch (_: Exception) { "" }
    val versionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = "#667788".toColorInt()
        textSize = bannerH * 0.18f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    val urlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = "#4A5568".toColorInt()
        textSize = bannerH * 0.16f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    // Measure to lay out on single line: "OpenMonitor  v0.0.1     om.cloudorz.com"
    val nameWidth = namePaint.measureText("OpenMonitor")
    val versionWidth = versionPaint.measureText(version)
    val gap1 = bannerH * 0.15f  // gap between name and version
    val gap2 = bannerH * 0.35f  // wider gap before url

    val baselineY = centerY + bannerH * 0.1f
    canvas.drawText("OpenMonitor", textLeft, baselineY, namePaint)
    canvas.drawText(version, textLeft + nameWidth + gap1, baselineY, versionPaint)
    canvas.drawText("om.cloudorz.com", textLeft + nameWidth + gap1 + versionWidth + gap2, baselineY, urlPaint)

    // ---- Right: QR Code ----
    val qrSize = (bannerH * 0.72f).toInt()
    val qrBmp = generateQrBitmap(qrUrl, qrSize)
    if (qrBmp != null) {
        val qrLeft = width - pad - qrSize
        val qrTop = (bannerH - qrSize) / 2f

        val qrBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
        val qrPad = qrSize * 0.04f
        val r = qrPad * 1.5f
        canvas.drawRoundRect(
            RectF(qrLeft - qrPad, qrTop - qrPad, qrLeft + qrSize + qrPad, qrTop + qrSize + qrPad),
            r, r, qrBgPaint,
        )
        canvas.drawBitmap(qrBmp, qrLeft, qrTop, null)
        qrBmp.recycle()
    }

    return bitmap
}

internal fun prependBanner(banner: Bitmap, content: Bitmap): Bitmap {
    val result = createBitmap(content.width, banner.height + content.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    canvas.drawBitmap(banner, 0f, 0f, null)
    canvas.drawBitmap(content, 0f, banner.height.toFloat(), null)
    return result
}

private fun generateQrBitmap(content: String, size: Int): Bitmap? {
    if (content.isEmpty()) return null
    return try {
        val hints = mapOf(
            EncodeHintType.MARGIN to 0,
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
        )
        // Render at higher resolution, then scale down for crisp edges
        val renderSize = size.coerceAtLeast(512)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, renderSize, renderSize, hints)
        val raw = createBitmap(renderSize, renderSize, Bitmap.Config.RGB_565)
        for (x in 0 until renderSize) {
            for (y in 0 until renderSize) {
                raw[x, y] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
        }
        if (renderSize == size) raw
        else raw.scale(size, size).also { raw.recycle() }
    } catch (_: Exception) {
        null
    }
}

private fun Drawable.toBitmapSafe(width: Int, height: Int): Bitmap {
    if (this is BitmapDrawable && bitmap != null) return bitmap.scale(width, height)
    val bmp = createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, width, height)
    draw(canvas)
    return bmp
}

private fun Drawable.toBitmap(width: Int, height: Int): Bitmap {
    if (this is BitmapDrawable && bitmap != null) return bitmap
    val bmp = createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    return bmp
}

@Composable
private fun ThreadUsageEntryCard(onClick: () -> Unit) {
    val view = LocalView.current
    Card(
        Modifier.fillMaxWidth().hapticClickable { view.hapticClick(); onClick() },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.fps_section_thread_usage),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    stringResource(R.string.fps_thread_usage_entry_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
