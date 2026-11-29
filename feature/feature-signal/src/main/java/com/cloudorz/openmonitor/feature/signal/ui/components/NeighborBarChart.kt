package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * One bar's worth of input. `value` is signed (e.g. RSRP in dBm,
 * negative). `label` shows below the bar (typically PCI). `topText`
 * shows above the bar (typically the value formatted with units).
 */
data class BarData(
    val value: Float,
    val topText: String,
    val label: String,
    val isServing: Boolean,
)

// Fixed slot width regardless of how many bars there are. Dense layout — 1 bar starts at the left and stays narrow; many bars extend
// past the viewport and the user pans horizontally. No stretch-to-fit.
private val SlotWidth: Dp = 40.dp
private val LeftGutter: Dp = 30.dp
private const val BarWidthRatio: Float = 0.65f

/**
 * Bar chart for serving + neighbor cells. Bars are coloured by *signal
 * quality* — bucketed against [leftLevels] into deep-red (poor) / orange
 * (fair) / amber (good) / teal-green (excellent) — rather than by
 * serving-vs-neighbor role. The serving bar keeps a thin outline so it stays
 * identifiable, and the chart draws directly on the tab surface (no opaque
 * backdrop) so it reads cleanly in light and dark themes.
 *
 * Layout policy: every bar is a fixed [SlotWidth] (40 dp) wide, always
 * laid out flush left starting after [LeftGutter]. One bar -> one narrow
 * column on the left (NOT stretched). Many bars -> the chart extends past
 * the viewport and the user pans horizontally. No stretch-to-fit, no
 * centering — the layout stays identical regardless of bar count.
 *
 * Left-edge level lines (default -110/-90/-70 dBm) give scale; tap a bar
 * to invoke [onBarClick] with the index. Selected bar gets a bold outline.
 */
@Composable
fun NeighborBarChart(
    bars: List<BarData>,
    modifier: Modifier = Modifier,
    height: Dp = 150.dp,
    minY: Float = -140f,
    maxY: Float = -50f,
    leftLevels: FloatArray = floatArrayOf(-110f, -90f, -70f),
    selectedIndex: Int = -1,
    onBarClick: (Int) -> Unit = {},
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth().height(height)) {
        val containerWidth = maxWidth
        val barsWidth = LeftGutter + SlotWidth * bars.size.coerceAtLeast(1)
        // Fill at least the container width so the grid lines span the visible
        // area even with one bar; expand past it when bars overflow.
        val canvasWidth = if (barsWidth > containerWidth) barsWidth else containerWidth
        val needScroll = barsWidth > containerWidth
        val outerModifier = if (needScroll) {
            Modifier.horizontalScroll(rememberScrollState())
        } else {
            Modifier
        }
        Box(modifier = outerModifier) {
            BarChartCanvas(
                bars = bars,
                width = canvasWidth,
                height = height,
                minY = minY,
                maxY = maxY,
                leftLevels = leftLevels,
                selectedIndex = selectedIndex,
                onBarClick = onBarClick,
            )
        }
    }
}

