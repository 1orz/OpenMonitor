package com.cloudorz.openmonitor.feature.signal.ui.tabs

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.data.diag.DiagBandCaps
import com.cloudorz.openmonitor.core.data.diag.DiagCellLocation
import com.cloudorz.openmonitor.core.data.diag.DiagLteCphyCa
import com.cloudorz.openmonitor.core.data.diag.DiagOperatingMode
import com.cloudorz.openmonitor.core.data.diag.DiagRfBandInfo
import com.cloudorz.openmonitor.core.data.diag.DiagRxChain
import com.cloudorz.openmonitor.core.data.diag.DiagSignalInfo
import com.cloudorz.openmonitor.core.data.diag.DiagSysInfo
import com.cloudorz.openmonitor.core.data.diag.DiagTxRxInfo
import com.cloudorz.openmonitor.core.model.signal.BasebandAugmentation
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.feature.signal.R
import com.cloudorz.openmonitor.feature.signal.ui.components.FieldStatus
import com.cloudorz.openmonitor.feature.signal.ui.components.ModeBadge
import com.cloudorz.openmonitor.feature.signal.ui.components.deriveFieldStatus
import com.cloudorz.openmonitor.feature.signal.ui.diag.RealtimeDiagState
import com.cloudorz.openmonitor.feature.signal.ui.diag.RealtimeDiagViewModel

/**
 * Overview tab — RF / modem signal status, single page that supersedes the
 * old Device + SIM + Modem trio. Combines daemon-direct AF_QIPCRTR data
 * (modem-side, requires Snapdragon + root/Shizuku) with Telephony-API
 * Slot data so the tab degrades gracefully on devices where DIAG is
 * unavailable.
 *
 * Card order, top-to-bottom:
 *   1. DiagStatusCard       — DIAG session reachability (folded when daemon offline)
 *   2. ServingNetworkCard   — operator + PLMN + RAT mode (DIAG → Slot fallback)
 *   3. ServingCellCard      — NR5G + LTE serving cell details (DIAG only)
 *   4. RfBandCard           — band/channel per RAT + LTE CA active
 *   5. RxChainCard          — Rx0..Rx3 split (the modem-only differentiator)
 *   6. BandCapsCard         — supported LTE+NR refarmable + NR5G FR1 lists
 *   7. ModemIdentityCard    — baseband version + operating mode + IMS
 */
