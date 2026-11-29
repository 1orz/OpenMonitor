package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Fixed-column data grid with an optional header row. Each cell is a
 * [Text]; default weights are `{4, 3, 3, 3, 3, 3}`. Used for serving + neighbor cell tables
 * and antenna measurement rows on the LTE/NR/GSM/WCDMA tabs.
 */
@Composable
fun CsvFormTable(
    headers: List<String>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier,
    columnWeights: List<Float> = defaultWeights(headers.size),
    showDivider: Boolean = true,
    fontSize: TextUnit = 12.sp,
    cellHorizontalPadding: Dp = 6.dp,
    cellVerticalPadding: Dp = 6.dp,
) {
    if (headers.isEmpty() && rows.isEmpty()) return
    val weights = if (columnWeights.size == headers.size && headers.isNotEmpty()) {
        columnWeights
    } else if (rows.isNotEmpty() && columnWeights.size != rows[0].size) {
        defaultWeights(rows[0].size)
    } else {
        columnWeights
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (headers.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(
                            horizontal = cellHorizontalPadding,
                            vertical = cellVerticalPadding,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    headers.forEachIndexed { i, header ->
                        // Headers must stay single-line: "NRARFCN" / "SS-RSRP"
                        // are technical tokens that lose meaning when wrapped
                        // mid-word ("NRARFC \n N"). One step smaller font +
                        // softWrap=false keeps everything on one row even on
                        // narrow 6-column NR layouts.
                        Text(
                            text = header,
                            modifier = Modifier.weight(weights.getOrElse(i) { 1f }),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            fontSize = (fontSize.value - 1f).coerceAtLeast(9f).sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Visible,
                        )
                    }
                }
                if (showDivider) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                }
            }
            rows.forEachIndexed { rowIndex, row ->
                val rowBg = if (rowIndex % 2 == 0) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    MaterialTheme.colorScheme.surface
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(rowBg)
                        .padding(
                            horizontal = cellHorizontalPadding,
                            vertical = cellVerticalPadding,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    row.forEachIndexed { colIndex, cell ->
                        Text(
                            text = cell,
                            modifier = Modifier.weight(weights.getOrElse(colIndex) { 1f }),
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = fontSize,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

private fun defaultWeights(columns: Int): List<Float> = when (columns) {
    0 -> emptyList()
    1 -> listOf(1f)
    2 -> listOf(1f, 1f)
    3 -> listOf(1.2f, 1f, 1f)
    4 -> listOf(1.2f, 1f, 1f, 1f)
    5 -> listOf(1.2f, 1f, 1f, 1f, 1f)
    6 -> listOf(1.3f, 1f, 1f, 1f, 1f, 1f)
    else -> List(columns) { if (it == 0) 1.3f else 1f }
}
