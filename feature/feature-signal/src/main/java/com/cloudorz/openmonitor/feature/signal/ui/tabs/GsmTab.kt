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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.feature.signal.R
import com.cloudorz.openmonitor.feature.signal.ui.components.BarData
import com.cloudorz.openmonitor.feature.signal.ui.components.CsvFormTable
import com.cloudorz.openmonitor.feature.signal.ui.components.KeyValueSection
import com.cloudorz.openmonitor.feature.signal.ui.components.MonitorSectionHeader
import com.cloudorz.openmonitor.feature.signal.ui.components.NeighborBarChart

@Composable
fun GsmTab(
    serving: Cell?,
    neighbors: List<Cell>,
    modifier: Modifier = Modifier,
) {
    val placeholder = stringResource(R.string.feature_signal_no_value)
    var selectedBar by remember { mutableIntStateOf(-1) }
    val bars = remember(serving, neighbors) { buildBars(serving, neighbors) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            MonitorSectionHeader(
                title = stringResource(R.string.feature_signal_section_serving_neighbor),
            )
        }
        item {
            NeighborBarChart(
                bars = bars,
                selectedIndex = selectedBar,
                onBarClick = { selectedBar = if (selectedBar == it) -1 else it },
                minY = -120f,
                maxY = -50f,
                leftLevels = floatArrayOf(-100f, -80f, -60f),
            )
        }
        item {
            CsvFormTable(
                headers = listOf(
                    stringResource(R.string.feature_signal_field_bsic),
                    stringResource(R.string.feature_signal_field_arfcn),
                    stringResource(R.string.feature_signal_csv_header_band),
                    stringResource(R.string.feature_signal_field_rxlev),
                ),
                rows = neighborTableRows(serving, neighbors, placeholder),
            )
        }
        item {
            KeyValueSection(
                title = stringResource(R.string.feature_signal_section_serving_config),
                items = servingConfigItems(serving, placeholder),
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

private fun buildBars(serving: Cell?, neighbors: List<Cell>): List<BarData> {
    val combined = buildList {
        if (serving != null) add(serving to true)
        addAll(neighbors.map { it to false })
    }
    return combined.mapNotNull { (cell, isServing) ->
        val raw = cell.rxlev ?: cell.rssi ?: return@mapNotNull null
        BarData(
            value = raw.toFloat(),
            topText = raw.toString(),
            label = cell.bsic?.toString() ?: cell.ci?.toString() ?: "",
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
    cell.bsic?.toString() ?: placeholder,
    cell.arfcn?.toString() ?: placeholder,
    placeholder,
    cell.rxlev?.toString() ?: placeholder,
)

@Composable
private fun servingConfigItems(serving: Cell?, placeholder: String): List<Pair<String, String>> {
    if (serving == null) return emptyList()
    return listOf(
        stringResource(R.string.feature_signal_field_lac) to (serving.lac?.toString() ?: placeholder),
        stringResource(R.string.feature_signal_field_ci) to (serving.ci?.toString() ?: placeholder),
        stringResource(R.string.feature_signal_field_arfcn) to (serving.arfcn?.toString() ?: placeholder),
        stringResource(R.string.feature_signal_field_bsic) to (serving.bsic?.toString() ?: placeholder),
        stringResource(R.string.feature_signal_field_rxlev) to (serving.rxlev?.toString() ?: placeholder),
    )
}
