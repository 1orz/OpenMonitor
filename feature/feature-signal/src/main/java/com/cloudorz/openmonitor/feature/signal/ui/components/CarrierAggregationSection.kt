package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.PhysicalChannelConfig
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.feature.signal.R

/**
 * Carrier Aggregation panel. Shows a count badge ("Single Carrier" / "2CC" / "3CC" / …) inline
 * with the section header, and renders each [PhysicalChannelConfig] as its
 * own KeyValue card with the OPN field set (DL channel, PCI, CC/SCC role, DL
 * state, DL bandwidth, UL state, UL bandwidth, freq range).
 *
 * The data source is the dumpsys-parsed [SourceCapability.canReadCarrierAggregationMatrix];
 * ADB / Shizuku / Root render the full panel. Basic mode (and pre-R devices)
 * render the framework-API summary with an "estimate" caption when
 * [fromFramework] is set.
 */
@Composable
fun CarrierAggregationSection(
    channels: List<PhysicalChannelConfig>,
    capability: SourceCapability?,
    modifier: Modifier = Modifier,
    syntheticPrimaryOnly: Boolean = false,
    fromFramework: Boolean = false,
) {
    val canRead = capability?.canReadCarrierAggregationMatrix == true
    // When the carrier list was synthesised from the serving cell (the device
    // doesn't dump a usable mPhysicalChannelConfigs), the carrier *count* is
    // not trustworthy — we only know the primary. Suppress the count badge and
    // show an honest caption instead of asserting "Single Carrier".
    val countBadge = if (syntheticPrimaryOnly) null else caCountBadge(channels.size)
    Column(modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))) {
        MonitorSectionHeader(
            title = stringResource(R.string.signal_section_ca_matrix),
            trailing = if (countBadge != null) {
                { CountBadge(countBadge) }
            } else null,
        )
        when {
            !canRead -> LockedSectionPlaceholder(requiredMode = PrivilegeMode.ADB)
            channels.isEmpty() -> LockedSectionPlaceholder(empty = true)
            else -> Column(modifier = Modifier.fillMaxWidth()) {
                if (syntheticPrimaryOnly || fromFramework) {
                    Text(
                        text = stringResource(
                            if (syntheticPrimaryOnly) {
                                R.string.signal_ca_primary_only_note
                            } else {
                                R.string.signal_basic_ca_framework_note
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                    )
                }
                channels.forEachIndexed { index, ch ->
                    CarrierCard(index = index, channel = ch)
                }
            }
        }
    }
}

@Composable
private fun CountBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun caCountBadge(count: Int): String? = when (count) {
    0 -> null
    1 -> stringResource(R.string.signal_ca_single)
    else -> stringResource(R.string.signal_ca_multi_template, count)
}

@Composable
private fun CarrierCard(index: Int, channel: PhysicalChannelConfig) {
    val placeholder = stringResource(R.string.feature_signal_no_value)
    val bandLabel = bandLabelFor(channel) ?: placeholder
    val isLast = false // single-card surface; spacing handled by parent
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Card header — carrier[i] + role chip + band tag, OPN-style.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.signal_ca_carrier_index, index),
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                RoleBadge(status = channel.connectionStatus)
                Text(
                    text = bandLabel,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            // Field grid.
            val items = carrierItems(channel, placeholder)
            items.forEachIndexed { i, (k, v) ->
                val rowBg = if (i % 2 == 0) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    MaterialTheme.colorScheme.surface
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(rowBg)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = k,
                        modifier = Modifier.weight(3f),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = v,
                        modifier = Modifier.weight(2f),
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun RoleBadge(status: ConnectionStatus) {
    val label = when (status) {
        ConnectionStatus.PRIMARY -> stringResource(R.string.signal_ca_role_pcc)
        ConnectionStatus.SECONDARY -> stringResource(R.string.signal_ca_role_scc)
        ConnectionStatus.NONE -> stringResource(R.string.signal_ca_role_none)
    }
    val container = when (status) {
        ConnectionStatus.PRIMARY -> MaterialTheme.colorScheme.primaryContainer
        ConnectionStatus.SECONDARY -> MaterialTheme.colorScheme.tertiaryContainer
        ConnectionStatus.NONE -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when (status) {
        ConnectionStatus.PRIMARY -> MaterialTheme.colorScheme.onPrimaryContainer
        ConnectionStatus.SECONDARY -> MaterialTheme.colorScheme.onTertiaryContainer
        ConnectionStatus.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(50), color = container) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            color = content,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun carrierItems(
    channel: PhysicalChannelConfig,
    placeholder: String,
): List<Pair<String, String>> {
    val items = mutableListOf<Pair<String, String>>()
    items += stringResource(channelLabelRes(channel.rat)) to
        (channel.downlinkChannel?.toString() ?: placeholder)
    items += stringResource(R.string.signal_ca_pci) to (channel.pci?.toString() ?: placeholder)
    items += stringResource(R.string.signal_ca_state_dl) to
        connectionStateLabel(channel.connectionStatus)
    items += stringResource(R.string.signal_ca_bandwidth_dl) to
        formatBandwidthMhz(channel.bandwidthKhz, placeholder)
    // Uplink rows: only render when we actually have data for them — OEM dumps
    // often drop the uplink half, and showing "—" for every uplink field is
    // noise. Keep the layout tight when there's nothing to show.
    val ulChannel = channel.uplinkChannel
    if (ulChannel != null) {
        items += stringResource(R.string.signal_ca_ul_channel) to ulChannel.toString()
    }
    val ulBw = channel.uplinkBandwidthKhz
    if (ulBw != null && ulBw > 0) {
        items += stringResource(R.string.signal_ca_bandwidth_ul) to
            formatBandwidthMhz(ulBw, placeholder)
    }
    val freqRange = channel.frequencyRange
    if (channel.rat == RatType.NR && freqRange != null) {
        items += stringResource(R.string.signal_field_nr_freq_range) to
            freqRangeLabel(freqRange)
    }
    return items
}

private fun channelLabelRes(rat: RatType): Int = when (rat) {
    RatType.NR -> R.string.feature_signal_diag_field_nr5g_arfcn
    RatType.LTE -> R.string.feature_signal_csv_header_earfcn
    else -> R.string.feature_signal_csv_header_earfcn
}

@Composable
private fun connectionStateLabel(status: ConnectionStatus): String = when (status) {
    ConnectionStatus.PRIMARY, ConnectionStatus.SECONDARY ->
        stringResource(R.string.signal_ca_state_activated)
    ConnectionStatus.NONE ->
        stringResource(R.string.signal_ca_state_deactivated)
}

@Composable
private fun freqRangeLabel(value: Int): String = when (value) {
    1 -> stringResource(R.string.signal_nr_freq_low)
    2 -> stringResource(R.string.signal_nr_freq_mid)
    3 -> stringResource(R.string.signal_nr_freq_high)
    4 -> stringResource(R.string.signal_nr_freq_mmwave)
    else -> stringResource(R.string.feature_signal_no_value)
}

@Composable
private fun formatBandwidthMhz(bandwidthKhz: Int?, placeholder: String): String {
    if (bandwidthKhz == null || bandwidthKhz <= 0) return placeholder
    val mhz = bandwidthKhz / 1000
    return stringResource(R.string.feature_signal_format_unit_mhz_value, mhz.toString())
}

private fun bandLabelFor(channel: PhysicalChannelConfig): String? {
    val band = channel.band ?: return null
    val prefix = when (channel.rat) {
        RatType.NR -> "n"
        RatType.LTE -> "B"
        else -> ""
    }
    return "$prefix$band"
}
