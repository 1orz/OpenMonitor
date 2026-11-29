package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.feature.signal.R

/**
 * Compact info chip that surfaces the current privilege [mode] plus the
 * fraction of v1-scoped fields the [capability] matrix says are reachable
 * from that mode (e.g. "Shizuku · 67% fields available"). Renders at the
 * top of the Overview tab so the user always sees how deep the data
 * collection is currently going without having to dig into the
 * Diagnostics tab.
 *
 * Note: this is a static display chip. Switching modes still goes
 * through the standard PermissionGuideScreen path on app startup —
 * routing back into it from a feature mid-session would need a deeper
 * NavDisplay refactor that's out of scope for the v1 polish pass.
 */
@Composable
fun ModeBadge(
    mode: PrivilegeMode,
    capability: SourceCapability?,
    modifier: Modifier = Modifier,
) {
    val modeName = when (mode) {
        PrivilegeMode.BASIC -> stringResource(R.string.signal_mode_basic)
        PrivilegeMode.ADB -> stringResource(R.string.signal_mode_adb)
        PrivilegeMode.SHIZUKU -> stringResource(R.string.signal_mode_shizuku)
        PrivilegeMode.ROOT -> stringResource(R.string.signal_mode_root)
    }
    val pct = capability.coveragePct()
    val coverage = stringResource(R.string.signal_mode_coverage_pct, pct)
    val cd = stringResource(R.string.signal_mode_badge_cd, modeName, pct)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = cd },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = modeName,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = "·",
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.55f),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = coverage,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** Percentage of v1-scoped capability flags currently true. Phase-3
 *  ([SourceCapability.canReadModemDiag]) and Phase-4 ([canLockBand])
 *  flags are excluded so a fully-rooted user reads 100 %, not 83 %. */
private fun SourceCapability?.coveragePct(): Int {
    if (this == null) return 0
    val v1 = listOf(
        canReadServingCells,
        canReadNeighbors,
        canReadNrFrequencyRange,
        canReadCarrierAggregationMatrix,
        canReadEndcStatus,
        canReadFullServiceState,
        canReadImeiPerSlot,
        canReadBasebandVersion,
        canReadVolteStatus,
        canSetPreferredNetworkType,
    )
    return v1.count { it } * 100 / v1.size
}
