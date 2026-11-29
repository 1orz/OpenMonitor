package com.cloudorz.openmonitor.feature.fps

import android.graphics.RectF
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.NetworkCell
import androidx.compose.material.icons.filled.SettingsInputAntenna
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.data.timeline.SessionTimelineAxis
import com.cloudorz.openmonitor.core.model.fps.FpsFrameRecord
import com.cloudorz.openmonitor.core.model.fps.SessionEventCategory
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import com.cloudorz.openmonitor.core.ui.R
import com.patrykandpatrick.vico.compose.cartesian.CartesianDrawingContext
import com.patrykandpatrick.vico.compose.cartesian.decoration.Decoration
import com.patrykandpatrick.vico.compose.common.ProvideVicoTheme
import com.patrykandpatrick.vico.compose.m3.common.rememberM3VicoTheme
import java.util.Locale
import kotlin.math.abs

// ---- Session timeline: chart markers + event list ----

/**
 * One session-timeline event placed on the FPS charts' x axis. [x] is the
 * fractional frame-record index (see [SessionTimelineAxis.toChartX]) — the
 * same axis every [VicoLineChart] series uses — so markers line up with the
 * frames recorded at that instant.
 */
@Immutable
internal data class TimelineChartMarker(
    val x: Double,
    val color: Color,
    /** Pre-formatted tooltip line: offset, category, label. */
    val text: String,
)

/**
 * Markers for the charts below. Provided by the session detail / fullscreen
 * screens; empty elsewhere (e.g. the thread-usage chart, whose records are
 * not the session's frame records) so [VicoLineChart] draws nothing extra.
 */
internal val LocalSessionTimelineMarkers = staticCompositionLocalOf<List<TimelineChartMarker>> { emptyList() }

private val CellularEventColor = Color(0xFFEF5350)
private val CellChangeEventColor = Color(0xFF29B6F6)
private val RatChangeEventColor = Color(0xFF7E57C2)
private val ThermalEventColor = Color(0xFFFF7043)
private val ChargerEventColor = Color(0xFF66BB6A)
private val RefreshRateEventColor = Color(0xFFFFB300)

internal fun sessionEventColor(category: SessionEventCategory): Color = when (category) {
    SessionEventCategory.CELLULAR -> CellularEventColor
    SessionEventCategory.CELL_CHANGE -> CellChangeEventColor
    SessionEventCategory.RAT_CHANGE -> RatChangeEventColor
    SessionEventCategory.THERMAL -> ThermalEventColor
    SessionEventCategory.CHARGER -> ChargerEventColor
    SessionEventCategory.REFRESH_RATE -> RefreshRateEventColor
}

internal fun sessionEventIcon(category: SessionEventCategory): ImageVector = when (category) {
    SessionEventCategory.CELLULAR -> Icons.Default.SettingsInputAntenna
    SessionEventCategory.CELL_CHANGE -> Icons.Default.CellTower
    SessionEventCategory.RAT_CHANGE -> Icons.Default.NetworkCell
    SessionEventCategory.THERMAL -> Icons.Default.Thermostat
    SessionEventCategory.CHARGER -> Icons.Default.BatteryChargingFull
    SessionEventCategory.REFRESH_RATE -> Icons.Default.Speed
}

/** Localised name for every category, resolved once per composition. */
@Composable
private fun rememberCategoryLabels(): Map<SessionEventCategory, String> {
    val cellular = stringResource(R.string.fps_event_cat_cellular)
    val cellChange = stringResource(R.string.fps_event_cat_cell_change)
    val ratChange = stringResource(R.string.fps_event_cat_rat_change)
    val thermal = stringResource(R.string.fps_event_cat_thermal)
    val charger = stringResource(R.string.fps_event_cat_charger)
    val refreshRate = stringResource(R.string.fps_event_cat_refresh_rate)
    return remember(cellular, cellChange, ratChange, thermal, charger, refreshRate) {
        mapOf(
            SessionEventCategory.CELLULAR to cellular,
            SessionEventCategory.CELL_CHANGE to cellChange,
            SessionEventCategory.RAT_CHANGE to ratChange,
            SessionEventCategory.THERMAL to thermal,
            SessionEventCategory.CHARGER to charger,
            SessionEventCategory.REFRESH_RATE to refreshRate,
        )
    }
}

/** Offset from the session start: `12.3s`, `4m05s`, `1:02:03`. */
internal fun formatEventOffset(offsetMs: Long): String {
    val ms = offsetMs.coerceAtLeast(0L)
    val sec = ms / 1000
    return when {
        sec >= 3600 -> String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)
        sec >= 60 -> String.format(Locale.ROOT, "%dm%02ds", sec / 60, sec % 60)
        else -> String.format(Locale.ROOT, "%.1fs", ms / 1000.0)
    }
}

