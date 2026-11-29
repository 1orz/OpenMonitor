package com.cloudorz.openmonitor.feature.signal.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.feature.events.ui.EventsScreen
import com.cloudorz.openmonitor.feature.signal.R
import com.cloudorz.openmonitor.feature.signal.ui.components.SignalPermissionBanner
import com.cloudorz.openmonitor.feature.signal.ui.components.SimSelector
import com.cloudorz.openmonitor.feature.signal.ui.tabs.NetworkTab
import com.cloudorz.openmonitor.feature.signal.ui.tabs.OverviewTab
import com.cloudorz.openmonitor.feature.signal.vm.SignalViewModel
import com.cloudorz.openmonitor.feature.signaling.ui.SignalingScreen
import kotlinx.coroutines.launch

/**
 * Sub-tabs hosted inside the Cellular Signal feature. Signaling and
 * Events used to be separate top-level routes; they were folded in here
 * so the user picks SIM + drills into device / network / signaling /
 * events without leaving the page.
 */
private enum class SignalTab(@param:StringRes val titleRes: Int) {
    OVERVIEW(R.string.feature_signal_tab_overview),
    NETWORK(R.string.feature_signal_tab_network),
    SIGNALING(R.string.feature_signal_tab_signaling),
    EVENTS(R.string.feature_signal_tab_events),
}

/**
 * Cellular Signal screen — root of the feature.
 *
 * Layout, top to bottom (excluding the host activity's TopAppBar, which
 * we drive via [onProvideTopBarActions] and [onProvideTitle]):
 *
 *   ┌──────────────────────────────────────────────┐
 *   │ Permission banner (only when missing)         │
 *   ├──────────────────────────────────────────────┤
 *   │ [Device] [Network] [Signaling] [Events]      │  primary tab row
 *   ├──────────────────────────────────────────────┤
 *   │  …current tab body (HorizontalPager)…        │
 *   └──────────────────────────────────────────────┘
 *
 * The SIM selector lives in the host activity's TopAppBar `actions`
 * slot, fed by [onProvideTopBarActions]. The title also lives in the
 * host TopAppBar and is driven by [onProvideTitle], using the selected
 * slot's RAT label (e.g. "NR5G", "LTE", "WCDMA", "GSM", "—").
 */
