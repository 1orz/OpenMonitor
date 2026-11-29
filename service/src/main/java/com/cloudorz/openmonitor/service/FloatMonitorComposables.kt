package com.cloudorz.openmonitor.service

import com.cloudorz.openmonitor.core.common.AffinityKind
import com.cloudorz.openmonitor.core.common.classifyAffinity
import com.cloudorz.openmonitor.core.common.findProcessorClusterIdx
import com.cloudorz.openmonitor.core.model.battery.BatteryDisplayConfig
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeviceThermostat
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.isSystemInDarkTheme
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import kotlinx.coroutines.delay

/** Modifier that performs haptic feedback on click. */
@Composable
private fun Modifier.hapticClickable(onClick: () -> Unit): Modifier {
    val view = LocalView.current
    return this.clickable {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onClick()
    }
}

// Fully opaque — transparency is now driven by the per-window alpha set
// from user preferences. Keeping the old alpha-baked colors here meant
// the slider at 100% still looked see-through.
private val BG: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xFF1A1A1A) else Color(0xFFF5F5F5)

// Dimmer text / lighter accents than the old bright-white + 400-tier
// Material palette — user felt the original was too harsh. Dark-mode
// text drops to ~88% opacity and secondary to ~60%. Accent colors step
// from Material 400 → 300 so the gauge arcs read as pastel rather than
// fluorescent.
private val TextPrimary: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xE0FFFFFF) else Color(0xFF1C1C1E)
private val TextSecondary: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0x99FFFFFF) else Color(0x991C1C1E)
private val CpuColor = Color(0xFF64B5F6)
private val CurrentColor = Color(0xFF4FC3F7)

private val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Bold,
)

// Load monitor (UI design inspired by Metric). Both modes show the same
// three rings — only their position changes — so a mode switch is one
// shared-element flight plus a text fade, never a re-layout.

// Fast start, long soft landing. Frame size, ring flight and
// text fade share it so the window reads as one object morphing.
private val MorphEasing = CubicBezierEasing(0.15f, 1f, 0.3f, 1f)

private fun <T> morphSpec(expanding: Boolean) =
    tween<T>(durationMillis = if (expanding) 420 else 360, easing = MorphEasing)

// Ring flight between the compact row and the full column. A straight rect
// tween — GPU/BAT slide from beside CPU to below it, which reads as a 90°
// turn around CPU.
@OptIn(ExperimentalSharedTransitionApi::class)
private val MorphBounds = BoundsTransform { initial, target ->
    morphSpec(expanding = target.height > initial.height)
}

private val LoadPad = 6.dp
private val LoadRingSize = 32.dp
private val LoadRingItemHeight = 42.dp // ring + 2dp gap + 8dp bottom label
private val LoadRowHeight = 8.5.dp
private val LoadCompactSize = DpSize(124.dp, 54.dp)
private val LoadExpandedWidth = 134.dp
private val LoadShape = RoundedCornerShape(10.dp)

private val LoadText = MonoStyle.copy(
    fontSize = 7.sp,
    lineHeight = 7.sp,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
)

/** Load colour: green below 70 %, amber below 90 %, red above. */
private fun loadColor(fraction: Float): Color = when {
    fraction < 0.7f -> Color(0xFF00E676)
    fraction < 0.9f -> Color(0xFFFFB300)
    else -> Color(0xFFEF5350)
}

private fun mhzText(mhz: Int?): String = if (mhz != null && mhz > 0) "${mhz}MHz" else "-- MHz"

private fun celsiusText(c: Double?): String =
    if (c != null && c != 0.0 && c in -40.0..150.0) "%.0f℃".format(c) else "--℃"

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun FloatLoadMonitorContent(service: FloatMonitorService) {
    val compact by service.loadMonitorCompact.collectAsState()
    val clusters by service.cpuClusters.collectAsState()
    val m by service.metrics.collectAsState()

    val coreLoads = m.cpuCoreLoads.orEmpty()
    val coreFreqs = m.cpuCoreFreqs.orEmpty()
    // Without cluster info all cores form one group.
    val groups = clusters.map { it.coreIndices }.filter { it.isNotEmpty() }
        .ifEmpty { if (coreLoads.isEmpty()) emptyList() else listOf(coreLoads.indices.toList()) }
    fun maxFreq(cores: List<Int>): Int? = cores.maxOfOrNull { coreFreqs.getOrElse(it) { 0 } }
    // The CPU ring shows the fastest cluster's current clock.
    val primeCores = clusters.maxByOrNull { it.maxFreqKHz }?.coreIndices?.takeIf { it.isNotEmpty() }
        ?: coreLoads.indices.toList()
    val cpu = ((m.cpuLoad ?: 0.0) / 100.0).toFloat()
    val gpu = ((m.gpuLoad ?: 0.0) / 100.0).toFloat()
    val bat = (m.batteryLevel / 100f).coerceIn(0f, 1f)
    val powerW = m.currentMa?.takeIf { m.batteryVoltage > 0 }
        ?.let { it * m.batteryVoltage / 1000.0 * BatteryDisplayConfig.cellMultiplier }

    // Expanded height follows the core count: 5 fixed rows plus, per cluster,
    // a header and one row per core.
    val rowCount = 5 + groups.sumOf { it.size + 1 }
    val expandedHeight = maxOf(136.dp, LoadRowHeight * rowCount + 2.dp) + LoadPad * 2
    val width = animateDpAsState(
        targetValue = if (compact) LoadCompactSize.width else LoadExpandedWidth,
        animationSpec = morphSpec(expanding = !compact),
        label = "loadWidth",
    )
    val height = animateDpAsState(
        targetValue = if (compact) LoadCompactSize.height else expandedHeight,
        animationSpec = morphSpec(expanding = !compact),
        label = "loadHeight",
    )

    // Frame size is read in the layout phase only (no recomposition while it
    // animates); the window is WRAP_CONTENT and follows every frame. Content
    // keeps its natural size and is revealed by the clip as the frame grows.
    SharedTransitionLayout(
        modifier = Modifier
            .layout { measurable, _ ->
                val w = width.value.roundToPx()
                val h = height.value.roundToPx()
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(w, h) { placeable.place(0, 0) }
            }
            .clip(LoadShape)
            .background(BG),
    ) {
        AnimatedContent(
            targetState = compact,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                val expanding = !targetState
                fadeIn(morphSpec(expanding)) togetherWith fadeOut(morphSpec(expanding)) using null
            },
            label = "loadMode",
        ) { isCompact ->
            val rings: @Composable () -> Unit = {
                LoadRing(
                    center = "CPU",
                    fraction = cpu,
                    bottom = mhzText(maxFreq(primeCores)),
                    color = loadColor(cpu),
                    modifier = Modifier.sharedElement(rememberSharedContentState("cpu"), this, boundsTransform = MorphBounds),
                )
                LoadRing(
                    center = "GPU",
                    fraction = gpu,
                    bottom = mhzText(m.gpuFreqMhz),
                    color = loadColor(gpu),
                    modifier = Modifier.sharedElement(rememberSharedContentState("gpu"), this, boundsTransform = MorphBounds),
                )
                LoadRing(
                    center = "${m.batteryLevel}%",
                    fraction = bat,
                    bottom = celsiusText(m.batteryTemp),
                    color = loadColor(1f - bat),
                    modifier = Modifier.sharedElement(rememberSharedContentState("bat"), this, boundsTransform = MorphBounds),
                )
            }
            Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).padding(LoadPad)) {
                if (isCompact) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { rings() }
                } else {
                    Row {
                        Column(
                            modifier = Modifier.width(44.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) { rings() }
                        Spacer(Modifier.width(1.5.dp))
                        Column {
                            LoadRow("RAM", "${(m.memUsed ?: 0.0).toInt()}%", m.memVirtualUsed?.let { "${it.toInt()}%" })
                            LoadRow("DDR", m.ddrFreqMbps?.takeIf { it > 0 }?.toString() ?: "--", sub = true)
                            LoadRow("CPU", celsiusText(m.cpuTemp))
                            groups.forEach { cores ->
                                val name = if (cores.size == 1) "${cores[0]}" else "${cores.first()}-${cores.last()}"
                                LoadRow(name, mhzText(maxFreq(cores)))
                                cores.forEach { core ->
                                    // Effective clock from measured cycles (differs per core,
                                    // idle excluded); scaling_cur_freq only when there's no
                                    // cycle data — it's one value for the whole cluster.
                                    val mhz = m.cpuCoreCycles?.getOrNull(core)?.let { if (it >= 0) it / 1_000_000 else null }
                                        ?: coreFreqs.getOrNull(core)?.toLong()?.takeIf { m.cpuCoreCycles == null && it > 0 }
                                    LoadRow(
                                        label = "${coreLoads.getOrElse(core) { 0.0 }.toInt()}%",
                                        value = if (mhz != null) "${mhz}M" else "--M",
                                        sub = true,
                                    )
                                }
                            }
                            LoadRow("FPS", m.currentFps?.let { "%.0f".format(it) } ?: "--")
                            LoadRow("PWR", powerW?.let { "%+.2fW".format(it) } ?: "--W")
                        }
                    }
                }
            }
        }
    }
}

