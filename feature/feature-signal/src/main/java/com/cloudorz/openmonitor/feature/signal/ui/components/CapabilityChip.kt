package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.feature.signal.R

/**
 * Compact three-state chip that summarizes whether a specific cellular
 * field is filled by the current data source. Rendered inline next to
 * field rows on the diagnostics tab and as a trailing decorator on
 * locked-but-supported rows in LTE / NR / Device tabs.
 */
@Composable
fun CapabilityChip(
    status: FieldStatus,
    modifier: Modifier = Modifier,
) {
    val tone = chipTone(status)
    val label = chipLabel(status)
    val description = stringResource(R.string.signal_diag_chip_cd, label)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(tone.background)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .semantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = when (status) {
                FieldStatus.Available -> Icons.Filled.Check
                is FieldStatus.LockedByMode -> Icons.Filled.Lock
                is FieldStatus.Unsupported -> Icons.Filled.Block
            },
            contentDescription = null,
            tint = tone.foreground,
            modifier = Modifier.padding(end = 0.dp),
        )
        Text(
            text = label,
            color = tone.foreground,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

private data class ChipTone(val background: Color, val foreground: Color)

@Composable
private fun chipTone(status: FieldStatus): ChipTone = when (status) {
    FieldStatus.Available -> ChipTone(
        background = MaterialTheme.colorScheme.tertiaryContainer,
        foreground = MaterialTheme.colorScheme.onTertiaryContainer,
    )
    is FieldStatus.LockedByMode -> ChipTone(
        background = MaterialTheme.colorScheme.secondaryContainer,
        foreground = MaterialTheme.colorScheme.onSecondaryContainer,
    )
    is FieldStatus.Unsupported -> ChipTone(
        background = MaterialTheme.colorScheme.surfaceVariant,
        foreground = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun chipLabel(status: FieldStatus): String = when (status) {
    FieldStatus.Available -> stringResource(R.string.signal_status_available)
    is FieldStatus.LockedByMode -> stringResource(
        R.string.signal_status_locked_template,
        modeDisplayName(status.requiredMode),
    )
    is FieldStatus.Unsupported -> stringResource(status.reasonRes)
}

@Composable
internal fun modeDisplayName(mode: PrivilegeMode): String = when (mode) {
    PrivilegeMode.BASIC -> stringResource(R.string.signal_mode_basic)
    PrivilegeMode.ADB -> stringResource(R.string.signal_mode_adb)
    PrivilegeMode.SHIZUKU -> stringResource(R.string.signal_mode_shizuku)
    PrivilegeMode.ROOT -> stringResource(R.string.signal_mode_root)
}