@Composable
fun SignalScreen(
    viewModel: SignalViewModel = hiltViewModel(),
    onProvideTopBarActions: (@Composable () -> Unit) -> Unit = {},
    onProvideTitle: (String) -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState(pageCount = { SignalTab.entries.size })
    val coroutineScope = rememberCoroutineScope()
    val view = LocalView.current

    // The host TopAppBar title is intentionally STATIC ("Cellular
    // Network" / "蜂窝网络") — it does NOT track the selected slot's
    // RAT. The Network tab's own label tracks the RAT so the user can
    // still see at a glance whether they're on LTE / NR5G. Keeping the
    // section header fixed avoids the disorienting effect of the
    // top-of-screen text jumping every time the modem hands over.
    val sectionTitle = stringResource(R.string.feature_signal_section_title)
    val noValue = stringResource(R.string.feature_signal_no_value)
    val titleLabel = ratTitleFor(state.selectedSlot, fallback = noValue)
    LaunchedEffect(sectionTitle) { onProvideTitle(sectionTitle) }
    DisposableEffect(Unit) {
        onDispose {
            // Hand the title back to the host so it can restore its
            // own default when the user navigates out of the section.
            onProvideTitle("")
        }
    }

    // Provide the compact SIM selector to the host TopAppBar actions
    // slot. We re-publish on every recomposition so the chip row
    // re-renders when the slot list grows / shrinks (eject + insert).
    LaunchedEffect(state.snapshot.slots, state.selectedSlotIndex) {
        onProvideTopBarActions {
            SimSelector(
                slots = state.snapshot.slots,
                selectedIndex = state.selectedSlotIndex,
                onSelect = { viewModel.selectSlot(it) },
                compact = true,
            )
        }
    }
    DisposableEffect(Unit) { onDispose { onProvideTopBarActions {} } }

    Column(modifier = Modifier.fillMaxSize()) {
        SignalPermissionBanner()
        val networkTabFallback = stringResource(R.string.feature_signal_tab_network)
        PrimaryTabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.primary,
        ) {
            SignalTab.entries.forEachIndexed { index, tab ->
                // Network tab: show the selected slot's active RAT (NR5G / LTE / WCDMA / ...)
                // instead of the generic "Network" word — the user reads the page already
                // knowing it's network info, so the tag is more useful than the category.
                // Falls back to the static label when there's no service yet.
                val label = if (tab == SignalTab.NETWORK && titleLabel != noValue) {
                    titleLabel
                } else if (tab == SignalTab.NETWORK) {
                    networkTabFallback
                } else {
                    stringResource(tab.titleRes)
                }
                Tab(
                    selected = pagerState.currentPage == index,
                    onClick = {
                        view.hapticClick()
                        coroutineScope.launch { pagerState.animateScrollToPage(index) }
                    },
                    text = {
                        Text(
                            text = label,
                            fontWeight = if (pagerState.currentPage == index) FontWeight.Bold else FontWeight.Normal,
                        )
                    },
                )
            }
        }
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxSize()
                .weight(1f),
            beyondViewportPageCount = 1,
        ) { page ->
            when (SignalTab.entries[page]) {
                SignalTab.OVERVIEW -> OverviewTab(
                    slot = state.selectedSlot,
                    slotIndex = state.selectedSlotIndex,
                    slots = state.snapshot.slots,
                    baseband = state.snapshot.baseband,
                    capability = state.snapshot.capability,
                    accessMode = state.snapshot.accessMode,
                )
                SignalTab.NETWORK -> NetworkTab(
                    serving = state.selectedCell,
                    neighbors = state.selectedNeighbors,
                    history = state.history,
                    servingState = state.selectedSlot?.servingState
                        ?: com.cloudorz.openmonitor.core.model.signal.ServingState.UNKNOWN,
                    fromFallback = state.selectedSlot?.servingFromFallback == true,
                    augmentation = state.snapshot.augmentation,
                    capability = state.snapshot.capability,
                )
                // The Signaling and Events tabs reuse their own feature
                // composables verbatim. They were previously top-level
                // Features-grid entries; folding them in here keeps the
                // SIM selector + RAT title contextual to whatever the
                // user is reading.
                SignalTab.SIGNALING -> SignalingScreen()
                SignalTab.EVENTS -> EventsScreen()
            }
        }
    }
}

/**
 * Resolve the short RAT label shown in the host TopAppBar title for the
 * currently selected slot. Returns the [fallback] (typically `"—"`) when
 * the slot has no service or no RAT could be determined.
 */
private fun ratTitleFor(slot: Slot?, fallback: String): String {
    if (slot == null) return fallback
    val type = slot.cell.type ?: slot.datanet ?: slot.voicenet
    if (type.isNullOrBlank()) return fallback
    return when {
        // Normalise the AOSP datanet strings (LTE_CA, NR_NSA, etc.) into
        // short tags. NR_NSA is shown as NR5G because the UI doesn't
        // distinguish SA / NSA at this level.
        type.contains("NR", ignoreCase = true) -> "NR5G"
        type.contains("LTE", ignoreCase = true) -> "LTE"
        type.contains("WCDMA", ignoreCase = true) -> "WCDMA"
        type.contains("TDSCDMA", ignoreCase = true) -> "TDSCDMA"
        type.contains("GSM", ignoreCase = true) -> "GSM"
        type.contains("CDMA", ignoreCase = true) -> "CDMA"
        type.contains("EVDO", ignoreCase = true) -> "EVDO"
        else -> type
    }
}
