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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Key/value table: a vertical list of
 * (key, value) pairs with alternating row backgrounds and configurable
 * column weights. Wraps every row in the same surface so the table reads
 * as a single rounded card under the [MonitorSectionHeader].
 */
@Composable
fun KeyValueTable(
    items: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
    keyWeight: Float = 3f,
    valueWeight: Float = 2f,
    fontSize: TextUnit = 13.sp,
    rowVerticalPadding: Dp = 6.dp,
    rowHorizontalPadding: Dp = 12.dp,
) {
    if (items.isEmpty()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, (key, value) ->
                val rowBg = if (index % 2 == 0) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    MaterialTheme.colorScheme.surface
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(rowBg)
                        .padding(
                            horizontal = rowHorizontalPadding,
                            vertical = rowVerticalPadding,
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = key,
                        modifier = Modifier.weight(keyWeight),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = fontSize,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Start,
                    )
                    Text(
                        text = value,
                        modifier = Modifier.weight(valueWeight),
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = fontSize,
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }
}

/**
 * Convenience wrapper that places a [MonitorSectionHeader] on top of a
 * [KeyValueTable]. The two share the same modifier surface so they line
 * up visually as a single segmented card.
 */
@Composable
fun KeyValueSection(
    title: String,
    items: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))) {
        MonitorSectionHeader(title = title)
        KeyValueTable(items = items)
    }
}