/** Session start used for event offsets: the first frame, like the charts' time axis. */
private fun sessionStartMs(records: List<FpsFrameRecord>, events: List<SessionTimelineEvent>): Long =
    records.firstOrNull()?.timestamp ?: events.firstOrNull()?.timestamp ?: 0L

@Composable
internal fun rememberTimelineChartMarkers(
    records: List<FpsFrameRecord>,
    events: List<SessionTimelineEvent>,
): List<TimelineChartMarker> {
    val labels = rememberCategoryLabels()
    return remember(records, events, labels) {
        if (records.isEmpty() || events.isEmpty()) return@remember emptyList()
        val timestamps = records.map { it.timestamp }
        val start = sessionStartMs(records, events)
        events.mapNotNull { e ->
            val x = SessionTimelineAxis.toChartX(timestamps, e.timestamp) ?: return@mapNotNull null
            TimelineChartMarker(
                x = x,
                color = sessionEventColor(e.category),
                text = "${formatEventOffset(e.timestamp - start)}  ${labels[e.category].orEmpty()}: ${e.label}",
            )
        }
    }
}

/**
 * [ProvideVicoTheme] (M3) plus [LocalSessionTimelineMarkers] for the charts
 * in [content].
 */
@Composable
internal fun ProvideVicoThemeWithTimeline(
    markers: List<TimelineChartMarker>,
    content: @Composable () -> Unit,
) {
    ProvideVicoTheme(rememberM3VicoTheme()) {
        CompositionLocalProvider(LocalSessionTimelineMarkers provides markers, content = content)
    }
}

/** Vico decoration for [markers], or null when there's nothing to draw. */
@Composable
internal fun rememberTimelineMarkerDecoration(markers: List<TimelineChartMarker>): Decoration? {
    val density = LocalDensity.current
    val tooltipBackground = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
    val tooltipText = MaterialTheme.colorScheme.onSurface
    return remember(markers, density, tooltipBackground, tooltipText) {
        if (markers.isEmpty()) {
            null
        } else {
            with(density) {
                TimelineMarkerDecoration(
                    markers = markers,
                    strokeWidthPx = 1.dp.toPx(),
                    dotRadiusPx = 3.dp.toPx(),
                    dashPx = 4.dp.toPx(),
                    tooltipTextSizePx = 10.sp.toPx(),
                    tooltipPaddingPx = 6.dp.toPx(),
                    tooltipBackground = tooltipBackground,
                    tooltipTextColor = tooltipText,
                )
            }
        }
    }
}

/**
 * Draws a dashed vertical line plus a category-coloured dot per marker over
 * the chart layers. When Vico's tap marker is showing (`markerX`), events
 * within half a sample of it are listed in a tooltip at the bottom of the
 * plot — the default marker label already occupies the top.
 */