@Composable
fun OverviewTab(
    slot: Slot?,
    slotIndex: Int,
    slots: List<Slot>,
    baseband: BasebandAugmentation?,
    capability: SourceCapability?,
    accessMode: PrivilegeMode,
    viewModel: RealtimeDiagViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        viewModel.start()
        onDispose { viewModel.stop() }
    }

    // Daemon DIAG always reports the modem's CURRENT camped service (one
    // slot at a time on dual-SIM modems). Only show DIAG-side cards when
    // the user-selected slot matches the modem's camped slot, otherwise
    // we'd be mixing operator/PLMN/signal across SIMs (e.g. user picks
    // SIM 2 China Unicom but the modem is camped on SIM 1 China Mobile).
    val diagBelongsToSlot = matchesSlot(state, slot)

    // "Connecting" window: status() is still being retried (no result yet,
    // no hard error). Show a skeleton instead of an empty/streaming page.
    val connecting = state.status == null && !state.statusError

    // After status lands we hold the skeleton one more beat until the first
    // DIAG NAS snapshot (signal / sys / cell) arrives — those land together in
    // a single later update. Without this the DIAG cards inflate mid-list and
    // shove the cards below them, which reads as "expanding from the middle".
    // Bounded: initialNasFetch always sets signalInfo or signalInfoErr, so it
    // clears within one fetch cycle even when the modem returns nothing.
    val awaitingFirstNas = !connecting &&
        state.status?.nasAvailable == true &&
        !state.statusError &&
        state.signalInfo == null &&
        state.sysInfo == null &&
        state.cellLocation == null &&
        !state.signalInfoErr

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "mode") {
            ModeBadge(mode = accessMode, capability = capability, modifier = Modifier.animateItem())
        }

        if (connecting || awaitingFirstNas) {
            items(count = 4, key = { "skeleton_$it" }) { DeviceSkeletonCard(Modifier.animateItem()) }
            return@LazyColumn
        }

        // Only surface a status card when DIAG is unreachable; when it works
        // the diagnostic ✓/— rows are noise, so the list stays clean.
        if (state.statusError) {
            item(key = "diag_unavailable") { DiagUnavailableNote(Modifier.animateItem()) }
        }

        item(key = "serving_network") {
            ServingNetworkCard(
                state = state,
                slot = slot,
                slotIndex = slotIndex,
                multiSim = slots.size > 1,
                diagBelongsToSlot = diagBelongsToSlot,
                modifier = Modifier.animateItem(),
            )
        }

        if (state.status?.nasAvailable == true && diagBelongsToSlot) {
            item(key = "signal") {
                SignalCard(
                    info = state.signalInfo,
                    lastUpdateMs = state.lastSignalUpdateMs,
                    modifier = Modifier.animateItem(),
                )
            }
            item(key = "serving_cell") {
                ServingCellCard(
                    sysInfo = state.sysInfo,
                    cellLocation = state.cellLocation,
                    modifier = Modifier.animateItem(),
                )
            }
            item(key = "rf_band") {
                RfBandCard(rfBand = state.rfBandInfo, ca = state.lteCphyCa, modifier = Modifier.animateItem())
            }
            item(key = "rx_chain") { RxChainCard(txRx = state.txRxInfo, modifier = Modifier.animateItem()) }
        }

        if (state.status?.dmsAvailable == true || baseband != null) {
            item(key = "band_caps") { BandCapsCard(caps = state.bandCaps, modifier = Modifier.animateItem()) }
            item(key = "modem_identity") {
                ModemIdentityCard(
                    operatingMode = state.operatingMode,
                    diagBaseband = state.deviceRev?.basebandVersion,
                    baseband = baseband,
                    capability = capability,
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

/** True when the modem's currently camped PLMN matches the user-selected
 *  slot's home PLMN — only then is it safe to render DIAG-side cards as
 *  belonging to that slot. Returns true if either side is missing
 *  (degrades to "show what we have" on devices without daemon DIAG). */
private fun matchesSlot(state: RealtimeDiagState, slot: Slot?): Boolean {
    val diag = state.sysInfo?.servingPlmn
        ?: state.cellLocation?.servingPlmnAscii
    val slotMcc = slot?.mcc
    val slotMnc = slot?.mnc
    if (diag == null || slotMcc == null || slotMnc == null) return true
    return normalisePlmn(diag) == "$slotMcc${slotMnc.padStart(2, '0')}".take(6)
}

private fun normalisePlmn(s: String): String =
    s.filter { it.isDigit() }.take(6)

// ── Card: DIAG unavailable note (only shown on hard error) ──────────────

@Composable
private fun DiagUnavailableNote(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_status_title))
            Text(
                text = stringResource(R.string.feature_signal_diag_status_unavailable),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

// ── Card: Serving network (DIAG → Slot fallback) ────────────────────────

@Composable
private fun ServingNetworkCard(
    state: RealtimeDiagState,
    slot: Slot?,
    slotIndex: Int,
    multiSim: Boolean,
    diagBelongsToSlot: Boolean,
    modifier: Modifier = Modifier,
) {
    // Operator / PLMN priority depends on whether DIAG (modem-side, single
    // active slot) matches the user-selected slot. When it does, prefer
    // DIAG (canonical strings, leading-zero PLMN). When it doesn't, fall
    // back to per-slot Telephony API data so we don't surface the
    // primary slot's identity under a different SIM chip.
    val operator = if (diagBelongsToSlot) {
        state.operatorName ?: slot?.netoperator ?: slot?.simoperator
    } else {
        slot?.netoperator ?: slot?.simoperator
    }
    val plmn = if (diagBelongsToSlot) {
        state.sysInfo?.servingPlmn
            ?: state.cellLocation?.servingPlmnAscii
            ?: slotPlmn(slot)
    } else {
        slotPlmn(slot)
    }
    val mode = networkModeText(state, slot, diagBelongsToSlot)

    if (operator == null && plmn == null && mode == null && slot == null) return

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_serving_network_title))
            if (multiSim) {
                KeyValue(
                    stringResource(R.string.feature_signal_section_sim_n, slotIndex + 1),
                    slot?.let {
                        listOfNotNull(it.simoperator, it.netoperator)
                            .firstOrNull { s -> s.isNotBlank() } ?: ""
                    } ?: "",
                )
            }
            operator?.let { KeyValue(stringResource(R.string.feature_signal_diag_field_operator_name), it) }
            plmn?.let { KeyValue(stringResource(R.string.feature_signal_diag_field_plmn), it) }
            mode?.let { KeyValue(stringResource(R.string.feature_signal_diag_field_network_mode), it) }
            slot?.datanet?.takeIf { it.isNotBlank() }?.let {
                KeyValue(stringResource(R.string.feature_signal_sim_key_data_net), it)
            }
            slot?.voicenet?.takeIf { it.isNotBlank() }?.let {
                KeyValue(stringResource(R.string.feature_signal_sim_key_voice_net), it)
            }
        }
    }
}

