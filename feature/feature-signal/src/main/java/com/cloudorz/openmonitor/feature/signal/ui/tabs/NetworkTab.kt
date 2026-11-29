package com.cloudorz.openmonitor.feature.signal.ui.tabs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.ServingState
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import com.cloudorz.openmonitor.feature.signal.R
import com.cloudorz.openmonitor.feature.signal.ui.state.SignalHistory

/**
 * Top-level network tab. Dispatches to the RAT-specific renderer based on
 * the *active SIM's serving cell type* — never shows multiple RAT pages at
 * once, rather than fixed LTE/NR/GSM/WCDMA tabs, so the user sees only
 * the RAT their SIM is actually attached to.
 *
 * When the serving cell is a *fallback* (searching / unregistered / no-SIM —
 * see [ServingState]), the cell still carries a RAT type and signal, so it
 * dispatches to the matching RAT tab; a status banner is shown above it so
 * the measured signal isn't mistaken for an attached cell.
 */
@Composable
fun NetworkTab(
    serving: Cell?,
    neighbors: List<Cell>,
    history: SignalHistory,
    servingState: ServingState,
    fromFallback: Boolean,
    modifier: Modifier = Modifier,
    augmentation: TelephonyAugmentation? = null,
    capability: SourceCapability? = null,
) {
    Column(modifier = modifier.fillMaxSize()) {
        // Only banner a fallback that actually carries a measurement — an
        // empty (UNKNOWN / no-signal) slot falls through to the centered
        // placeholder below instead of a contradictory "measured signal" strip.
        if (fromFallback && serving?.hasSignal() == true) {
            ServingStatusBanner(servingState)
        }
        val contentModifier = Modifier.weight(1f).fillMaxSize()
        when (val type = serving?.type) {
            "NR" -> NrTab(
                serving = serving,
                neighbors = neighbors.filter { it.type == "NR" },
                history = history,
                modifier = contentModifier,
                augmentation = augmentation,
                capability = capability,
            )
            "LTE" -> LteTab(
                serving = serving,
                neighbors = neighbors.filter { it.type == "LTE" },
                history = history,
                modifier = contentModifier,
                augmentation = augmentation,
                capability = capability,
            )
            "GSM" -> GsmTab(
                serving = serving,
                neighbors = neighbors.filter { it.type == "GSM" },
                modifier = contentModifier,
            )
            "WCDMA", "TDSCDMA" -> WcdmaTab(
                serving = serving,
                neighbors = neighbors.filter { it.type == "WCDMA" || it.type == "TDSCDMA" },
                modifier = contentModifier,
            )
            null -> ServiceStatusState(contentModifier, servingState)
            else -> UnknownRatState(contentModifier, ratLabel = type)
        }
    }
}

/**
 * Thin status strip shown above the RAT content when the displayed signal is
 * a measurement rather than an attached serving cell. Tertiary tone so it
 * reads as informational, not an error.
 */
@Composable
private fun ServingStatusBanner(state: ServingState) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(servingStatusTitleRes(state)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.feature_signal_serving_status_banner),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Centered placeholder for the genuine no-signal case, labeled by state. */
@Composable
private fun ServiceStatusState(modifier: Modifier, state: ServingState) {
    Box(modifier = modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(servingStatusTitleRes(state)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.feature_signal_network_no_service_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun servingStatusTitleRes(state: ServingState): Int = when (state) {
    ServingState.SEARCHING -> R.string.feature_signal_serving_status_searching
    ServingState.NO_SIM -> R.string.feature_signal_serving_status_no_sim
    ServingState.POWER_OFF -> R.string.feature_signal_serving_status_airplane
    ServingState.EMERGENCY -> R.string.feature_signal_serving_status_emergency
    ServingState.REGISTERED -> R.string.feature_signal_serving_status_unregistered
    ServingState.UNKNOWN -> R.string.feature_signal_network_no_service_title
}

@Composable
private fun UnknownRatState(modifier: Modifier, ratLabel: String) {
    Box(modifier = modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.feature_signal_network_unknown_rat, ratLabel),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
