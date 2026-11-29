package com.cloudorz.openmonitor.feature.signaling.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import com.cloudorz.openmonitor.feature.signaling.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Inline detail view rendered when a row is tapped. Shows the header
 * metadata (timestamp / direction / channel / log code) plus the
 * IE-tree placeholder + hex dump. Kept inline rather than as a separate
 * route because the message ring is volatile — pushing a route key with
 * an in-memory message ID risks the message being evicted before the
 * navigation transition completes.
 */
@Composable
fun SignalingDetailScreen(
    message: SignalingMessage,
    modifier: Modifier = Modifier,
) {
    val timeLabel = remember(message.timestamp) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(message.timestamp))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Headline: message name (or hex placeholder when decode is absent).
        val titleFallback = stringResource(R.string.feature_signaling_row_pdu_placeholder)
        Text(
            text = message.messageName ?: titleFallback,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = timeLabel,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        )

        DetailRow(label = stringResource(R.string.feature_signaling_field_channel), value = message.channel.displayName)
        DetailRow(label = stringResource(R.string.feature_signaling_field_direction), value = message.direction.name)
        DetailRow(label = stringResource(R.string.feature_signaling_field_rat), value = message.rat.displayLabel)
        DetailRow(
            label = stringResource(R.string.feature_signaling_field_log_code),
            value = message.logCodeHex + " · " + message.logCodeName,
        )
        DetailRow(label = stringResource(R.string.feature_signaling_field_pci), value = message.cell.pci.toString())
        // ARFCN heading is RAT-conditional — LTE/NR call it differently but
        // the cell ID body holds an integer either way, so we pick the
        // EARFCN / ARFCN label based on the RAT chip.
        val arfcnLabel = when (message.rat.name) {
            "LTE" -> stringResource(R.string.feature_signaling_field_earfcn)
            else -> stringResource(R.string.feature_signaling_field_arfcn)
        }
        DetailRow(label = arfcnLabel, value = message.cell.arfcn.toString())
        DetailRow(
            label = stringResource(R.string.feature_signaling_field_pdu_bytes),
            value = message.pduLengthBytes.toString(),
        )

        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        )

        IeTreeView(
            pduHex = message.pduHex,
            decodedJson = message.decodedJson,
            isSipText = message.channel == RrcChannel.IMS,
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.6f),
        )
    }
}
