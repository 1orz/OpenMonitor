package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.feature.signal.ui.state.TimedValue
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.CartesianDrawingContext
import com.patrykandpatrick.vico.compose.cartesian.CartesianMeasuringContext
import com.patrykandpatrick.vico.compose.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.compose.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianLayerRangeProvider
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.compose.cartesian.data.lineModel
import com.patrykandpatrick.vico.compose.cartesian.layer.CartesianLayerDimensions
import com.patrykandpatrick.vico.compose.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.common.Fill
import com.patrykandpatrick.vico.compose.common.component.rememberLineComponent
import com.patrykandpatrick.vico.compose.common.component.rememberShapeComponent
import com.patrykandpatrick.vico.compose.common.component.rememberTextComponent
import com.patrykandpatrick.vico.compose.common.vicoTheme
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Rolling 30-second trend, single series at a time, switched by the
 * [MonitorSectionHeader] trailing slot. The data layer keeps separate
 * ringbuffers for RSRP / SINR / AppDl / AppUl; the parent picks one and
 * passes it down here as [series].
 *
 * Behaviour:
 * - **Fixed X axis** at `[-WINDOW_SECONDS, 0]`. The latest sample sits at
 *   `x = 0`, older samples have negative x. As time passes, all sample
 *   x-values shift left and points slide off the left edge naturally —
 *   we re-emit the model on every series update with shifted x's
 *   instead of scrolling the viewport.
 * - **No transition animation** — `animationSpec = null,
 *   initialAnimationSpec = null`
 *   on the chart host means new points appear instantly at their final
 *   (x, y) instead of growing from the baseline.
 * - **Area fill below the line** — `splitY` returns `yMin` so the gradient
 *   fills the band between the line and the chart bottom (correct for
 *   negative dBm values where 0 lives above the line).
 * - **No scroll / no zoom** — disabled, the chart is a window onto a
 *   continuously updating fixed range.
 */
@Composable
fun SignalTrendChart(
    series: List<TimedValue>,
    modifier: Modifier = Modifier,
    height: Dp = 120.dp,
    yMin: Float? = null,
    yMax: Float? = null,
) {
    val modelProducer = remember { CartesianChartModelProducer() }
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)

    LaunchedEffect(series) {
        if (series.isEmpty()) return@LaunchedEffect
        val latestMs = series.last().timestampMs
        val xs = series.map { (it.timestampMs - latestMs) / 1000.0 }
        val ys = series.map { it.value.toDouble() }
        modelProducer.runTransaction { lineModel { series(xs, ys) } }
    }

    val axisLabel = rememberTextComponent(
        style = TextStyle(
            color = vicoTheme.textColor,
            fontSize = 9.sp,
            fontWeight = FontWeight.Normal,
        ),
    )

    // Bottom axis labels: pure seconds (no "前/ago" suffix). The x value
    // is in [-WINDOW_SECONDS, 0]; we display its absolute magnitude so the
    // axis reads 30s … 20s … 10s … 0s left-to-right. CartesianValueFormatter
    // forbids blank returns, hence "0s" rather than "".
    val bottomFormatter = CartesianValueFormatter { _, x, _ ->
        val secs = abs(x).toInt()
        "${secs}s"
    }

    // Mbps values for App DL/UL are typically <100 with small fractions;
    // one decimal place. RSRP / SINR are integer dB where toInt() is fine.
    val startFormatter = CartesianValueFormatter { _, value, _ ->
        when {
            value.isNaN() -> "—"
            kotlin.math.abs(value) < 100 && value % 1.0 != 0.0 -> "%.1f".format(value)
            else -> value.toInt().toString()
        }
    }

    Column(modifier = modifier.fillMaxWidth().padding(top = 4.dp)) {
        if (series.isEmpty()) {
            Column(modifier = Modifier.fillMaxWidth().height(height)) {}
            return@Column
        }
        // Fixed X range pins the axis layout. Y range comes from the metric
        // itself (yMin/yMax passed by LteTab/NrTab); without explicit Y the
        // auto provider would clip RSRP below -100 dBm.
        val rangeProvider = remember(yMin, yMax) {
            CartesianLayerRangeProvider.fixed(
                minX = -WINDOW_SECONDS,
                maxX = 0.0,
                minY = yMin?.toDouble(),
                maxY = yMax?.toDouble(),
            )
        }

        // Area fill goes from the line DOWN to splitY. For negative dBm
        // metrics the line sits above the chart bottom (yMin), so making
        // splitY = yMin fills the band beneath the line; the default of 0
        // would fill above the line because 0 > line value.
        val splitY: Double = (yMin ?: -200f).toDouble()

        val pointComponent = rememberShapeComponent(
            fill = Fill(lineColor),
            shape = CircleShape,
        )

        // Scroll disabled — the X axis is fixed and we slide data, not
        // viewport. Without this the user could grab the chart and scroll
        // it into a region with no model data.
        val scrollState = rememberVicoScrollState(scrollEnabled = false)

        CartesianChartHost(
            chart = rememberCartesianChart(
                rememberLineCartesianLayer(
                    LineCartesianLayer.LineProvider.series(
                        LineCartesianLayer.rememberLine(
                            fill = LineCartesianLayer.LineFill.single(Fill(lineColor)),
                            stroke = LineCartesianLayer.LineStroke.Continuous(thickness = 1.dp),
                            areaFill = LineCartesianLayer.AreaFill.single(
                                fill = Fill(
                                    Brush.verticalGradient(
                                        listOf(
                                            lineColor.copy(alpha = 0.32f),
                                            Color.Transparent,
                                        ),
                                    ),
                                ),
                                splitY = { splitY },
                            ),
                            pointProvider = LineCartesianLayer.PointProvider.single(
                                LineCartesianLayer.Point(
                                    component = pointComponent,
                                    size = 3.dp,
                                ),
                            ),
                        ),
                    ),
                    rangeProvider = rangeProvider,
                ),
                startAxis = VerticalAxis.rememberStart(
                    label = axisLabel,
                    valueFormatter = startFormatter,
                    guideline = rememberLineComponent(fill = Fill(gridColor), thickness = 1.dp),
                ),
                bottomAxis = HorizontalAxis.rememberBottom(
                    label = axisLabel,
                    valueFormatter = bottomFormatter,
                    guideline = null,
                    // Labels every 5 seconds; ticks every 1 second. We pin
                    // both lists to integer second positions so density is
                    // independent of the sample rate — the built-in
                    // `aligned(spacing = ...)` placer multiplies by the
                    // data's own xStep, which collapses to ~2.5 s when
                    // samples come in twice per second.
                    itemPlacer = remember {
                        FixedSecondsItemPlacer(
                            labelStep = 5.0,
                            tickStep = 1.0,
                            minX = -WINDOW_SECONDS,
                            maxX = 0.0,
                        )
                    },
                ),
            ),
            modelProducer = modelProducer,
            scrollState = scrollState,
            animationSpec = null,
            // Vico 3.3 replaced `animateIn = false` with a null initial spec.
            initialAnimationSpec = null,
            modifier = Modifier.fillMaxWidth().height(height),
        )
    }
}

