package com.cloudorz.openmonitor.feature.events.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.model.events.CellularEvent
import com.cloudorz.openmonitor.core.model.events.EventOutcome
import com.cloudorz.openmonitor.core.ui.hapticClickable
import com.cloudorz.openmonitor.feature.events.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One row in the events list. Single-line, dense layout (~36 dp tall):
 *
 *   ┌────────────────────────────────────────────────────────────┐
 *   │ [M] 12:34:56.789  Attach reject (#15 No suitable cells)    │
 *   └────────────────────────────────────────────────────────────┘
 *
 * Elements, left to right:
 *   * "M" mock badge — only rendered when `event.isMock`.
 *   * Timestamp HH:mm:ss.SSS in monospace, secondary colour.
 *   * Summary text — fills remaining width, ellipsised on overflow.
 *     Coloured by outcome (success → primary / green-ish, failure →
 *     error / red, in-progress → onSurface default).
 *
 * Tap dispatches to [onClick] which the parent uses to open the detail
 * sheet.
 */
@Composable
fun EventRow(
    event: CellularEvent,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // HH:mm:ss.SSS — modem transitions can land within a few ms of each
    // other, so millisecond precision is needed to keep rows ordered
    // visually as well as by index.
    val timeLabel = remember(event.timestampMs) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(event.timestampMs))
    }

    val summaryColor = when (event.outcome) {
        // Material doesn't have a built-in "success" role; primary acts
        // as the positive accent under Material Kolor (typically green-
        // adjacent), matching the convention used by the SignalingRow
        // direction arrow.
        EventOutcome.SUCCESS -> MaterialTheme.colorScheme.primary
        EventOutcome.FAILURE -> MaterialTheme.colorScheme.error
        EventOutcome.IN_PROGRESS -> MaterialTheme.colorScheme.onSurface
    }
    val placeholder = stringResourceOrEmpty(R.string.feature_events_row_unknown_kind)
    val summary = event.summary.ifBlank { placeholder }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .hapticClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (event.isMock) MockBadge()
        Text(
            text = timeLabel,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = summary,
            fontSize = 12.sp,
            color = summaryColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
    HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
}

/**
 * Tiny "M" chip used to flag rows whose source is the daemon's
 * synthesised fixture stream. Real-modem rows render no badge.
 *
 * Sized to align inline with the timestamp run. Tertiary container
 * keeps it visually distinct from the (already coloured) summary text
 * without competing for the eye.
 */
@Composable
private fun MockBadge() {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.tertiary)
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "M",
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onTertiary,
        )
    }
}

/**
 * Resolve a string resource, returning `""` when the id is 0. Mirrors
 * the `androidx.compose.ui.res.stringResource` API but lets us pre-
 * compute the fallback string before entering the row's main `Row`
 * body, which is otherwise picky about `@Composable` ordering when
 * the value depends on a conditional badge.
 */
@Composable
private fun stringResourceOrEmpty(id: Int): String =
    if (id == 0) "" else androidx.compose.ui.res.stringResource(id)