private fun slotPlmn(slot: Slot?): String? = listOfNotNull(slot?.mcc, slot?.mnc)
    .takeIf { it.isNotEmpty() }
    ?.joinToString("/")

private fun networkModeText(
    state: RealtimeDiagState,
    slot: Slot?,
    diagBelongsToSlot: Boolean,
): String? = when {
    diagBelongsToSlot && state.sysInfo?.isNr5gSa == true -> "NR5G SA"
    diagBelongsToSlot && state.sysInfo?.isEndcNsa == true -> "EN-DC NSA"
    diagBelongsToSlot && state.sysInfo?.lteSrvStatus == 2 -> "LTE"
    !slot?.datanet.isNullOrBlank() -> slot.datanet
    else -> null
}

// ── Card: Live signal (per-RAT) ─────────────────────────────────────────

@Composable
private fun SignalCard(info: DiagSignalInfo?, lastUpdateMs: Long, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_signal_title))

            when {
                info == null -> Text(
                    text = stringResource(R.string.feature_signal_diag_signal_loading),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                info.isEmpty() -> Text(
                    text = stringResource(R.string.feature_signal_diag_signal_no_service),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> {
                    info.nr5g?.let {
                        Subtitle("NR5G")
                        it.rsrpDbm?.let { v -> KeyValue("RSRP", "$v dBm") }
                        it.snr0p1db?.let { v -> KeyValue("SS-SINR", "%.1f dB".format(v / 10.0)) }
                        info.nr5gExtRsrq0p5db?.let { v -> KeyValue("RSRQ", "%.1f dB".format(v * 0.5)) }
                    }
                    info.lte?.let {
                        Subtitle("LTE")
                        it.rsrpDbm?.let { v -> KeyValue("RSRP", "$v dBm") }
                        it.rsrqDb?.let { v -> KeyValue("RSRQ", "$v dB") }
                        it.rssiDbm?.let { v -> KeyValue("RSSI", "$v dBm") }
                        it.snr0p1db?.let { v -> KeyValue("SNR", "%.1f dB".format(v / 10.0)) }
                    }
                    info.gsmRssiDbm?.let {
                        Subtitle("GSM")
                        KeyValue("RSSI", "$it dBm")
                    }
                    info.wcdma?.let {
                        Subtitle("WCDMA")
                        it.rssiDbm?.let { v -> KeyValue("RSSI", "$v dBm") }
                        // QMI reports Ec/Io in negative 0.5 dB steps (raw 14 = -7.0 dB).
                        it.ecio0p5dbNeg?.let { v -> KeyValue("Ec/Io", "%.1f dB".format(-v * 0.5)) }
                    }
                }
            }

            if (lastUpdateMs > 0) {
                val ago = ((System.currentTimeMillis() - lastUpdateMs) / 1000.0).coerceAtLeast(0.0)
                Text(
                    text = stringResource(R.string.feature_signal_diag_signal_last_update_template).format(ago),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ── Card: Serving cell (NR5G + LTE) ─────────────────────────────────────

@Composable
private fun ServingCellCard(
    sysInfo: DiagSysInfo?,
    cellLocation: DiagCellLocation?,
    modifier: Modifier = Modifier,
) {
    val nr = cellLocation?.nr5gServing
    val lte = cellLocation?.lteServing
    if (nr == null && lte == null && sysInfo?.servingPlmn == null) return

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_serving_title))

            nr?.let {
                Subtitle(stringResource(R.string.feature_signal_diag_field_nr5g_serving))
                if (it.mcc != null && it.mnc != null) {
                    KeyValue(
                        stringResource(R.string.feature_signal_diag_field_mcc_mnc),
                        "${it.mcc}/${it.mnc.toString().padStart(2, '0')}",
                    )
                }
                it.tac?.let { v -> KeyValue(stringResource(R.string.feature_signal_diag_field_tac), v.toString()) }
                it.nci?.let { v -> KeyValue(stringResource(R.string.feature_signal_diag_field_nci), v.toString()) }
                it.pci?.let { v -> KeyValue(stringResource(R.string.feature_signal_diag_field_pci), v.toString()) }
            }
            cellLocation?.nr5gArfcn?.let {
                KeyValue(stringResource(R.string.feature_signal_diag_field_nr5g_arfcn), it.toString())
            }

            lte?.let {
                Subtitle(stringResource(R.string.feature_signal_diag_field_lte_serving))
                if (it.mcc != null && it.mnc != null) {
                    KeyValue(
                        stringResource(R.string.feature_signal_diag_field_mcc_mnc),
                        "${it.mcc}/${it.mnc.toString().padStart(2, '0')}",
                    )
                }
                it.tac?.let { v -> KeyValue(stringResource(R.string.feature_signal_diag_field_tac), v.toString()) }
                it.globalCellId?.let { v ->
                    KeyValue(stringResource(R.string.feature_signal_diag_field_lte_global_cell_id), v.toString())
                }
                if (it.ueInIdle) {
                    KeyValue(
                        stringResource(R.string.feature_signal_diag_field_lte_ue_state),
                        stringResource(R.string.feature_signal_diag_value_lte_idle),
                    )
                }
            }
        }
    }
}