@Composable
private fun BarChartCanvas(
    bars: List<BarData>,
    width: Dp,
    height: Dp,
    minY: Float,
    maxY: Float,
    leftLevels: FloatArray,
    selectedIndex: Int,
    onBarClick: (Int) -> Unit,
) {
    val textMeasurer = rememberTextMeasurer()
    // Theme-aware chrome — the chart draws straight on the tab surface (no
    // opaque backdrop), so grid + labels must track the M3 color scheme to
    // stay legible in both light and dark.
    val gridColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f)
    val labelColor = MaterialTheme.colorScheme.onSurface
    val axisLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val servingOutline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.40f)
    val selectedOutline = MaterialTheme.colorScheme.onSurface

    val density = LocalDensity.current
    val slotPx = with(density) { SlotWidth.toPx() }
    val leftGutterPx = with(density) { LeftGutter.toPx() }

    Canvas(
        modifier = Modifier
            .width(width)
            .height(height)
            .pointerInput(bars, slotPx, leftGutterPx) {
                detectTapGestures(onTap = { offset ->
                    val index = barIndexAt(offset.x, leftGutterPx, slotPx, bars.size)
                    if (index >= 0) onBarClick(index)
                })
            },
    ) {
        if (bars.isEmpty()) return@Canvas

        val labelGutter = 22.dp.toPx()
        val topGutter = 18.dp.toPx()
        val plotTop = topGutter
        val plotBottom = size.height - labelGutter
        val plotHeight = plotBottom - plotTop
        val range = (maxY - minY).coerceAtLeast(1f)

        // Horizontal level lines + left-axis labels
        leftLevels.forEach { level ->
            val y = plotTop + (1f - (level - minY) / range) * plotHeight
            if (y in plotTop..plotBottom) {
                drawLine(
                    color = gridColor,
                    start = Offset(leftGutterPx, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                )
                drawAxisLabel(
                    measurer = textMeasurer,
                    text = level.toInt().toString(),
                    color = axisLabelColor,
                    x = 4.dp.toPx(),
                    centerY = y,
                )
            }
        }

        val barWidth = slotPx * BarWidthRatio
        bars.forEachIndexed { index, bar ->
            val color = barColorForQuality(bar.value, leftLevels)
            val slotLeft = leftGutterPx + slotPx * index
            val barLeft = slotLeft + (slotPx - barWidth) / 2f
            val clampedValue = bar.value.coerceIn(minY, maxY)
            val barTop = plotTop + (1f - (clampedValue - minY) / range) * plotHeight
            val barSize = Size(barWidth, plotBottom - barTop)
            drawRect(
                color = color,
                topLeft = Offset(barLeft, barTop),
                size = barSize,
            )
            // Serving bar keeps a thin outline so it's identifiable even when
            // its quality colour coincides with a neighbour's; the selected bar
            // gets a bolder one. Selection wins when a bar is both.
            if (bar.isServing && index != selectedIndex) {
                drawRect(
                    color = servingOutline,
                    topLeft = Offset(barLeft, barTop),
                    size = barSize,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx()),
                )
            }
            if (index == selectedIndex) {
                drawRect(
                    color = selectedOutline,
                    topLeft = Offset(barLeft, barTop),
                    size = barSize,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx()),
                )
            }

            val centerX = slotLeft + slotPx / 2f
            drawCenteredLabel(
                measurer = textMeasurer,
                text = bar.topText,
                centerX = centerX,
                topY = (barTop - 14.dp.toPx()).coerceAtLeast(2f),
                color = labelColor,
                fontSize = 9,
                bold = bar.isServing,
            )
            drawCenteredLabel(
                measurer = textMeasurer,
                text = bar.label,
                centerX = centerX,
                topY = plotBottom + 4.dp.toPx(),
                color = labelColor,
                fontSize = 9,
                bold = bar.isServing,
            )
        }
    }
}

// Signal-quality palette — vivid and legible on both light and dark surfaces.
private val QualityPoor = Color(0xFFC62828) // deep red
private val QualityFair = Color(0xFFEF6C00) // orange
private val QualityGood = Color(0xFFF9A825) // amber / yellow
private val QualityExcellent = Color(0xFF00897B) // teal-green (青绿)

/**
 * Colour a bar by signal quality. Every metric we chart is "higher is better"
 * with [levels] passed in ascending order, so the bucket is simply how many
 * thresholds the value clears: 0 → poor, 1 → fair, 2 → good, 3+ → excellent.
 */
private fun barColorForQuality(value: Float, levels: FloatArray): Color =
    when (levels.count { value >= it }) {
        0 -> QualityPoor
        1 -> QualityFair
        2 -> QualityGood
        else -> QualityExcellent
    }

private fun barIndexAt(x: Float, leftGutterPx: Float, slotPx: Float, barCount: Int): Int {
    if (barCount <= 0 || slotPx <= 0f) return -1
    if (x < leftGutterPx) return -1
    val end = leftGutterPx + slotPx * barCount
    if (x > end) return -1
    return ((x - leftGutterPx) / slotPx).toInt().coerceIn(0, barCount - 1)
}

private fun DrawScope.drawAxisLabel(
    measurer: TextMeasurer,
    text: String,
    color: Color,
    x: Float,
    centerY: Float,
) {
    val layout = measurer.measure(
        text = text,
        style = TextStyle(color = color, fontSize = 9.sp),
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(x, centerY - layout.size.height / 2f),
    )
}

private fun DrawScope.drawCenteredLabel(
    measurer: TextMeasurer,
    text: String,
    centerX: Float,
    topY: Float,
    color: Color,
    fontSize: Int,
    bold: Boolean,
) {
    val layout = measurer.measure(
        text = text,
        style = TextStyle(
            color = color,
            fontSize = fontSize.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        ),
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(centerX - layout.size.width / 2f, topY),
    )
}
