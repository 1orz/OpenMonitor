package com.cloudorz.openmonitor.feature.events.ui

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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.events.CellularEvent
import com.cloudorz.openmonitor.core.model.events.EventOutcome
import com.cloudorz.openmonitor.feature.events.R
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Detail body rendered inside the modal bottom sheet when a row is
 * tapped. Shows event metadata (timestamp / RAT / category / outcome /
 * kind), the human-readable summary, and the structured `details` bag
 * rendered as key/value rows. Kept inline rather than as a route because
 * the event ring is volatile — pushing a route key with an in-memory
 * ID risks the event being evicted before the navigation transition
 * completes.
 */
@Composable
fun EventDetailScreen(
    event: CellularEvent,
    modifier: Modifier = Modifier,
) {
    val timeLabel = remember(event.timestampMs) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(event.timestampMs))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Headline summary.
        Text(
            text = event.summary.ifBlank { stringResource(R.string.feature_events_row_unknown_kind) },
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

        Text(
            text = stringResource(R.string.feature_events_detail_header_meta),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DetailRow(
            label = stringResource(R.string.feature_events_field_timestamp),
            value = timeLabel,
        )
        DetailRow(
            label = stringResource(R.string.feature_events_field_rat),
            value = event.rat.displayLabel,
        )
        DetailRow(
            label = stringResource(R.string.feature_events_field_category),
            value = event.category.name,
        )
        DetailRow(
            label = stringResource(R.string.feature_events_field_outcome),
            value = outcomeLabel(event.outcome),
        )
        DetailRow(
            label = stringResource(R.string.feature_events_field_kind),
            value = event.kind.wireName,
        )

        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        )

        Text(
            text = stringResource(R.string.feature_events_detail_header_details),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (event.details.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.feature_events_detail_no_details),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
        } else {
            // Flatten the JsonObject into key/value rows. Nested objects /
            // arrays are rendered as their canonical JSON serialisation so
            // the panel always shows *something*; if we grow real schemas
            // this is the spot to swap in a recursive IeTreeView-style
            // composable.
            for ((k, v) in event.details) {
                DetailRow(label = k, value = renderJsonValue(v))
            }
        }
    }
}

@Composable
private fun outcomeLabel(outcome: EventOutcome): String = when (outcome) {
    EventOutcome.SUCCESS -> stringResource(R.string.feature_events_outcome_success)
    EventOutcome.FAILURE -> stringResource(R.string.feature_events_outcome_failure)
    EventOutcome.IN_PROGRESS -> stringResource(R.string.feature_events_outcome_in_progress)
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

/**
 * Render a JsonElement for the details-table value column. Primitives
 * lose their quotes (`"foo"` → `foo`) so users don't see Rust's serde
 * formatting; objects / arrays keep the canonical JSON so they're at
 * least readable until the panel grows a real tree view.
 */
private fun renderJsonValue(value: JsonElement): String = when (value) {
    is JsonNull -> "null"
    is JsonPrimitive -> if (value.isString) value.content else value.toString()
    is JsonObject -> value.toString()
    is JsonArray -> value.toString()
}