/** Visible time window in seconds. The X axis spans `[-WINDOW_SECONDS, 0]`. */
private const val WINDOW_SECONDS: Double = 30.0

/**
 * Custom [HorizontalAxis.ItemPlacer] that pins label and tick positions to
 * explicit second values, decoupling axis density from the data's xStep.
 *
 * Vico's built-in `aligned(spacing = N)` placer multiplies the spacing by
 * `CartesianChartRanges.xStep`, which is derived from the data — so when
 * samples arrive every ~500 ms, `spacing = 5` gives a label every 2.5 s
 * instead of every 5 s. This placer ignores xStep entirely.
 */
private class FixedSecondsItemPlacer(
    private val labelStep: Double,
    private val tickStep: Double,
    private val minX: Double,
    private val maxX: Double,
) : HorizontalAxis.ItemPlacer {

    private val labelValues: List<Double> = stride(labelStep)
    private val tickValues: List<Double> = stride(tickStep)

    private fun stride(step: Double): List<Double> {
        val out = mutableListOf<Double>()
        val start = ceil(minX / step) * step
        var v = start
        while (v <= maxX + 1e-9) {
            out.add(v)
            v += step
        }
        return out
    }

    override fun getLabelValues(
        context: CartesianDrawingContext,
        visibleXRange: ClosedFloatingPointRange<Double>,
        fullXRange: ClosedFloatingPointRange<Double>,
        maxLabelWidth: Float,
    ): List<Double> = labelValues

    override fun getLineValues(
        context: CartesianDrawingContext,
        visibleXRange: ClosedFloatingPointRange<Double>,
        fullXRange: ClosedFloatingPointRange<Double>,
        maxLabelWidth: Float,
    ): List<Double> = tickValues

    override fun getWidthMeasurementLabelValues(
        context: CartesianMeasuringContext,
        layerDimensions: CartesianLayerDimensions,
        fullXRange: ClosedFloatingPointRange<Double>,
    ): List<Double> = labelValues

    override fun getHeightMeasurementLabelValues(
        context: CartesianMeasuringContext,
        layerDimensions: CartesianLayerDimensions,
        fullXRange: ClosedFloatingPointRange<Double>,
        maxLabelWidth: Float,
    ): List<Double> = labelValues

    override fun getStartLayerMargin(
        context: CartesianMeasuringContext,
        layerDimensions: CartesianLayerDimensions,
        tickThickness: Float,
        maxLabelWidth: Float,
    ): Float = tickThickness / 2f

    override fun getEndLayerMargin(
        context: CartesianMeasuringContext,
        layerDimensions: CartesianLayerDimensions,
        tickThickness: Float,
        maxLabelWidth: Float,
    ): Float = tickThickness / 2f
}