// ── Card: RF band / channel ─────────────────────────────────────────────

@Composable
private fun RfBandCard(rfBand: DiagRfBandInfo?, ca: DiagLteCphyCa?, modifier: Modifier = Modifier) {
    if (rfBand == null && ca == null) return
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_rf_title))
            rfBand?.entries?.forEach { entry ->
                val ratLabel = entry.radioIfText.uppercase()
                val isNr = ratLabel.contains("NR")
                val isLte = ratLabel == "LTE"
                val derived = when {
                    isNr -> nrBandFromArfcn(entry.activeChannel)
                    isLte -> lteBandFromEarfcn(entry.activeChannel)
                    else -> null
                }
                val display = when {
                    derived != null -> "$derived / ARFCN ${entry.activeChannel}"
                    else -> "ARFCN ${entry.activeChannel} (BC=0x${entry.activeBand.toString(16)})"
                }
                KeyValue(
                    "$ratLabel ${stringResource(R.string.feature_signal_diag_field_rf_band_label)}",
                    display,
                )
            }
            if (rfBand?.entries?.isEmpty() == true) {
                Text(
                    text = stringResource(R.string.feature_signal_diag_rf_no_data),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ca?.let {
                KeyValue(
                    stringResource(R.string.feature_signal_diag_field_lte_ca_active),
                    if (it.caActive) "✓" else "—",
                )
            }
        }
    }
}

// ── Card: Rx chain split ────────────────────────────────────────────────

@Composable
private fun RxChainCard(txRx: DiagTxRxInfo?, modifier: Modifier = Modifier) {
    if (txRx == null) return
    val chains = listOfNotNull(
        "Rx0" to txRx.rx0,
        "Rx1" to txRx.rx1,
        if (txRx.rx2 != null) "Rx2" to txRx.rx2 else null,
        if (txRx.rx3 != null) "Rx3" to txRx.rx3 else null,
    )
    if (chains.isEmpty() && txRx.tx == null) return
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_rx_chain_title))
            chains.forEach { (label, chain) ->
                Subtitle(label + chainTunedSuffix(chain))
                chain?.rsrp0p1dbm?.let { v -> KeyValue("RSRP", formatTenths(v) + " dBm") }
                chain?.rsrq0p1db?.let { v -> KeyValue("RSRQ", formatTenths(v) + " dB") }
                chain?.rxPower0p1dbm?.let { v -> KeyValue("RxPwr", formatTenths(v) + " dBm") }
                chain?.ecio0p1db?.let { v -> KeyValue("Ec/Io", formatTenths(v) + " dB") }
                chain?.phase?.let { v -> KeyValue(stringResource(R.string.feature_signal_diag_field_rx_phase), v.toString()) }
            }
            txRx.tx?.let { tx ->
                Subtitle(stringResource(R.string.feature_signal_diag_field_tx_chain))
                tx.txPower0p1dbm?.let { v -> KeyValue("TxPwr", formatTenths(v) + " dBm") }
                KeyValue(
                    stringResource(R.string.feature_signal_diag_field_tx_in_traffic),
                    if (tx.isInTraffic) "✓" else "—",
                )
            }
        }
    }
}

// ── Card: Band capabilities ─────────────────────────────────────────────

