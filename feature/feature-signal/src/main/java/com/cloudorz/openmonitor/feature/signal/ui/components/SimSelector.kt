package com.cloudorz.openmonitor.feature.signal.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.signal.ServingState
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.feature.signal.R

/**
 * SIM picker. Renders one chip per active SIM. Single-SIM users see a
 * chip too — it doesn't switch anything but it surfaces which SIM the
 * data is being read from (operator + active RAT) without forcing a
 * detour through the SIM info tab. The chip is rendered selected and the
 * `onSelect` callback is wired but no-op'd by the caller in the single-SIM
 * case (selectedIndex stays at 0). Empty slot list (no SIM at all) hides
 * the row entirely.
 *
 * When [compact] is true (default false), the row drops its own padding
 * and the chip label collapses to just "SIM N" so it fits in a TopAppBar
 * `actions` slot. Use the compact variant for the in-TopBar SIM picker;
 * use the wide variant if you want operator + RAT inline (e.g. a body
 * header).
 */
@Composable
fun SimSelector(
    slots: List<Slot>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    if (slots.isEmpty()) return
    val view = LocalView.current
    val rowModifier = if (compact) {
        // No outer padding when rendered inside a TopAppBar actions
        // slot — the bar already pads its own edges. We also keep the
        // row at intrinsic width so the chips don't compete with the
        // bar's title for layout space.
        modifier.padding(end = 8.dp)
    } else {
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    }
    Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        slots.forEachIndexed { index, slot ->
            val selected = index == selectedIndex
            FilterChip(
                selected = selected,
                onClick = {
                    view.hapticClick()
                    onSelect(index)
                },
                label = {
                    Text(
                        text = chipLabel(index = index, slot = slot, compact = compact),
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            )
        }
    }
}

@Composable
private fun chipLabel(index: Int, slot: Slot, compact: Boolean): String {
    // No-SIM fallback slot: there is no physical SIM to number, so label the
    // chip "No SIM" rather than a misleading "SIM 1".
    if (slot.servingState == ServingState.NO_SIM) {
        return stringResource(R.string.feature_signal_sim_chip_no_sim)
    }
    val label = stringResource(R.string.feature_signal_sim_chip_n, index + 1)
    if (compact) {
        // TopAppBar variant — just "SIM 1" / "SIM 2". The operator and
        // RAT are surfaced separately via the dynamic title (RAT) and
        // the Network / Overview tab body (operator).
        return label
    }
    val operator = slot.netoperator ?: slot.simoperator
    val rat = ratLabel(slot)
    val parts = listOfNotNull(label, operator, rat).filter { it.isNotBlank() }
    return parts.joinToString(separator = " · ")
}

@Composable
private fun ratLabel(slot: Slot): String? {
    val type = slot.cell.type ?: slot.datanet ?: slot.voicenet
    if (type.isNullOrBlank()) return null
    // Normalise common AOSP datanet strings (LTE_CA, NR_NSA, etc.) to a
    // short tag so the chip stays compact.
    return when {
        type.contains("NR", ignoreCase = true) -> "NR"
        type.contains("LTE", ignoreCase = true) -> "LTE"
        type.contains("WCDMA", ignoreCase = true) -> "WCDMA"
        type.contains("TDSCDMA", ignoreCase = true) -> "TDSCDMA"
        type.contains("GSM", ignoreCase = true) -> "GSM"
        type.contains("CDMA", ignoreCase = true) -> "CDMA"
        type.contains("EVDO", ignoreCase = true) -> "EVDO"
        else -> type
    }
}

/** Minimal-padding contentPadding helper used by callers to space the row. */
val SimSelectorRowPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
