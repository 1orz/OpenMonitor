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
import com.cloudorz.openmonitor.core.data.signal.ArfcnLookup
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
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

private enum class LteMetric { RSRP, RSRQ, RSSI }
private enum class TrendMetric { RSRP, SINR, APP_DL, APP_UL }

@Composable
fun LteTab(
    serving: Cell?,
    neighbors: List<Cell>,
    history: SignalHistory,
    modifier: Modifier = Modifier,
    augmentation: TelephonyAugmentation? = null,
    capability: SourceCapability? = null,
) {
    val placeholder = stringResource(R.string.feature_signal_no_value)
    var barMetric by remember { mutableStateOf(LteMetric.RSRP) }
    var trendMetric by remember { mutableStateOf(TrendMetric.RSRP) }
    var selectedBar by remember { mutableIntStateOf(-1) }

    val bars = remember(serving, neighbors, barMetric) {
        buildBars(serving, neighbors, barMetric)
    }
    val trendSeries = remember(history, trendMetric) {
        when (trendMetric) {
            TrendMetric.RSRP -> history.rsrp
            TrendMetric.SINR -> history.sinr
            TrendMetric.APP_DL -> history.appDl
            TrendMetric.APP_UL -> history.appUl
        }
    }
    // See NrTab: prefer modem-reported carriers, else synthesise the primary
    // from the serving LTE cell so the panel isn't stuck on an all-zero card.
    val (lteChannels, lteCaSynthetic) = remember(augmentation, serving) {
        val dumped = augmentation?.physicalChannels.orEmpty().filter { it.rat == RatType.LTE }
        if (dumped.isNotEmpty()) {
            dumped to false
        } else {
            val s = serving?.takeIf { it.type == "LTE" }
            if (s == null) {
                emptyList<PhysicalChannelConfig>() to false
            } else {
                listOf(
                    // band left null: the EARFCN→band table isn't available
                    // here, and the DL channel (EARFCN) + PCI already identify
                    // the carrier. Real multi-CC devices use the dumped path.
                    PhysicalChannelConfig(
                        pci = s.pci,
                        // Cell.bandWidth comes from CellIdentityLte.getBandwidth(),
                        // which is already in kHz.
                        bandwidthKhz = s.bandWidth?.takeIf { it > 0 },
                        downlinkChannel = s.earfcn,
                        connectionStatus = ConnectionStatus.PRIMARY,
                        rat = RatType.LTE,
                    ),
                ) to true
            }
        }
    }

    val rsrpLabel = stringResource(R.string.feature_signal_metric_rsrp)
    val rsrqLabel = stringResource(R.string.feature_signal_metric_rsrq)
    val rssiLabel = stringResource(R.string.feature_signal_metric_rssi)
    val sinrLabel = stringResource(R.string.feature_signal_metric_sinr)
    val appDlLabel = stringResource(R.string.feature_signal_metric_app_dl)
    val appUlLabel = stringResource(R.string.feature_signal_metric_app_ul)
    val lteMetricLabel: (LteMetric) -> String = { metric ->
        when (metric) {
            LteMetric.RSRP -> rsrpLabel
            LteMetric.RSRQ -> rsrqLabel
            LteMetric.RSSI -> rssiLabel
        }
    }
    val trendMetricLabel: (TrendMetric) -> String = { metric ->
        when (metric) {
            TrendMetric.RSRP -> rsrpLabel
            TrendMetric.SINR -> sinrLabel
            TrendMetric.APP_DL -> appDlLabel
            TrendMetric.APP_UL -> appUlLabel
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
                        options = LteMetric.entries,
                        selected = barMetric,
                        onSelected = { barMetric = it; selectedBar = -1 },
                        label = lteMetricLabel,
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
                    stringResource(R.string.feature_signal_csv_header_earfcn),
                    stringResource(R.string.feature_signal_csv_header_band),
                    stringResource(R.string.feature_signal_csv_header_rsrp),
                    stringResource(R.string.feature_signal_csv_header_rsrq),
                    stringResource(R.string.feature_signal_csv_header_sinr),
                ),
                rows = neighborTableRows(serving, neighbors, placeholder),
            )
        }
        item {
            MonitorSectionHeader(
                title = stringResource(R.string.feature_signal_section_real_rsrp),
                trailing = {
                    FlowSelector(
                        options = TrendMetric.entries,
                        selected = trendMetric,
                        onSelected = { trendMetric = it },
                        label = trendMetricLabel,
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
            CsvFormTable(
                headers = listOf(
                    stringResource(R.string.feature_signal_csv_header_rsrp),
                    stringResource(R.string.feature_signal_csv_header_rsrq),
                    stringResource(R.string.feature_signal_csv_header_sinr),
                ),
                rows = listOf(
                    listOf(
                        formatDbm(serving?.rsrp, placeholder),
                        formatDb(serving?.rsrq, placeholder),
                        formatDb(serving?.sinr, placeholder),
                    ),
                ),
            )
        }
        item {
            CarrierAggregationSection(
                channels = lteChannels,
                capability = capability,
                syntheticPrimaryOnly = lteCaSynthetic,
                fromFramework = augmentation?.fromFramework == true,
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

// Cellular Y-axis ranges. Picked from 3GPP TS 36.133 / 38.215 reporting ranges
// expanded a bit so deep-fade RSRP and high-throughput peaks stay on-chart.
// App DL/UL leave the maximum unset so Vico auto-scales to whatever the modem
// is moving (carriers vary 5G NR theoretical peak ~3 Gbps vs idle near 0).
private fun TrendMetric.trendYMin(): Float? = when (this) {
    TrendMetric.RSRP -> -140f
    TrendMetric.SINR -> -20f
    TrendMetric.APP_DL, TrendMetric.APP_UL -> 0f
}

private fun TrendMetric.trendYMax(): Float? = when (this) {
    TrendMetric.RSRP -> -40f
    TrendMetric.SINR -> 30f
    TrendMetric.APP_DL, TrendMetric.APP_UL -> null
}

private fun LteMetric.minY(): Float = when (this) {
    LteMetric.RSRP -> -140f
    LteMetric.RSRQ -> -25f
    LteMetric.RSSI -> -120f
}

private fun LteMetric.maxY(): Float = when (this) {
    LteMetric.RSRP -> -40f
    LteMetric.RSRQ -> 0f
    LteMetric.RSSI -> -30f
}

private fun LteMetric.levels(): FloatArray = when (this) {
    LteMetric.RSRP -> floatArrayOf(-110f, -90f, -70f)
    LteMetric.RSRQ -> floatArrayOf(-20f, -15f, -10f, -5f)
    LteMetric.RSSI -> floatArrayOf(-100f, -80f, -60f)
}

private fun buildBars(
    serving: Cell?,
    neighbors: List<Cell>,
    metric: LteMetric,
): List<BarData> {
    val combined = buildList {
        if (serving != null) add(serving to true)
        addAll(neighbors.map { it to false })
    }
    return combined.mapNotNull { (cell, isServing) ->
        val raw = when (metric) {
            LteMetric.RSRP -> cell.rsrp
            LteMetric.RSRQ -> cell.rsrq
            LteMetric.RSSI -> cell.rssi
        } ?: return@mapNotNull null
        BarData(
            value = raw.toFloat(),
            topText = raw.toString(),
            label = cell.pci?.toString() ?: "",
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
    cell.pci?.toString() ?: placeholder,
    cell.earfcn?.toString() ?: placeholder,
    cell.earfcn?.let { ArfcnLookup.lookupFirst(it)?.band?.band } ?: placeholder,
    cell.rsrp?.toString() ?: placeholder,
    cell.rsrq?.toString() ?: placeholder,
    cell.sinr?.toString() ?: placeholder,
)

@Composable
private fun servingConfigItems(
    serving: Cell?,
    augmentation: TelephonyAugmentation?,
    placeholder: String,
): List<Pair<String, String>> {
    if (serving == null) return emptyList()
    val items = mutableListOf<Pair<String, String>>()
    items += stringResource(R.string.feature_signal_csv_header_pci) to (serving.pci?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_csv_header_earfcn) to (serving.earfcn?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_csv_header_band) to
        (serving.earfcn?.let { ArfcnLookup.lookupFirst(it)?.band?.band } ?: placeholder)
    items += stringResource(R.string.feature_signal_field_tac) to (serving.tac?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_field_eci) to (serving.eci?.toString() ?: placeholder)
    items += stringResource(R.string.feature_signal_field_cqi) to (serving.cqi?.toString() ?: placeholder)
    // Cell.bandWidth is kHz (CellIdentityLte.getBandwidth()); the label is MHz.
    items += stringResource(R.string.feature_signal_field_bandwidth_mhz) to
        (serving.bandWidth?.takeIf { it > 0 }?.let { (it / 1000).toString() } ?: placeholder)
    items += stringResource(R.string.signal_field_nr_freq_range) to nrFreqRangeLabel(augmentation, placeholder)
    items += stringResource(R.string.signal_field_nr_state) to (augmentation?.nrState ?: placeholder)
    augmentation?.endcAvailable?.let { endc ->
        items += stringResource(R.string.signal_basic_field_endc) to
            stringResource(if (endc) R.string.signal_basic_value_yes else R.string.signal_basic_value_no)
    }
    augmentation?.displayOverride?.let { label ->
        items += stringResource(R.string.signal_basic_field_display_network) to label
    }
    return items
}

@Composable
private fun nrFreqRangeLabel(augmentation: TelephonyAugmentation?, placeholder: String): String {
    val range = augmentation?.nrFrequencyRange ?: return placeholder
    return stringResource(nrFreqRangeStringRes(range))
}

@Composable
private fun formatDbm(v: Int?, placeholder: String): String =
    if (v == null) placeholder else stringResource(R.string.feature_signal_format_unit_dbm, v.toString())

@Composable
private fun formatDb(v: Int?, placeholder: String): String =
    if (v == null) placeholder else stringResource(R.string.feature_signal_format_unit_db, v.toString())

internal fun nrFreqRangeStringRes(
    range: com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange,
): Int = when (range) {
    com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange.LOW ->
        R.string.signal_nr_freq_low
    com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange.MID ->
        R.string.signal_nr_freq_mid
    com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange.HIGH ->
        R.string.signal_nr_freq_high
    com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange.MMWAVE ->
        R.string.signal_nr_freq_mmwave
    com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange.UNKNOWN ->
        R.string.feature_signal_no_value
}