@Composable
private fun BandCapsCard(caps: DiagBandCaps?, modifier: Modifier = Modifier) {
    if (caps == null) return
    val hasLte = caps.bandsTlv12.isNotEmpty()
    val hasNr = caps.bandsTlv13.isNotEmpty()
    val hasBitmask = !hasLte && caps.lteBitmaskHex?.let { it != "0000000000000000" } == true
    if (!hasLte && !hasNr && !hasBitmask) return

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_band_caps_title))
            if (hasLte) {
                BandChipGroup(
                    label = stringResource(R.string.feature_signal_diag_field_supported_bands),
                    bands = caps.bandsTlv12.map { "B$it" },
                )
            }
            if (hasNr) {
                BandChipGroup(
                    label = stringResource(R.string.feature_signal_diag_field_nr5g_bands),
                    bands = caps.bandsTlv13.map { "n$it" },
                )
            }
            if (hasBitmask) {
                KeyValue(
                    stringResource(R.string.feature_signal_diag_field_lte_band_bitmask),
                    "0x${caps.lteBitmaskHex}",
                )
            }
        }
    }
}

/** A band label on its own line followed by a wrapping grid of band chips —
 *  far tidier than cramming a long comma-joined string into a SpaceBetween
 *  row, which wraps raggedly under the label. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BandChipGroup(label: String, bands: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            bands.forEach { BandChip(it) }
        }
    }
}

@Composable
private fun BandChip(text: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Card: Modem identity (baseband + operating mode + IMS) ──────────────

@Composable
private fun ModemIdentityCard(
    operatingMode: DiagOperatingMode?,
    diagBaseband: String?,
    baseband: BasebandAugmentation?,
    capability: SourceCapability?,
    modifier: Modifier = Modifier,
) {
    // Dual-baseband Snapdragon devices (Mi 12 / dual-SIM Pixel) report
    // both modem stacks comma-joined via Build.getRadioVersion(), e.g.
    // "MPSS.DE.2.0.c1-CN-Jan 9, MPSS.DE.2.0.c1-CN-Jan 9". Dedupe to the
    // first unique entry so the UI stays compact.
    val basebandValue = (diagBaseband ?: baseband?.baseband ?: android.os.Build.getRadioVersion())
        ?.split(',')
        ?.map { it.trim() }
        ?.firstOrNull { it.isNotBlank() }
    // IMS rows only render when the modem actually reported a value (not
    // null, not gated by access mode). Drop the whole section otherwise so
    // the list doesn't carry a row of "—" placeholders.
    val imsAvailable = deriveFieldStatus(
        capability = capability,
        fieldFlag = SourceCapability::canReadVolteStatus,
        requiredMode = PrivilegeMode.ADB,
    ) is FieldStatus.Available
    val volte = baseband?.volteEnabled?.takeIf { imsAvailable }
    val vt = baseband?.vtEnabled?.takeIf { imsAvailable }
    val wfc = baseband?.wfcEnabled?.takeIf { imsAvailable }
    val showIms = volte != null || vt != null || wfc != null

    if (basebandValue.isNullOrBlank() && operatingMode?.modeText == null && !showIms) return

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(stringResource(R.string.feature_signal_diag_modem_identity_title))
            basebandValue?.takeIf { it.isNotBlank() }?.let {
                KeyValue(stringResource(R.string.feature_signal_diag_field_baseband), it)
            }
            operatingMode?.modeText?.let {
                KeyValue(stringResource(R.string.feature_signal_diag_field_operating_mode), it)
            }
            if (showIms) {
                Subtitle(stringResource(R.string.signal_section_ims))
                volte?.let { KeyValue(stringResource(R.string.signal_field_volte_enabled), yesNo(it)) }
                vt?.let { KeyValue(stringResource(R.string.signal_field_vt_enabled), yesNo(it)) }
                wfc?.let { KeyValue(stringResource(R.string.signal_field_wfc_enabled), yesNo(it)) }
            }
        }
    }
}

@Composable
private fun yesNo(value: Boolean): String =
    stringResource(if (value) R.string.signal_value_yes else R.string.signal_value_no)

private fun chainTunedSuffix(chain: DiagRxChain?): String =
    if (chain == null || !chain.isRadioTuned) " (idle)" else ""

private fun formatTenths(value: Int): String = "%.1f".format(value / 10.0)

/** Derive 3GPP LTE band from EARFCN per TS 36.101 §5.7.3-1. Null on
 *  uplink-only EARFCNs / vendor-private ranges. */