internal class TimelineMarkerDecoration(
    private val markers: List<TimelineChartMarker>,
    strokeWidthPx: Float,
    private val dotRadiusPx: Float,
    dashPx: Float,
    tooltipTextSizePx: Float,
    private val tooltipPaddingPx: Float,
    tooltipBackground: Color,
    tooltipTextColor: Color,
) : Decoration {

    private val linePaint = Paint().apply {
        style = PaintingStyle.Stroke
        strokeWidth = strokeWidthPx
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, dashPx * 0.75f))
    }
    private val dotPaint = Paint()
    private val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = tooltipTextSizePx
        color = tooltipTextColor.toArgb()
    }
    private val backgroundPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = tooltipBackground.toArgb()
    }
    private val swatchPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val tooltipRect = RectF()

    override fun drawOverLayers(context: CartesianDrawingContext) {
        val bounds = context.layerBounds
        if (context.ranges.xStep <= 0.0 || bounds.width <= 0f) return
        val canvas = context.canvas
        val dotY = bounds.top + dotRadiusPx
        for (marker in markers) {
            val px = xToPx(context, marker.x)
            if (px < bounds.left - 1f || px > bounds.right + 1f) continue
            linePaint.color = marker.color.copy(alpha = 0.75f)
            canvas.drawLine(Offset(px, dotY + dotRadiusPx), Offset(px, bounds.bottom), linePaint)
            dotPaint.color = marker.color
            canvas.drawCircle(Offset(px, dotY), dotRadiusPx, dotPaint)
        }

        val selectedX = context.markerX ?: return
        val hits = markers.filter { abs(it.x - selectedX) <= 0.5 }
        if (hits.isEmpty()) return
        drawTooltip(context, hits, xToPx(context, selectedX))
    }

    private fun drawTooltip(context: CartesianDrawingContext, hits: List<TimelineChartMarker>, anchorX: Float) {
        val bounds = context.layerBounds
        val shown = hits.take(MAX_TOOLTIP_LINES)
        val lines = shown.map { it.text }.toMutableList()
        if (hits.size > shown.size) lines += "+${hits.size - shown.size}"

        val pad = tooltipPaddingPx
        val swatch = textPaint.textSize * 0.6f
        val maxTextWidth = (bounds.width - pad * 3 - swatch).coerceAtLeast(0f)
        val fitted = lines.map { ellipsize(it, maxTextWidth) }
        val textWidth = fitted.maxOf { textPaint.measureText(it) }
        val lineHeight = textPaint.fontSpacing
        val width = textWidth + swatch + pad * 3
        val height = lineHeight * fitted.size + pad * 2

        val left = (anchorX - width / 2f).coerceIn(bounds.left, (bounds.right - width).coerceAtLeast(bounds.left))
        val bottom = bounds.bottom - pad
        tooltipRect.set(left, bottom - height, left + width, bottom)

        val native = context.canvas.nativeCanvas
        native.drawRoundRect(tooltipRect, pad, pad, backgroundPaint)
        fitted.forEachIndexed { i, text ->
            val baseline = tooltipRect.top + pad + lineHeight * i - textPaint.ascent()
            val color = shown.getOrNull(i)?.color
            if (color != null) {
                swatchPaint.color = color.toArgb()
                native.drawCircle(left + pad + swatch / 2f, baseline - swatch * 0.6f, swatch / 2f, swatchPaint)
            }
            native.drawText(text, left + pad * 2 + swatch, baseline, textPaint)
        }
    }

    private fun ellipsize(text: String, maxWidth: Float): String {
        if (textPaint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 0 && textPaint.measureText(text, 0, end) + textPaint.measureText(ELLIPSIS) > maxWidth) end--
        return text.substring(0, end) + ELLIPSIS
    }

    /** Same x → pixel mapping Vico uses for line points (see getVisibleXRange). */
    private fun xToPx(context: CartesianDrawingContext, x: Double): Float {
        val ranges = context.ranges
        val dims = context.layerDimensions
        val offset = dims.startPadding +
            ((x - ranges.minX) / ranges.xStep).toFloat() * dims.xSpacing -
            context.scroll
        return if (context.isLtr) context.layerBounds.left + offset else context.layerBounds.right - offset
    }

    private companion object {
        const val MAX_TOOLTIP_LINES = 3
        const val ELLIPSIS = "…"
    }
}

/** How many rows the event list shows before "Show all". */
private const val COLLAPSED_EVENT_ROWS = 12

/**
 * Card listing the session's timeline events below the charts, with the
 * same category colours / icons as the chart markers.
 */
@Composable
internal fun SessionTimelineCard(
    records: List<FpsFrameRecord>,
    events: List<SessionTimelineEvent>,
) {
    if (events.isEmpty()) return
    val labels = rememberCategoryLabels()
    val start = sessionStartMs(records, events)
    var expanded by remember { mutableStateOf(false) }
    val categories = remember(events) { events.map { it.category }.distinct().sortedBy { it.ordinal } }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Timeline,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.fps_section_session_events),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    stringResource(R.string.fps_session_events_count, events.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.fps_session_events_hint),
                fontSize = 10.sp,
                lineHeight = 13.sp,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(8.dp))
            // Legend: one chip per category present in this session.
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                categories.forEach { category ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(sessionEventColor(category)),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(labels[category].orEmpty(), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            val shown = if (expanded) events else events.take(COLLAPSED_EVENT_ROWS)
            shown.forEach { event ->
                SessionEventRow(event, labels[event.category].orEmpty(), event.timestamp - start)
            }
            if (events.size > COLLAPSED_EVENT_ROWS) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(
                        if (expanded) {
                            stringResource(R.string.fps_session_events_show_less)
                        } else {
                            stringResource(R.string.fps_session_events_show_all, events.size)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionEventRow(event: SessionTimelineEvent, categoryLabel: String, offsetMs: Long) {
    val color = sessionEventColor(event.category)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            sessionEventIcon(event.category),
            contentDescription = categoryLabel,
            modifier = Modifier.size(16.dp),
            tint = color,
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatEventOffset(offsetMs),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.outline,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    categoryLabel,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = color,
                )
            }
            Text(
                event.label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (event.detail.isNotEmpty()) {
                Text(
                    event.detail,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}
