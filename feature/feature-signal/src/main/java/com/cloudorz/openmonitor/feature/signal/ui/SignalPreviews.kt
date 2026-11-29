package com.cloudorz.openmonitor.feature.signal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.ui.theme.MonitorTheme
import com.cloudorz.openmonitor.feature.signal.ui.components.BarData
import com.cloudorz.openmonitor.feature.signal.ui.components.CapabilityChip
import com.cloudorz.openmonitor.feature.signal.ui.components.CsvFormTable
import com.cloudorz.openmonitor.feature.signal.ui.components.FieldStatus
import com.cloudorz.openmonitor.feature.signal.ui.components.KeyValueSection
import com.cloudorz.openmonitor.feature.signal.ui.components.MonitorSectionHeader
import com.cloudorz.openmonitor.feature.signal.ui.components.NeighborBarChart
import com.cloudorz.openmonitor.feature.signal.ui.components.SignalTrendChart
import com.cloudorz.openmonitor.core.model.signal.BasebandAugmentation
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.PhysicalChannelConfig
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import com.cloudorz.openmonitor.feature.signal.ui.state.SignalHistory
import com.cloudorz.openmonitor.feature.signal.ui.state.TimedValue
import com.cloudorz.openmonitor.feature.signal.ui.tabs.LteTab

private val PREVIEW_SERVING = Cell(
    type = "LTE", rsrp = -95, rsrq = -10, sinr = 15, cqi = 12,
    pci = 133, tac = 23045, eci = 187654321, earfcn = 38950, bandWidth = 20,
)

private val PREVIEW_NEIGHBORS = listOf(
    Cell(type = "LTE", rsrp = -103, pci = 198, earfcn = 38950),
    Cell(type = "LTE", rsrp = -108, pci = 47, earfcn = 38950),
    Cell(type = "LTE", rsrp = -112, pci = 271, earfcn = 38950),
    Cell(type = "LTE", rsrp = -118, pci = 359, earfcn = 38950),
)

private val PREVIEW_AUGMENTATION = TelephonyAugmentation(
    nrFrequencyRange = NrFrequencyRange.MID,
    endcAvailable = true,
    isUsingCa = true,
    nrState = "CONNECTED",
    physicalChannels = listOf(
        PhysicalChannelConfig(
            rat = RatType.LTE,
            pci = 133,
            band = 40,
            bandwidthKhz = 20000,
            uplinkBandwidthKhz = 20000,
            downlinkChannel = 38950,
            uplinkChannel = 38950,
            connectionStatus = ConnectionStatus.PRIMARY,
        ),
        PhysicalChannelConfig(
            rat = RatType.LTE,
            pci = 198,
            band = 41,
            bandwidthKhz = 20000,
            uplinkBandwidthKhz = 20000,
            downlinkChannel = 39150,
            connectionStatus = ConnectionStatus.SECONDARY,
        ),
        PhysicalChannelConfig(
            rat = RatType.NR,
            pci = 502,
            band = 78,
            bandwidthKhz = 100000,
            uplinkBandwidthKhz = 100000,
            downlinkChannel = 633984,
            uplinkChannel = 633984,
            frequencyRange = 2,
            connectionStatus = ConnectionStatus.SECONDARY,
        ),
    ),
    cellBandwidthsKhz = listOf(20000, 20000, 100000),
)

private val PREVIEW_BASEBAND = BasebandAugmentation(
    baseband = "g5300q-250505-250505",
    rilImpl = "qcril.so",
    volteEnabled = true,
    vtEnabled = false,
    wfcEnabled = true,
)

private val PREVIEW_CAPABILITY_SHIZUKU = SourceCapability(
    canReadServingCells = true,
    canReadNeighbors = true,
    canReadNrFrequencyRange = true,
    canReadCarrierAggregationMatrix = true,
    canReadEndcStatus = true,
    canReadFullServiceState = true,
    canReadImeiPerSlot = true,
    canReadBasebandVersion = true,
    canReadVolteStatus = true,
    canSetPreferredNetworkType = true,
)

@Preview(name = "MonitorSectionHeader")
@Composable
private fun PreviewSectionHeader() = MonitorTheme {
    MonitorSectionHeader(title = "Serving / Neighbor Cells")
}

@Preview(name = "KeyValueSection")
@Composable
private fun PreviewKeyValueSection() = MonitorTheme {
    KeyValueSection(
        title = "Battery",
        items = listOf(
            "State" to "Discharging",
            "Technology" to "Li-ion",
            "Health" to "Good",
            "Voltage" to "4.18 V",
            "Temperature" to "31.2 ℃",
        ),
    )
}

@Preview(name = "CsvFormTable")
@Composable
private fun PreviewCsvFormTable() = MonitorTheme {
    CsvFormTable(
        headers = listOf("PCI", "EARFCN", "Band", "RSRP", "RSRQ", "SINR"),
        rows = listOf(
            listOf("133", "38950", "B40", "-95", "-10", "15"),
            listOf("198", "38950", "B40", "-103", "-12", "10"),
            listOf("47", "38950", "B40", "-108", "-13", "7"),
            listOf("271", "38950", "B40", "-112", "-14", "5"),
        ),
    )
}

@Preview(name = "NeighborBarChart")
@Composable
private fun PreviewNeighborBarChart() = MonitorTheme {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(8.dp),
    ) {
        NeighborBarChart(
            bars = listOf(
                BarData(value = -95f, topText = "-95", label = "133", isServing = true),
                BarData(value = -103f, topText = "-103", label = "198", isServing = false),
                BarData(value = -108f, topText = "-108", label = "47", isServing = false),
                BarData(value = -112f, topText = "-112", label = "271", isServing = false),
                BarData(value = -118f, topText = "-118", label = "359", isServing = false),
            ),
        )
    }
}

@Preview(name = "SignalTrendChart")
@Composable
private fun PreviewSignalTrendChart() = MonitorTheme {
    val now = System.currentTimeMillis()
    val series = (0 until 60).map {
        TimedValue(now - (60 - it) * 1000L, -90f - (it % 12).toFloat())
    }
    Column(modifier = Modifier.padding(12.dp)) {
        SignalTrendChart(series = series)
    }
}

@Preview(name = "CapabilityChip")
@Composable
private fun PreviewCapabilityChip() = MonitorTheme {
    Column(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CapabilityChip(status = FieldStatus.Available)
        CapabilityChip(status = FieldStatus.LockedByMode(PrivilegeMode.ADB))
        CapabilityChip(status = FieldStatus.LockedByMode(PrivilegeMode.SHIZUKU))
        CapabilityChip(
            status = FieldStatus.Unsupported(
                com.cloudorz.openmonitor.feature.signal.R.string.signal_status_unsupported_phase3,
            ),
        )
    }
}

@Preview(name = "LteTab", widthDp = 360, heightDp = 1100)
@Composable
private fun PreviewLteTab() = MonitorTheme {
    val now = System.currentTimeMillis()
    val rsrpSeries = (0 until 60).map {
        TimedValue(now - (60 - it) * 1000L, -90f - (it % 12).toFloat())
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
        verticalArrangement = Arrangement.Top,
    ) {
        LteTab(
            serving = PREVIEW_SERVING,
            neighbors = PREVIEW_NEIGHBORS,
            history = SignalHistory(rsrp = rsrpSeries),
            augmentation = PREVIEW_AUGMENTATION,
            capability = PREVIEW_CAPABILITY_SHIZUKU,
        )
    }
}