/** Ring: full circle from 12 o'clock, [center] inside, [bottom] below. */
@Composable
private fun LoadRing(
    center: String,
    fraction: Float,
    bottom: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val textColor = TextPrimary
    val track = textColor.copy(alpha = 0.2f)
    val sweep = 360f * fraction.coerceIn(0f, 1f)
    Box(modifier.size(LoadRingSize, LoadRingItemHeight)) {
        Canvas(Modifier.size(LoadRingSize)) {
            val stroke = 4.dp.toPx()
            val topLeft = Offset(stroke / 2, stroke / 2)
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val style = Stroke(width = stroke, cap = StrokeCap.Round)
            drawArc(track, 0f, 360f, false, topLeft, arcSize, style = style)
            drawArc(color, -90f, sweep, false, topLeft, arcSize, style = style)
        }
        Box(Modifier.size(LoadRingSize), contentAlignment = Alignment.Center) {
            BasicText(center, style = LoadText.copy(color = textColor), maxLines = 1, softWrap = false)
        }
        Box(
            Modifier.align(Alignment.BottomCenter).size(LoadRingSize, 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                bottom,
                style = LoadText.copy(fontSize = 6.sp, lineHeight = 6.sp, color = textColor),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** One detail line: right-aligned label ("#" marks a header), fixed-width value columns. */
@Composable
private fun LoadRow(label: String, value: String, value2: String? = null, sub: Boolean = false) {
    val style = LoadText.copy(color = TextPrimary)
    Row(Modifier.height(LoadRowHeight), verticalAlignment = Alignment.CenterVertically) {
        BasicText(
            if (sub) label else "#$label",
            Modifier.width(20.dp),
            style = style.copy(textAlign = TextAlign.End),
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.width(10.dp))
        if (value2 == null) {
            BasicText(value, Modifier.width(46.dp), style = style, maxLines = 1, softWrap = false)
        } else {
            BasicText(value, Modifier.width(18.dp), style = style, maxLines = 1, softWrap = false)
            Spacer(Modifier.width(1.5.dp))
            BasicText(value2, Modifier.width(22.dp), style = style, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
fun FloatMiniMonitorContent(service: FloatMonitorService) {
    val m by service.metrics.collectAsState()
    val cpu = m.cpuLoad
    val gpu = m.gpuLoad
    val temp = m.cpuTemp
    val fps = m.currentFps
    val mA = m.currentMa
    val coreLoads = m.cpuCoreLoads
    val coreFreqs = m.cpuCoreFreqs
    val gpuFreq = m.gpuFreqMhz
    val batTemp = m.batteryTemp
    val batVoltage = m.batteryVoltage
    val showCpuFreq by service.miniShowCpuFreq.collectAsState()
    val showGpuFreq by service.miniShowGpuFreq.collectAsState()
    val showNetSpeed by service.miniShowNetSpeed.collectAsState()
    val fpsDecimal by service.miniFpsDecimal.collectAsState()
    val clusters by service.cpuClusters.collectAsState()
    // One colour per cluster, indexed by core.
    val coreColors = remember(clusters) {
        val colors = mutableListOf<Color>()
        clusters.forEachIndexed { idx, c ->
            c.coreIndices.forEach { core ->
                while (colors.size <= core) colors.add(CpuColor)
                colors[core] = clusterBarColor(idx, clusters.size)
            }
        }
        colors.toList()
    }
    val netSpeedMode by service.miniNetSpeedMode.collectAsState()
    val rxSpeed = m.netRxSpeed
    val txSpeed = m.netTxSpeed

    // Battery cycle is wall-clock driven so the 3 s rotation stays steady
    // regardless of the user-selected metrics interval (500 ms / 1 s / 2 s).
    var batCycleIndex by remember { mutableIntStateOf(((System.currentTimeMillis() / 3000L) % 3L).toInt()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(3000L)
            batCycleIndex = ((System.currentTimeMillis() / 3000L) % 3L).toInt()
        }
    }

    Box(
        modifier = Modifier
            .background(Color(0x66000000), RoundedCornerShape(3.dp))
            .padding(start = 3.dp, end = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // CPU: icon + inline core bar chart + percentage
            Icon(
                imageVector = Icons.Filled.Memory,
                contentDescription = null,
                modifier = Modifier.size(9.dp),
                tint = Color.White,
            )
            val cores = coreLoads
            if (!cores.isNullOrEmpty()) {
                CpuCoreBarChart(
                    coreLoads = cores,
                    coreColors = coreColors,
                    modifier = Modifier
                        .width(28.dp)
                        .height(8.dp),
                )
            }
            val cpuVal = cpu
            MiniText(if (cpuVal != null) "%3d%%".format(cpuVal.toInt()) else " --%")
            val freqs = coreFreqs
            if (showCpuFreq && !freqs.isNullOrEmpty()) {
                MiniText("${freqs.max()}M", TextSecondary)
            }

            val gpuVal = gpu
            val gpuFreqVal = gpuFreq
            if (gpuVal != null) {
                val gpuText = if (showGpuFreq && gpuFreqVal != null && gpuFreqVal > 0) {
                    "%d%%/%dM".format(gpuVal.toInt(), gpuFreqVal)
                } else {
                    "%3d%%".format(gpuVal.toInt())
                }
                MiniIconLabel(Icons.Filled.Speed, gpuText, Color.White)
            }
            val tempVal = temp
            val tempText = if (tempVal != null) "%3.0f\u00B0".format(tempVal) else " --\u00B0"
            MiniIconLabel(Icons.Filled.DeviceThermostat, tempText, Color.White)
            val fpsVal = fps
            val fpsText = when {
                fpsDecimal && fpsVal == null -> " --.-"
                fpsDecimal -> "%5.1f".format(fpsVal!!.coerceAtLeast(0.0))
                fpsVal == null -> " --"
                else -> "%3d".format(fpsVal.coerceAtLeast(0.0).toInt()) // truncate, not round
            }
            MiniIconLabel(Icons.Filled.SlowMotionVideo, fpsText, Color.White)

            // Cycle: battery current → temp → power
            val batTempVal = batTemp
            val mAVal = mA
            val voltage = batVoltage
            when (batCycleIndex) {
                0 -> {
                    val text = if (mAVal != null) "%dmA".format(mAVal) else "--mA"
                    MiniIconLabel(Icons.Filled.Bolt, text, Color.White)
                }
                1 -> {
                    val text = if (batTempVal != null && batTempVal > 0.0) "%.1f\u00B0".format(batTempVal) else "--\u00B0"
                    MiniIconLabel(Icons.Filled.Bolt, text, Color.White)
                }
                2 -> {
                    val powerW = if (mAVal != null && voltage > 0) mAVal * voltage / 1000.0 * BatteryDisplayConfig.cellMultiplier else null
                    val text = if (powerW != null) "%.1fW".format(powerW) else "--W"
                    MiniIconLabel(Icons.Filled.Bolt, text, Color.White)
                }
            }

            // Network speed — arrow colored, value white
            if (showNetSpeed) {
                if (netSpeedMode == 0) {
                    MiniColoredArrowText("\u2195", Color(0xFF80DEEA), formatMiniSpeed(rxSpeed + txSpeed))
                } else {
                    MiniColoredArrowText("\u2193", Color(0xFF66BB6A), formatMiniSpeed(rxSpeed))
                    MiniColoredArrowText("\u2191", Color(0xFFFF7043), formatMiniSpeed(txSpeed))
                }
            }
        }
    }
}

@Composable
private fun MiniIconLabel(icon: ImageVector, value: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(9.dp),
            tint = color,
        )
        BasicText(
            text = value,
            style = MonoStyle.copy(
                fontSize = 8.sp,
                color = color,
                letterSpacing = 0.sp,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun formatMiniSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1_000_000L -> "%.1fM".format(bytesPerSec / 1_000_000.0)
    bytesPerSec >= 1_000L -> "%.0fK".format(bytesPerSec / 1_000.0)
    else -> "${bytesPerSec}B"
}

@Composable
private fun MiniText(value: String, color: Color = Color.White) {
    BasicText(
        text = value,
        style = MonoStyle.copy(fontSize = 8.sp, color = color, letterSpacing = 0.sp),
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun MiniColoredArrowText(arrow: String, arrowColor: Color, value: String) {
    BasicText(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = arrowColor)) { append(arrow) }
            withStyle(SpanStyle(color = Color.White)) { append(value) }
        },
        style = MonoStyle.copy(fontSize = 8.sp, letterSpacing = 0.sp),
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun CpuCoreBarChart(coreLoads: List<Double>, coreColors: List<Color>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val barCount = coreLoads.size
        if (barCount == 0) return@Canvas
        val gap = 1.dp.toPx()
        val totalGaps = gap * (barCount - 1)
        val barWidth = (size.width - totalGaps) / barCount
        val cornerRadius = CornerRadius(1.dp.toPx())

        coreLoads.forEachIndexed { i, load ->
            val clamped = load.coerceIn(0.0, 100.0).toFloat()
            // Hue = cluster, intensity = load.
            val color = coreColors.getOrElse(i) { CpuColor }
            val alpha = 0.5f + 0.5f * clamped / 100f
            val barHeight = (size.height * (clamped / 100f)).coerceAtLeast(size.height * 0.05f)
            val x = i * (barWidth + gap)

            drawRoundRect(
                color = color.copy(alpha = alpha),
                topLeft = Offset(x, size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = cornerRadius,
            )
        }
    }
}

@Composable
fun FloatFpsContent(service: FloatMonitorService) {
    val fps = service.metrics.collectAsState().value.currentFps
    val recordingState by service.fpsRecordingState.collectAsState()
    val recordingInfo by service.fpsRecordingInfo.collectAsState()
    val showDurationMenu by service.fpsShowDurationMenu.collectAsState()
    val isInteracting by service.fpsInteracting.collectAsState()
    val fpsDecimal by service.fpsRecorderDecimal.collectAsState()

    val isRecording = recordingState == com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.RECORDING
    val isCountdown = recordingState == com.cloudorz.openmonitor.core.data.datasource.FpsRecordingState.COUNTDOWN

    // Shadow background that appears during drag and fades out 1s after release
    val bgAlpha by animateFloatAsState(
        targetValue = if (isInteracting) 1f else 0f,
        animationSpec = tween(durationMillis = if (isInteracting) 150 else 600),
        label = "dragBgAlpha",
    )

    // Red breathing border animation for recording state
    val breathTransition = rememberInfiniteTransition(label = "breathBorder")
    val breathAlpha by breathTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breathAlpha",
    )

    val shape = RoundedCornerShape(6.dp)

    // Use Box to layer the duration menu on top without shifting the FPS display
    Box {
        // Main FPS column — always stays in place
        Column(
            modifier = Modifier.align(Alignment.TopStart),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Main FPS display
            Box(
                modifier = Modifier
                    .then(
                        // Drag shadow: only during touch, NOT during recording
                        if (bgAlpha > 0f && !isRecording && !isCountdown) {
                            Modifier.background(Color(0xFF000000).copy(alpha = bgAlpha * 0.35f), shape)
                        } else {
                            Modifier
                        }
                    )
                    .then(
                        when {
                            isRecording -> Modifier
                                .border(
                                    width = 1.dp,
                                    color = Color(0xFFF44336).copy(alpha = breathAlpha),
                                    shape = shape,
                                )
                            isCountdown -> Modifier
                                .background(Color(0x22000000), shape)
                                .border(
                                    width = 1.dp,
                                    color = Color(0xFF2196F3).copy(alpha = breathAlpha),
                                    shape = shape,
                                )
                            else -> Modifier
                        }
                    )
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                val text = when {
                    isCountdown -> "${recordingInfo.countdownSeconds}"
                    fps != null && fpsDecimal -> "%.1f".format(fps)
                    fps != null -> "%d".format(fps.toInt()) // truncate, not round
                    else -> "--"
                }
                val textColor = when {
                    isCountdown -> Color(0xFF2196F3)
                    fps != null -> fpsColor(fps)
                    else -> TextSecondary
                }
                // Invisible reference text to lock the width (5 / 3 monospace chars)
                val fpsStyle = remember { MonoStyle.copy(fontSize = 15.sp) }
                val fpsRefStyle = remember(fpsStyle) { fpsStyle.copy(color = Color.Transparent) }
                val fpsValueStyle = remember(fpsStyle, textColor) {
                    fpsStyle.copy(color = textColor, textAlign = TextAlign.Center)
                }
                Box(contentAlignment = Alignment.Center) {
                    BasicText(
                        text = if (fpsDecimal) "000.0" else "000",
                        style = fpsRefStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                    BasicText(
                        text = text,
                        style = fpsValueStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            // Recording elapsed time indicator
            if (isRecording) {
                val elapsed = recordingInfo.elapsedSeconds
                val limit = recordingInfo.durationLimitSeconds
                val remaining = recordingInfo.remainingSeconds
                Spacer(modifier = Modifier.height(2.dp))
                BasicText(
                    text = if (limit > 0) formatCompactDuration(remaining) else formatCompactDuration(elapsed),
                    style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFFF44336).copy(alpha = 0.9f)),
                )
            }
        }

        // Duration selection menu — floats below and to the end, never shifts the FPS display
        AnimatedVisibility(
            visible = showDurationMenu,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 28.dp),
            enter = fadeIn(tween(150)) + scaleIn(tween(150), initialScale = 0.8f),
            exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.8f),
        ) {
            Row(
                modifier = Modifier
                    .background(Color(0xDD000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(10, 30, 0).forEach { minutes ->
                    DurationButton(
                        label = if (minutes > 0) "${minutes}m" else "\u221E",
                        onClick = { service.onFpsDurationSelected(minutes) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DurationButton(label: String, onClick: () -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    val alpha by animateFloatAsState(
        targetValue = if (pressed) 1.0f else 0.5f,
        animationSpec = tween(100),
        label = "btnAlpha",
    )

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color.White.copy(alpha = alpha * 0.25f))
            .hapticClickable {
                pressed = true
                onClick()
            }
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = MonoStyle.copy(
                fontSize = 11.sp,
                color = Color.White.copy(alpha = 0.7f + alpha * 0.3f),
            ),
        )
    }

    // Reset pressed state after brief highlight
    LaunchedEffect(pressed) {
        if (pressed) {
            delay(200)
            pressed = false
        }
    }
}

private fun formatCompactDuration(seconds: Long): String {
    val m = seconds / 60
    val s = seconds % 60
    return if (m > 0) "%d:%02d".format(m, s) else "${s}s"
}

@Composable
fun FloatTemperatureContent(service: FloatMonitorService, showExtended: Boolean = false) {
    val zones by service.thermalZones.collectAsState()
    val categories = remember(zones, showExtended) { categorizeThermalZones(zones, showExtended) }
    val byId = categories.associateBy { it.id }

    Box(
        modifier = Modifier
            .background(BG, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Column(modifier = Modifier.width(IntrinsicSize.Max)) {
            PRIMARY_THERMAL.forEach { (id, label) -> ThermalRow(label, byId[id]?.maxTemp) }
            if (showExtended) {
                categories.filter { c -> PRIMARY_THERMAL.none { it.first == c.id } }.forEach { cat ->
                    ThermalRow(thermalCategoryLabel(cat.id), cat.maxTemp)
                }
            }
        }
    }
}

// ---- Thermal zone classification ----

private data class ThermalCategoryInfo(val id: String, val maxTemp: Double)

/** Always shown, in this order ("--" when the SoC has no such zone); extended
 *  mode appends every other category found. */
private val PRIMARY_THERMAL = listOf("cpu" to "CPU", "gpu" to "GPU", "ddr" to "DDR", "battery" to "BAT")

private val CATEGORY_ORDER = listOf(
    "cpu", "gpu", "npu", "soc", "modem", "battery", "skin",
    "wifi", "camera", "ddr", "video", "charger", "pa",
    "usb", "display", "audio", "storage", "tpu",
)

/** Categories that are hidden by default and only shown when extended mode is enabled. */
private val EXTENDED_CATEGORIES = setOf("usb", "display", "audio", "storage", "tpu")

private fun categorizeThermalZones(
    zones: List<ThermalZone>,
    showExtended: Boolean = false,
): List<ThermalCategoryInfo> {
    if (zones.isEmpty()) return emptyList()
    return zones
        .filter { it.temperatureCelsius > 0 }
        .groupBy { classifyThermalType(it.type) }
        .filterKeys { it != "other" && (showExtended || it !in EXTENDED_CATEGORIES) }
        .map { (cat, list) -> ThermalCategoryInfo(cat, list.maxOf { it.temperatureCelsius }) }
        .sortedBy { CATEGORY_ORDER.indexOf(it.id).let { i -> if (i < 0) 999 else i } }
}

private fun classifyThermalType(type: String): String {
    val t = type.lowercase().trim()
    return when {
        // GPU（先于 CPU 检查，避免 "gpuss" 误匹配 "cpu"）
        t.startsWith("gpuss") || t.contains("gpu") -> "gpu"
        // CPU 各核心：cpu-X-Y-usr / cpu_X_Y 等
        t.matches(Regex("cpu[_-]\\d+[_-]\\d+.*")) -> "cpu"
        // HiSilicon Kirin 大小核簇：cluster0/1/2
        t.matches(Regex("cluster\\d+")) -> "cpu"
        t.contains("cpu") -> "cpu"
        // NPU / DSP（含 Hexagon HVX）
        t.startsWith("nspss") || t.startsWith("cdsp") || t.contains("npu") ||
            t.startsWith("q6-hvx") -> "npu"
        // 基带 Modem
        t.startsWith("mdmss") || t.contains("modem") -> "modem"
        // 相机
        t.startsWith("camera") -> "camera"
        // WiFi（含高通 cwlan）
        t.startsWith("wlan") || t.startsWith("cwlan") || t.contains("wifi") -> "wifi"
        // 视频编解码
        t.startsWith("video") -> "video"
        // DDR 内存（含 PoP 封装内存）
        t.startsWith("ddr") || t.contains("dram") || t.startsWith("pop-mem") -> "ddr"
        // 电池 / PMIC / BMS（含 Kirin 的 hisi_bk_battery / bat_raw_temp / supply_*）
        t.contains("battery") || t.contains("bms") ||
            (t.startsWith("pm") && t.contains("_tz")) ||
            t.startsWith("bat_") || t.startsWith("supply_") -> "battery"
        // 充电器
        t.contains("charger") -> "charger"
        // 表面温度 / 环境（Kirin 用下划线: shell_frame/front/back, system_h 是机身）
        t.contains("skin") || t.contains("quiet-therm") || t.contains("xo-therm") ||
            t.contains("shell-therm") || t.contains("back-therm") ||
            t.startsWith("shell_") || t == "system_h" -> "skin"
        // SoC（Kirin 的 peri 周边、hisec 安全岛、dcxo 数字晶振归 SoC 大类）
        t.startsWith("aoss") || t.contains("soc") || t.contains("exynos") ||
            t == "peri" || t == "hisec" || t.startsWith("dcxo") -> "soc"
        // 功放 PA（含 rf-pa、pa-therm 格式）
        t.matches(Regex("pa[_-]\\d+.*")) || t.contains("rf-pa") ||
            t.startsWith("pa-therm") || t == "rfboard" -> "pa"
        // 高通 tsens（归类为 SoC）
        t.contains("tsens") -> "soc"
        // ---- Extended categories (opt-in) ----
        // USB / 连接器
        t.contains("usb") || t.startsWith("conn-therm") -> "usb"
        // Display
        t.contains("display") || t.startsWith("mdp") || t.contains("panel-therm") -> "display"
        // 音频子系统
        t.startsWith("audio") || t.startsWith("lpass") -> "audio"
        // 存储（UFS/eMMC）
        t.startsWith("nvm-therm") || t.contains("emmc-therm") || t.contains("ufs") -> "storage"
        // TPU (Google Tensor)
        t.contains("tpu") -> "tpu"
        else -> "other"
    }
}

@Composable
private fun thermalCategoryLabel(id: String): String = when (id) {
    "cpu" -> "CPU"
    "gpu" -> "GPU"
    "npu" -> "NPU"
    "soc" -> "SoC"
    "ddr" -> "DDR"
    "wifi" -> "WiFi"
    "pa" -> "PA"
    "video" -> "Video"
    "modem" -> "Modem"
    "camera" -> "Cam"
    "usb" -> "USB"
    "display" -> "Disp"
    "audio" -> "Audio"
    "storage" -> "UFS"
    "tpu" -> "TPU"
    "battery" -> stringResource(R.string.thermal_cat_battery)
    "skin" -> stringResource(R.string.thermal_cat_skin)
    "charger" -> stringResource(R.string.thermal_cat_charger)
    else -> id
}

@Composable
private fun ThermalRow(label: String, temp: Double?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = TextStyle(fontSize = 10.sp, color = TextPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        BasicText(
            text = if (temp != null) "${"%.1f".format(temp)}\u00B0C" else "--",
            style = MonoStyle.copy(fontSize = 10.sp, color = if (temp != null) tempColor(temp) else TextSecondary),
        )
    }
}

private val ProcessBG: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xFF1C1C2A) else Color(0xFFFFFFFF)
private val ProcessTextPrimary: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xFFEEEEEE) else Color(0xFF1A1A1A)
private val ProcessTextSecondary: Color
    @Composable get() = if (isSystemInDarkTheme()) Color(0xFFAAAAAA) else Color(0xFF666666)
private val ProcessHeaderIcon = Color(0xFF888888)

@Composable
fun FloatProcessContent(service: FloatMonitorService) {
    val processes by service.topProcesses.collectAsState()
    val hasShell by service.hasShellAccess.collectAsState()
    val filterMode by service.processFilterMode.collectAsState()
    val selectedPid by service.selectedProcessPid.collectAsState()
    val minimized by service.processMinimized.collectAsState()
    val locked by service.processLocked.collectAsState()
    val appIcons by service.processAppIcons.collectAsState()

    val shape = RoundedCornerShape(if (minimized) 6.dp else 10.dp)

    Box(
        modifier = Modifier
            .then(if (minimized) Modifier else Modifier.width(185.dp))
            .background(ProcessBG, shape)
            .padding(
                top = if (minimized) 3.dp else 6.dp,
                bottom = if (minimized) 3.dp else 8.dp,
                start = if (minimized) 6.dp else 8.dp,
                end = if (minimized) 4.dp else 8.dp,
            ),
    ) {
        Column(modifier = if (minimized) Modifier else Modifier.fillMaxWidth()) {
            if (minimized) {
                // 折叠态：紧凑一行 [ 📌 进程管理  ↗ ]
                // Drag is handled by the parent DraggableFrameLayout — keep only header content here
                // to avoid competing with the view-level drag logic, which broke landscape/immersive dragging.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (locked) {
                        Spacer(modifier = Modifier.size(14.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = null,
                            tint = ProcessTextSecondary,
                            modifier = Modifier
                                .size(14.dp)
                                .hapticClickable { service.onProcessLockToggle() },
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText(
                        text = stringResource(R.string.float_process_title),
                        style = TextStyle(fontSize = 10.sp, color = ProcessTextPrimary),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Filled.UnfoldMore,
                        contentDescription = null,
                        tint = ProcessTextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onProcessMinimizeToggle() },
                    )
                }
            } else {
                // 展开态完整 header — drag handled by parent DraggableFrameLayout
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (locked) {
                        Spacer(modifier = Modifier.size(14.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = null,
                            tint = ProcessTextSecondary,
                            modifier = Modifier
                                .size(14.dp)
                                .hapticClickable { service.onProcessLockToggle() },
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText(
                        text = stringResource(R.string.float_process_title),
                        style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = ProcessTextPrimary),
                        modifier = Modifier.weight(1f),
                    )
                    if (hasShell) {
                        val appOnly = filterMode == com.cloudorz.openmonitor.core.model.process.ProcessFilterMode.APP_ONLY
                        ProcessFilterSwitch(appOnly) { wantAppOnly ->
                            if (wantAppOnly != appOnly) service.onProcessFilterToggle()
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Icon(
                        imageVector = Icons.Filled.UnfoldLess,
                        contentDescription = null,
                        tint = ProcessTextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onProcessMinimizeToggle() }
                            .padding(1.dp),
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = ProcessTextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onProcessClose() }
                            .padding(1.dp),
                    )
                }

                // 进程列表
                Spacer(modifier = Modifier.height(4.dp))
                Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFFE0E0E0)))
                Spacer(modifier = Modifier.height(3.dp))

                if (!hasShell) {
                    BasicText(stringResource(R.string.float_need_shell), style = TextStyle(fontSize = 10.sp, color = Color(0xFFFFC107)), modifier = Modifier.padding(vertical = 8.dp))
                } else if (processes.isEmpty()) {
                    BasicText(stringResource(R.string.float_loading), style = TextStyle(fontSize = 10.sp, color = ProcessTextSecondary), modifier = Modifier.padding(vertical = 8.dp))
                } else {
                    val listState = rememberTopPinnedListState(filterMode)
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(160.dp),
                        state = listState,
                    ) {
                        items(processes, key = { it.key }) { proc ->
                            ProcessRow(
                                name = proc.name,
                                cpu = proc.cpuPercent,
                                icon = if (proc.packageName.isNotEmpty()) appIcons[proc.packageName] else null,
                                isAndroidApp = proc.packageName.isNotEmpty(),
                                isSelected = proc.pid == selectedPid,
                                onClick = {
                                    if (proc.pid == selectedPid) {
                                        service.onProcessKill(proc)
                                        service.onProcessTapped(proc) // deselect
                                    } else {
                                        service.onProcessTapped(proc)
                                    }
                                },
                            )
                        }
                    }
                    if (selectedPid != null) {
                        Spacer(modifier = Modifier.height(3.dp))
                        BasicText(
                            text = stringResource(R.string.float_tap_to_kill),
                            style = TextStyle(
                                fontSize = 8.sp,
                                color = Color(0xFFF44336).copy(alpha = 0.7f),
                                textAlign = TextAlign.Center,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * LazyColumn anchors to the first visible key, so a live re-sort that moves
 * the top row down drags the list after it — looks like it scrolled by
 * itself. While the user sits at the very top, request index 0 before each
 * layout; scrolling away releases the pin, scrolling back
 * re-engages it. New [keys] (filter / target app) start a fresh list at top.
 */
@Composable
private fun rememberTopPinnedListState(vararg keys: Any?): LazyListState {
    val state = remember(*keys) { LazyListState() }
    var pinned by remember(state) { mutableStateOf(true) }
    LaunchedEffect(state) {
        snapshotFlow { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0 }
            .collect { pinned = it }
    }
    // Runs after every recomposition (i.e. every data update) but before that
    // frame's layout, so the anchor jump never lands.
    SideEffect { if (pinned) state.requestScrollToItem(0) }
    return state
}

/** All | Apps segmented switch with a sliding thumb (process filter). */
@Composable
private fun ProcessFilterSwitch(appOnly: Boolean, onSelect: (appOnly: Boolean) -> Unit) {
    val thumbX by animateDpAsState(if (appOnly) 30.dp else 0.dp, tween(180), label = "processFilter")
    val text = ProcessTextPrimary
    Box(
        modifier = Modifier
            .size(64.dp, 20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(text.copy(alpha = 0.08f))
            .padding(2.dp),
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbX.roundToPx(), 0) }
                .size(30.dp, 16.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(text.copy(alpha = 0.16f)),
        )
        Row {
            listOf(false to R.string.float_filter_all, true to R.string.float_filter_app).forEach { (value, label) ->
                val selected = value == appOnly
                Box(
                    modifier = Modifier
                        .size(30.dp, 16.dp)
                        .hapticClickable { onSelect(value) },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = stringResource(label),
                        style = TextStyle(
                            fontSize = 8.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = text.copy(alpha = if (selected) 0.92f else 0.62f),
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private val ProcessRowHeight = 21.dp
private val ThreadRowHeight = 13.dp

@Composable
private fun ProcessRow(
    name: String,
    cpu: Double,
    icon: Bitmap? = null,
    isAndroidApp: Boolean = true,
    isSelected: Boolean = false,
    onClick: () -> Unit,
) {
    val bgColor = if (isSelected) Color(0x22F44336) else Color.Transparent
    // Fixed row height: a 1- vs 2-line name must not change the row's size,
    // or every re-sort shifts the whole list (Metric: 21dp rows).
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ProcessRowHeight)
            .background(bgColor, RoundedCornerShape(4.dp))
            .hapticClickable { onClick() }
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        } else if (!isAndroidApp) {
            Icon(
                imageVector = Icons.Filled.Android,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = Color(0xFF78909C),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.Memory,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = Color(0xFF999999),
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        // Name (up to 2 lines)
        BasicText(
            text = name,
            style = TextStyle(
                fontSize = 9.sp,
                lineHeight = 10.sp,
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
                color = ProcessTextPrimary,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(6.dp))
        // CPU %
        BasicText(
            text = "%.1f%%".format(cpu),
            style = MonoStyle.copy(
                fontSize = 9.sp,
                color = when {
                    cpu >= 20 -> Color(0xFFF44336)
                    cpu >= 5 -> Color(0xFFFFC107)
                    else -> ProcessTextSecondary
                },
            ),
        )
    }
}

@Composable
fun FloatThreadContent(service: FloatMonitorService) {
    val threads by service.topThreads.collectAsState()
    val fgApp by service.foregroundApp.collectAsState()
    val hasShell by service.hasShellAccess.collectAsState()
    val isLoaded by service.isThreadLoaded.collectAsState()
    val clusters by service.cpuClusters.collectAsState()
    val minimized by service.threadMinimized.collectAsState()
    val locked by service.threadLocked.collectAsState()

    val shape = RoundedCornerShape(if (minimized) 6.dp else 8.dp)

    Box(
        modifier = Modifier
            .then(if (minimized) Modifier else Modifier.width(205.dp))
            .background(BG, shape)
            .padding(
                top = if (minimized) 3.dp else 6.dp,
                bottom = if (minimized) 3.dp else 6.dp,
                start = if (minimized) 6.dp else 6.dp,
                end = 4.dp,
            ),
    ) {
        Column(modifier = if (minimized) Modifier else Modifier.fillMaxWidth()) {
            if (minimized) {
                // 折叠态：[📌 线程监控 ↗]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (locked) {
                        Spacer(modifier = Modifier.size(14.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = null,
                            tint = TextSecondary,
                            modifier = Modifier
                                .size(14.dp)
                                .hapticClickable { service.onThreadLockToggle() },
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText(
                        text = fgApp.ifEmpty { stringResource(R.string.float_thread_title) },
                        style = TextStyle(fontSize = 10.sp, color = TextPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 160.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Filled.UnfoldMore,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onThreadMinimizeToggle() },
                    )
                }
            } else {
                // 展开态 header（drag 由 DraggableFrameLayout 处理）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (locked) {
                        Spacer(modifier = Modifier.size(14.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = null,
                            tint = TextSecondary,
                            modifier = Modifier
                                .size(14.dp)
                                .hapticClickable { service.onThreadLockToggle() },
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText(
                        text = fgApp.ifEmpty { stringResource(R.string.float_thread_title) },
                        style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = TextPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Filled.UnfoldLess,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onThreadMinimizeToggle() }
                            .padding(1.dp),
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier
                            .size(14.dp)
                            .hapticClickable { service.onThreadClose() }
                            .padding(1.dp),
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                // 表头
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText("CPU%", style = MonoStyle.copy(fontSize = 7.sp, color = TextSecondary), modifier = Modifier.width(28.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText("CPUS", style = MonoStyle.copy(fontSize = 7.sp, color = TextSecondary), modifier = Modifier.width(44.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText("TID", style = MonoStyle.copy(fontSize = 7.sp, color = TextSecondary), modifier = Modifier.width(28.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    BasicText(
                        "NAME",
                        style = MonoStyle.copy(fontSize = 7.sp, color = TextSecondary),
                        modifier = Modifier.weight(1f),
                    )
                }

                if (!hasShell) {
                    BasicText(stringResource(R.string.float_need_shell), style = TextStyle(fontSize = 9.sp, color = Color(0xFFFFC107)))
                } else if (!isLoaded) {
                    BasicText(stringResource(R.string.float_loading), style = TextStyle(fontSize = 9.sp, color = TextSecondary))
                } else {
                    val clusterCoreIndices = remember(clusters) { clusters.map { it.coreIndices } }
                    val allCoreIndices = remember(clusterCoreIndices) {
                        clusterCoreIndices.flatten().toSet()
                    }
                    val listState = rememberTopPinnedListState(fgApp)
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(160.dp),
                        state = listState,
                    ) {
                        items(threads, key = { it.tid }) { thread ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(ThreadRowHeight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    text = "%4.1f".format(thread.cpuLoadPercent),
                                    style = MonoStyle.copy(fontSize = 8.sp, color = TextPrimary),
                                    modifier = Modifier.width(28.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Box(
                                    modifier = Modifier.width(44.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    FloatCpuBadge(
                                        affinityList = thread.affinityList,
                                        processor = thread.processor,
                                        clusterCoreIndices = clusterCoreIndices,
                                        allCoreIndices = allCoreIndices,
                                    )
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                                BasicText(
                                    text = thread.tid.toString(),
                                    style = MonoStyle.copy(fontSize = 8.sp, color = TextSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.width(28.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                BasicText(
                                    text = thread.name.ifEmpty { "tid:${thread.tid}" },
                                    style = TextStyle(fontSize = 8.sp, color = TextPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatCpuBadge(
    affinityList: String,
    processor: Int,
    clusterCoreIndices: List<List<Int>>,
    allCoreIndices: Set<Int>,
) {
    val classification = remember(affinityList, clusterCoreIndices, allCoreIndices) {
        classifyAffinity(affinityList, clusterCoreIndices, allCoreIndices)
    }
    when (classification.kind) {
        AffinityKind.Custom -> {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color(0x44AB47BC))
                    .padding(horizontal = 3.dp, vertical = 1.dp),
            ) {
                BasicText(
                    text = classification.maskText,
                    style = MonoStyle.copy(fontSize = 7.sp, color = TextPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        AffinityKind.Cluster,
        AffinityKind.Unconstrained,
        AffinityKind.Unknown -> {
            if (processor >= 0) {
                val clusterIdx = findProcessorClusterIdx(processor, clusterCoreIndices)
                FloatClusterProcBadge(
                    clusterIdx = clusterIdx,
                    processor = processor,
                    clusterCount = clusterCoreIndices.size,
                )
            }
        }
    }
}

@Composable
private fun FloatClusterProcBadge(clusterIdx: Int, processor: Int, clusterCount: Int) {
    val cColor = floatClusterAccentColor(clusterIdx, clusterCount)
    val neutralBg = if (isSystemInDarkTheme()) Color(0x33FFFFFF) else Color(0x22000000)
    Row(
        modifier = Modifier.clip(RoundedCornerShape(3.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .background(cColor.copy(alpha = 0.30f))
                .padding(horizontal = 3.dp, vertical = 1.dp),
        ) {
            BasicText(
                text = if (clusterIdx >= 0) "C$clusterIdx" else "?",
                style = MonoStyle.copy(fontSize = 7.sp, color = cColor),
            )
        }
        Box(
            modifier = Modifier
                .background(neutralBg)
                .padding(horizontal = 3.dp, vertical = 1.dp),
        ) {
            BasicText(
                text = processor.toString(),
                style = MonoStyle.copy(fontSize = 7.sp, color = TextPrimary),
            )
        }
    }
}

/** Mini-monitor bar colour: little green → (blue) → mid orange → prime red. */
private fun clusterBarColor(clusterIdx: Int, clusterCount: Int): Color = when {
    clusterCount <= 1 || clusterIdx < 0 -> CpuColor
    clusterIdx == 0 -> Color(0xFF66BB6A)
    clusterIdx == clusterCount - 1 -> Color(0xFFEF5350)
    clusterCount == 3 -> Color(0xFFFFA726)
    (clusterCount - 1 - clusterIdx) % 2 == 1 -> Color(0xFFFFA726)
    else -> Color(0xFF42A5F5)
}

private fun floatClusterAccentColor(clusterIdx: Int, clusterCount: Int): Color = when {
    clusterCount <= 1 || clusterIdx < 0 -> Color(0xFF66BB6A)
    clusterIdx == 0 -> Color(0xFF66BB6A)
    clusterIdx == clusterCount - 1 -> Color(0xFFEF5350)
    else -> Color(0xFFFFA726)
}

// ---- Control Panel ----

@Composable
fun FloatControlPanelBackdropContent() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(),
    )
}

@Composable
fun FloatControlPanelContent(service: FloatMonitorService) {
    val activeIds by service.activeMonitorIds.collectAsState()
    val miniShowCpuFreq by service.miniShowCpuFreq.collectAsState()
    val miniShowGpuFreq by service.miniShowGpuFreq.collectAsState()
    val tempExtended by service.tempShowExtended.collectAsState()
    val miniShowNetSpeed by service.miniShowNetSpeed.collectAsState()
    val miniNetSpeedMode by service.miniNetSpeedMode.collectAsState()

    val miniActive = FloatMonitorService.TYPE_MINI in activeIds
    val context = LocalContext.current
    val needMiniMsg = stringResource(R.string.float_need_mini_first)

    data class Btn(
        val icon: ImageVector,
        val name: String,
        val active: Boolean,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    )
    val miniGuardedClick: (() -> Unit) -> () -> Unit = { original ->
        {
            if (miniActive) original() else Toast.makeText(context, needMiniMsg, Toast.LENGTH_SHORT).show()
        }
    }
    val buttons = listOf(
        Btn(Icons.Filled.Speed,       stringResource(R.string.float_btn_load),   FloatMonitorService.TYPE_LOAD        in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_LOAD) },
        Btn(Icons.Filled.Widgets,     stringResource(R.string.float_btn_mini),   FloatMonitorService.TYPE_MINI        in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_MINI) },
        Btn(Icons.Filled.SportsEsports,"FPS",  FloatMonitorService.TYPE_FPS         in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_FPS) },
        Btn(Icons.Filled.Thermostat,  stringResource(R.string.float_btn_temp),   FloatMonitorService.TYPE_TEMPERATURE in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_TEMPERATURE) },
        Btn(Icons.Filled.Apps,        stringResource(R.string.float_btn_process),   FloatMonitorService.TYPE_PROCESS     in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_PROCESS) },
        Btn(Icons.Filled.Android, stringResource(R.string.float_btn_thread),   FloatMonitorService.TYPE_THREAD      in activeIds) { service.toggleMonitorFromPanel(FloatMonitorService.TYPE_THREAD) },
        Btn(Icons.Filled.Memory,      stringResource(R.string.float_btn_cpu_freq), miniShowCpuFreq && miniActive, enabled = miniActive, onClick = miniGuardedClick { service.onMiniCpuFreqToggle() }),
        Btn(Icons.Filled.Speed,       stringResource(R.string.float_btn_gpu_freq), miniShowGpuFreq && miniActive, enabled = miniActive, onClick = miniGuardedClick { service.onMiniGpuFreqToggle() }),
        Btn(Icons.Filled.UnfoldMore, stringResource(R.string.float_btn_ext_temp), tempExtended && miniActive, enabled = miniActive, onClick = miniGuardedClick { service.onTempExtendedToggle() }),
        Btn(Icons.Filled.SwapVert,   stringResource(R.string.float_btn_net_speed), miniShowNetSpeed && miniActive, enabled = miniActive, onClick = miniGuardedClick { service.onMiniNetSpeedToggle() }),
        Btn(Icons.AutoMirrored.Filled.CompareArrows, stringResource(R.string.float_btn_net_split), miniNetSpeedMode == 1 && miniActive, enabled = miniActive, onClick = miniGuardedClick { service.onMiniNetSpeedModeToggle() }),
    )

    val panelBg = if (isSystemInDarkTheme()) Color(0xFF222222) else Color(0xFFFFFFFF)
    val panelText = if (isSystemInDarkTheme()) Color(0xFFEEEEEE) else Color(0xFF1A1A1A)

    Box(
        modifier = Modifier
            .width(240.dp)
            .background(panelBg, RoundedCornerShape(12.dp))
            .padding(12.dp),
    ) {
        Column {
            // 标题 + 关闭
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    text = "OpenMonitor",
                    style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = panelText),
                )
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                    tint = panelText,
                    modifier = Modifier
                        .size(16.dp)
                        .hapticClickable { service.dismissControlPanel() },
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            // 方形按钮网格（4 列）
            val cols = 4
            buttons.chunked(cols).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    row.forEach { btn ->
                        PanelToggleButton(
                            icon = btn.icon,
                            name = btn.name,
                            isActive = btn.active,
                            isEnabled = btn.enabled,
                            onClick = btn.onClick,
                            modifier = Modifier.weight(1f).aspectRatio(1f),
                        )
                    }
                    repeat(cols - row.size) {
                        Spacer(modifier = Modifier.weight(1f).aspectRatio(1f))
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun PanelToggleButton(
    icon: ImageVector,
    name: String,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isEnabled: Boolean = true,
) {
    val inactiveBg = if (isSystemInDarkTheme()) Color(0xFF333333) else Color(0xFFE0E0E0)
    val inactiveContent = if (isSystemInDarkTheme()) Color(0xFFAAAAAA) else Color(0xFF888888)
    val disabledBg = if (isSystemInDarkTheme()) Color(0xFF2A2A2A) else Color(0xFFEFEFEF)
    val disabledContent = if (isSystemInDarkTheme()) Color(0xFF555555) else Color(0xFFBBBBBB)
    val bg = when {
        !isEnabled -> disabledBg
        isActive -> Color(0xFF42A5F5)
        else -> inactiveBg
    }
    val contentColor = when {
        !isEnabled -> disabledContent
        isActive -> Color.White
        else -> inactiveContent
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .hapticClickable { onClick() }
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = icon,
                contentDescription = name,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.height(2.dp))
            BasicText(
                text = name,
                style = TextStyle(
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Medium,
                    color = contentColor,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
            )
        }
    }
}

private fun fpsColor(fps: Double): Color = when {
    fps >= 120.0 -> Color(0xFF00E676) // bright green
    fps >= 90.0 -> Color(0xFF66BB6A)  // green
    fps >= 60.0 -> Color(0xFFFFC107)  // amber
    fps >= 30.0 -> Color(0xFFFF9800)  // orange
    else -> Color(0xFFF44336)          // red
}

private fun tempColor(celsius: Double): Color = when {
    celsius < 45.0 -> Color(0xFF4CAF50)
    celsius < 60.0 -> Color(0xFFFFC107)
    else -> Color(0xFFF44336)
}

@Composable
fun FloatPinCompanionContent(isProcess: Boolean, minimized: Boolean) {
    val topPad = if (minimized) 3.dp else 6.dp
    val startPad = if (minimized) 6.dp else if (isProcess) 8.dp else 6.dp
    Box(
        modifier = Modifier.padding(
            top = topPad,
            start = startPad,
            end = 6.dp,
            bottom = 6.dp,
        ),
        contentAlignment = Alignment.TopStart,
    ) {
        Icon(
            imageVector = Icons.Filled.PushPin,
            contentDescription = null,
            tint = if (isProcess) ProcessTextPrimary else TextPrimary,
            modifier = Modifier.size(14.dp),
        )
    }
}