@Suppress("MagicNumber", "ComplexMethod")
private fun lteBandFromEarfcn(earfcn: Long): String? = when (earfcn) {
    in 0L..599L -> "B1"
    in 600L..1199L -> "B2"
    in 1200L..1949L -> "B3"
    in 1950L..2399L -> "B4"
    in 2400L..2649L -> "B5"
    in 2650L..2749L -> "B6"
    in 2750L..3449L -> "B7"
    in 3450L..3799L -> "B8"
    in 3800L..4149L -> "B9"
    in 4150L..4749L -> "B10"
    in 4750L..4949L -> "B11"
    in 5010L..5179L -> "B12"
    in 5180L..5279L -> "B13"
    in 5280L..5379L -> "B14"
    in 5730L..5849L -> "B17"
    in 5850L..5999L -> "B18"
    in 6000L..6149L -> "B19"
    in 6150L..6449L -> "B20"
    in 6450L..6599L -> "B21"
    in 6600L..7399L -> "B22"
    in 7500L..7699L -> "B23"
    in 7700L..8039L -> "B24"
    in 8040L..8689L -> "B25"
    in 8690L..9039L -> "B26"
    in 9040L..9209L -> "B27"
    in 9210L..9659L -> "B28"
    in 9660L..9769L -> "B29"
    in 9770L..9869L -> "B30"
    in 9870L..9919L -> "B31"
    in 9920L..10359L -> "B32"
    in 36_000L..36_199L -> "B33"
    in 36_200L..36_349L -> "B34"
    in 36_350L..36_949L -> "B35"
    in 36_950L..37_549L -> "B36"
    in 37_550L..37_749L -> "B37"
    in 37_750L..38_249L -> "B38"
    in 38_250L..38_649L -> "B39"
    in 38_650L..39_649L -> "B40"
    in 39_650L..41_589L -> "B41"
    in 41_590L..43_589L -> "B42"
    in 43_590L..45_589L -> "B43"
    in 45_590L..46_589L -> "B44"
    in 46_590L..46_789L -> "B45"
    in 46_790L..54_539L -> "B46"
    in 54_540L..55_239L -> "B47"
    in 55_240L..56_739L -> "B48"
    in 65_536L..66_435L -> "B65"
    in 66_436L..67_335L -> "B66"
    in 67_336L..67_535L -> "B67"
    in 67_536L..67_835L -> "B68"
    in 67_836L..68_335L -> "B70"
    in 68_336L..68_585L -> "B71"
    in 68_586L..68_935L -> "B72"
    in 68_936L..68_985L -> "B73"
    in 68_986L..69_185L -> "B74"
    in 69_186L..70_265L -> "B85"
    else -> null
}

/** Derive 3GPP NR FR1 band from ARFCN per TS 38.101-1. n78 ⊂ n77 — we
 *  return the more specific band (n78) where they overlap. */
private fun nrBandFromArfcn(arfcn: Long): String? = when (arfcn) {
    in 422_000L..434_000L -> "n1"
    in 386_000L..398_000L -> "n2"
    in 361_000L..376_000L -> "n3"
    in 173_800L..178_800L -> "n5"
    in 188_000L..192_000L -> "n8"
    in 151_600L..160_600L -> "n28"
    in 524_000L..537_999L -> "n40"
    in 499_200L..524_000L -> "n41"
    in 422_000L..440_000L -> "n66"
    in 620_000L..653_333L -> "n78"
    in 693_000L..733_333L -> "n79"
    in 620_000L..680_000L -> "n77"
    else -> null
}

// ── Shared row primitives ───────────────────────────────────────────────

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun Subtitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun KeyValue(key: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}

// ── Skeleton (shown while the DIAG session is still connecting) ──────────

@Composable
private fun shimmerBrush(): Brush {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val translate by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmer_translate",
    )
    val colors = listOf(
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
    )
    return Brush.linearGradient(
        colors = colors,
        start = Offset(translate - 200f, 0f),
        end = Offset(translate, 0f),
    )
}

@Composable
private fun ShimmerBar(widthFraction: Float, height: Dp = 14.dp) {
    Box(
        modifier = Modifier
            .fillMaxWidth(widthFraction)
            .height(height)
            .clip(RoundedCornerShape(6.dp))
            .background(shimmerBrush()),
    )
}

/** Placeholder card mirroring the real cards' shape so the connecting →
 *  loaded transition doesn't shift layout. */
@Composable
private fun DeviceSkeletonCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ShimmerBar(widthFraction = 0.45f, height = 18.dp)
            repeat(3) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ShimmerBar(widthFraction = 0.3f)
                    ShimmerBar(widthFraction = 0.2f)
                }
            }
        }
    }
}
