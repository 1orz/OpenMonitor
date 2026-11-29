package com.cloudorz.openmonitor.feature.signal.ui.tabs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.data.signal.NrArfcnLookup
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.PhysicalChannelConfig
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import com.cloudorz.openmonitor.feature.signal.R
import com.cloudorz.openmonitor.feature.signal.ui.state.SignalHistory
import com.cloudorz.openmonitor.feature.signal.ui.components.BarData
import com.cloudorz.openmonitor.feature.signal.ui.components.CarrierAggregationSection
import com.cloudorz.openmonitor.feature.signal.ui.components.CsvFormTable
import com.cloudorz.openmonitor.feature.signal.ui.components.FlowSelector
import com.cloudorz.openmonitor.feature.signal.ui.components.KeyValueSection
import com.cloudorz.openmonitor.feature.signal.ui.components.MonitorSectionHeader
import com.cloudorz.openmonitor.feature.signal.ui.components.NeighborBarChart
import com.cloudorz.openmonitor.feature.signal.ui.components.SignalTrendChart

private enum class NrMetric { SS_RSRP, SS_RSRQ, SS_SINR }
private enum class NrTrendMetric { SS_RSRP, CSI_RSRP, APP_DL, APP_UL }

@Composable
fun NrTab(
    serving: Cell?,
    neighbors: List<Cell>,
    history: SignalHistory,
    modifier: Modifier = Modifier,
    augmentation: TelephonyAugmentation? = null,
    capability: SourceCapability? = null,
) {
    val placeholder = stringResource(R.string.feature_signal_no_value)
    var barMetric by remember { mutableStateOf(NrMetric.SS_RSRP) }
    var trendMetric by remember { mutableStateOf(NrTrendMetric.SS_RSRP) }
    var selectedBar by remember { mutableIntStateOf(-1) }

    val bars = remember(serving, neighbors, barMetric) {
        buildBars(serving, neighbors, barMetric)
    }
    val trendSeries = remember(history, trendMetric) {
        when (trendMetric) {
            NrTrendMetric.SS_RSRP -> history.rsrp
            NrTrendMetric.CSI_RSRP -> history.csiRsrp
            NrTrendMetric.APP_DL -> history.appDl
            NrTrendMetric.APP_UL -> history.appUl
        }
    }
    // Carrier list for the CA panel. Prefer the modem-reported physical
    // channel configs; when the OEM stack dumps none (they were degenerate
    // placeholders filtered upstream), synthesise the primary carrier from the
    // serving cell so the panel shows the real n-band / NR-ARFCN instead of a
    // bogus all-zero card. The synthetic flag tells the panel to drop the
    // untrustworthy carrier-count badge.
    val (nrChannels, nrCaSynthetic) = remember(augmentation, serving) {
        val dumped = augmentation?.physicalChannels.orEmpty().filter { it.rat == RatType.NR }
        if (dumped.isNotEmpty()) {
            dumped to false
        } else {
            val s = serving?.takeIf { it.type == "NR" }
            if (s == null) {
                emptyList<PhysicalChannelConfig>() to false
            } else {
                listOf(
                    PhysicalChannelConfig(
                        pci = s.nrPci ?: s.pci,
                        band = s.nrBands?.firstOrNull(),
                        downlinkChannel = s.nrarfcn,
                        frequencyRange = deriveNrFreqRangeCode(s.nrarfcn),
                        connectionStatus = ConnectionStatus.PRIMARY,
                        rat = RatType.NR,
                    ),
                ) to true
            }
        }
    }

    val ssRsrpLabel = stringResource(R.string.feature_signal_metric_ss_rsrp)
    val ssRsrqLabel = stringResource(R.string.feature_signal_metric_ss_rsrq)
    val ssSinrLabel = stringResource(R.string.feature_signal_metric_ss_sinr)
    val csiRsrpLabel = stringResource(R.string.feature_signal_metric_csi_rsrp)
    val appDlLabel = stringResource(R.string.feature_signal_metric_app_dl)
    val appUlLabel = stringResource(R.string.feature_signal_metric_app_ul)
    val nrMetricLabel: (NrMetric) -> String = { metric ->
        when (metric) {
            NrMetric.SS_RSRP -> ssRsrpLabel
            NrMetric.SS_RSRQ -> ssRsrqLabel
            NrMetric.SS_SINR -> ssSinrLabel
        }
    }
    val nrTrendLabel: (NrTrendMetric) -> String = { metric ->
        when (metric) {
            NrTrendMetric.SS_RSRP -> ssRsrpLabel
            NrTrendMetric.CSI_RSRP -> csiRsrpLabel
            NrTrendMetric.APP_DL -> appDlLabel
            NrTrendMetric.APP_UL -> appUlLabel
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            MonitorSectionHeader(
                title = stringResource(R.string.feature_signal_section_serving_neighbor),
                trailing = {
                    FlowSelector(
                        options = NrMetric.entries,
                        selected = barMetric,
                        onSelected = { barMetric = it; selectedBar = -1 },
                        label = nrMetricLabel,
                    )
                },
            )
        }
        item {
            NeighborBarChart(
                bars = bars,
                selectedIndex = selectedBar,
                onBarClick = { selectedBar = if (selectedBar == it) -1 else it },
                minY = barMetric.minY(),
                maxY = barMetric.maxY(),
                leftLevels = barMetric.levels(),
            )
        }
        item {
            CsvFormTable(
                headers = listOf(
                    stringResource(R.string.feature_signal_csv_header_pci),
                    stringResource(R.string.feature_signal_csv_header_nrarfcn),
                    stringResource(R.string.feature_signal_csv_header_band),
                    stringResource(R.string.feature_signal_csv_header_ss_rsrp),
                    stringResource(R.string.feature_signal_csv_header_ss_rsrq),
                    stringResource(R.string.feature_signal_csv_header_ss_sinr),
                ),
                rows = neighborTableRows(serving, neighbors, placeholder),
            )
        }
        item {
            MonitorSectionHeader(
                title = stringResource(R.string.feature_signal_section_real_rsrp),
                trailing = {
                    FlowSelector(
                        options = NrTrendMetric.entries,
                        selected = trendMetric,
                        onSelected = { trendMetric = it },
                        label = nrTrendLabel,
                    )
                },
            )
        }
        item {
            SignalTrendChart(
                series = trendSeries,
                yMin = trendMetric.trendYMin(),
                yMax = trendMetric.trendYMax(),
            )
        }
        item {
            KeyValueSection(
                title = stringResource(R.string.feature_signal_section_serving_config),
                items = servingConfigItems(serving, augmentation, placeholder),
            )
        }
        item {
            CarrierAggregationSection(
                channels = nrChannels,
                capability = capability,
                syntheticPrimaryOnly = nrCaSynthetic,
                fromFramework = augmentation?.fromFramework == true,
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

private fun NrMetric.minY(): Float = when (this) {
    NrMetric.SS_RSRP -> -140f
    NrMetric.SS_RSRQ -> -25f
    NrMetric.SS_SINR -> -10f
}

private fun NrMetric.maxY(): Float = when (this) {
    NrMetric.SS_RSRP -> -40f
    NrMetric.SS_RSRQ -> 0f
    NrMetric.SS_SINR -> 30f
}

private fun NrMetric.levels(): FloatArray = when (this) {
    NrMetric.SS_RSRP -> floatArrayOf(-110f, -90f, -70f)
    NrMetric.SS_RSRQ -> floatArrayOf(-20f, -15f, -10f, -5f)
    NrMetric.SS_SINR -> floatArrayOf(0f, 10f, 20f)
}

private fun buildBars(
    serving: Cell?,
    neighbors: List<Cell>,
    metric: NrMetric,
): List<BarData> {
    val combined = buildList {
        if (serving != null) add(serving to true)
        addAll(neighbors.map { it to false })
    }
    return combined.mapNotNull { (cell, isServing) ->
        val raw = when (metric) {
            NrMetric.SS_RSRP -> cell.ssRsrp ?: cell.csiRsrp
            NrMetric.SS_RSRQ -> cell.ssRsrq ?: cell.csiRsrq
            NrMetric.SS_SINR -> cell.ssSinr ?: cell.csiSinr
        } ?: return@mapNotNull null
        BarData(
            value = raw.toFloat(),
            topText = raw.toString(),
            label = (cell.nrPci ?: cell.pci)?.toString() ?: "",
            isServing = isServing,
        )
    }
}

private fun neighborTableRows(
    serving: Cell?,
    neighbors: List<Cell>,
    placeholder: String,
): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    if (serving != null) rows += rowFor(serving, placeholder)
    neighbors.forEach { rows += rowFor(it, placeholder) }
    return rows
}

private fun rowFor(cell: Cell, placeholder: String): List<String> = listOf(
    (cell.nrPci ?: cell.pci)?.toString() ?: placeholder,
    cell.nrarfcn?.toString() ?: placeholder,
    cell.nrBands?.takeIf { it.isNotEmpty() }?.joinToString("/") ?: placeholder,
    (cell.ssRsrp ?: cell.csiRsrp)?.toString() ?: placeholder,
    (cell.ssRsrq ?: cell.csiRsrq)?.toString() ?: placeholder,
    (cell.ssSinr ?: cell.csiSinr)?.toString() ?: placeholder,
)

@Composable
private fun servingConfigItems(
    serving: Cell?,
    augmentation: TelephonyAugmentation?,
    placeholder: String,
): List<Pair<String, String>> {
    if (serving == null) return emptyList()
    val items = mutableListOf<Pair<String, String>>()
    items += stringResource(R.string.feature_signal_csv_header_pci) to
        ((serving.nrPci ?: serving.pci)?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_field_nci) to (serving.nci?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_csv_header_nrarfcn) to
        (serving.nrarfcn?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_field_nr_bands) to
        (serving.nrBands?.takeIf { it.isNotEmpty() }?.joinToString("/") ?: placeholder)
    items += stringResource(R.string.feature_signal_field_tac) to
        ((serving.nrTac ?: serving.tac)?.toString() ?: placeholder)
    items += stringResource(R.string.signal_field_nr_freq_range) to
        nrFreqRangeLabel(augmentation, serving, placeholder)
    items += stringResource(R.string.signal_field_nr_state) to (augmentation?.nrState ?: placeholder)
    items += stringResource(R.string.feature_signal_field_bandwidth_mhz) to
        formatBandwidthList(augmentation?.cellBandwidthsKhz, placeholder)
    return items
}

@Composable
private fun nrFreqRangeLabel(
    augmentation: TelephonyAugmentation?,
    serving: Cell?,
    placeholder: String,
): String {
    // The modem often reports mNrFrequencyRange=0 (UNKNOWN) even on an active
    // FR1 carrier; fall back to deriving the range from the serving NR-ARFCN.
    val range = augmentation?.nrFrequencyRange?.takeIf { it != NrFrequencyRange.UNKNOWN }
        ?: deriveNrFreqRange(serving?.nrarfcn)
        ?: return placeholder
    return stringResource(nrFreqRangeStringRes(range))
}

/**
 * Bucket an NR-ARFCN into the 1..4 [android.telephony.ServiceState] FrequencyRange
 * code by converting it to an absolute frequency: LOW <1 GHz, MID 1–3 GHz,
 * HIGH 3–24.25 GHz (FR1 upper / C-band), MMWAVE above (FR2). Returns null when
 * the ARFCN is absent or outside the 3GPP raster.
 */
private fun deriveNrFreqRangeCode(nrarfcn: Int?): Int? {
    val arfcn = nrarfcn ?: return null
    val khz = NrArfcnLookup.arfcnToFrequencyKHz(arfcn)
    if (khz < 0) return null
    val mhz = khz / 1000
    return when {
        mhz < 1_000 -> 1
        mhz < 3_000 -> 2
        mhz < 24_250 -> 3
        else -> 4
    }
}

private fun deriveNrFreqRange(nrarfcn: Int?): NrFrequencyRange? =
    deriveNrFreqRangeCode(nrarfcn)?.let { NrFrequencyRange.fromInt(it) }

@Composable
private fun formatBandwidthList(bandwidthsKhz: List<Int>?, placeholder: String): String {
    val list = bandwidthsKhz.orEmpty().filter { it > 0 }
    if (list.isEmpty()) return placeholder
    val mhzs = list.map { it / 1000 }
    return mhzs.joinToString("/") { it.toString() } + " MHz"
}

// NR trend Y-axis ranges. SS-RSRP / CSI-RSRP per 3GPP TS 38.215 §5.1.x cover
// roughly -156..-44 dBm; we widen the chart to -140..-40 to keep the typical
// usable range readable. App DL/UL maxima are auto-scaled because NR peak
// throughput varies wildly with carrier deployment.
private fun NrTrendMetric.trendYMin(): Float? = when (this) {
    NrTrendMetric.SS_RSRP, NrTrendMetric.CSI_RSRP -> -140f
    NrTrendMetric.APP_DL, NrTrendMetric.APP_UL -> 0f
}

private fun NrTrendMetric.trendYMax(): Float? = when (this) {
    NrTrendMetric.SS_RSRP, NrTrendMetric.CSI_RSRP -> -40f
    NrTrendMetric.APP_DL, NrTrendMetric.APP_UL -> null
}

