package com.cloudorz.openmonitor.feature.battery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.power.PowerRailReading
import com.cloudorz.openmonitor.core.ui.R

/** Rows shown before the list is cut off; ODPM can expose 15+ rails. */
private const val MAX_RAIL_ROWS = 12

/**
 * Per-subsystem / per-rail average power from the on-device power monitors
 * (`SystemHealthManager`, API 35+). Subsystem ("consumer") monitors are
 * preferred when the HAL provides them since they read like "GPU" /
 * "DISPLAY"; otherwise the raw rail names are shown.
 */
@Composable
fun PowerRailsCard(rails: List<PowerRailReading>, modifier: Modifier = Modifier) {
    val rows = remember(rails) {
        val subsystems = rails.filter { it.isSubsystem }
        (subsystems.ifEmpty { rails })
            .sortedByDescending { it.avgMilliwatts }
            .take(MAX_RAIL_ROWS)
    }
    val maxMw = rows.maxOfOrNull { it.avgMilliwatts }?.takeIf { it > 0.0 } ?: 1.0
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.basic_power_rails_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.basic_power_rails_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            rows.forEach { rail ->
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = rail.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(120.dp),
                    )
                    LinearProgressIndicator(
                        progress = { (rail.avgMilliwatts / maxMw).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = formatMilliwatts(rail.avgMilliwatts),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.width(64.dp),
                    )
                }
            }
        }
    }
}

private fun formatMilliwatts(mw: Double): String =
    if (mw >= 1000.0) "%.2f W".format(mw / 1000.0) else "%.0f mW".format(mw)
