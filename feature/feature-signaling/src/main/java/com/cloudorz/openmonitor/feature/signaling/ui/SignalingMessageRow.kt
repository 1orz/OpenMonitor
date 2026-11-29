package com.cloudorz.openmonitor.feature.signaling.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import com.cloudorz.openmonitor.core.ui.HapticFeedbackManager
import com.cloudorz.openmonitor.core.ui.hapticClick
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One row in the signaling message list. Single-line, dense layout
 * (~26 dp tall):
 *
 *   ┌────────────────────────────────────────────────────────────┐
 *   │ [M] ↑ 12:34:56.789  [RRC]  UL-DCCH securityModeComplete    │
 *   └────────────────────────────────────────────────────────────┘
 *
 * Tap dispatches to [onClick] which the parent uses to open the detail
 * bottom sheet.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SignalingMessageRow(
    message: SignalingMessage,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: () -> Unit = {},
    selectionMode: Boolean = false,
    selected: Boolean = false,
) {
    val timeLabel = remember(message.timestamp) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(message.timestamp))
    }
    val view = LocalView.current

    // Tint the row background while it's ticked so the selection state is
    // visible at the LazyColumn scale (per-row check icon alone is too
    // subtle when rows are 26 dp tall).
    val rowBg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        androidx.compose.ui.graphics.Color.Transparent
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(rowBg)
            .combinedClickable(
                onClick = {
                    view.hapticClick()
                    onClick()
                },
                onLongClick = {
                    // Long-press fires the OS's canonical long-press haptic
                    // (distinct from the click tick) so the gesture is
                    // obvious even if the user doesn't watch the screen.
                    if (HapticFeedbackManager.enabled) {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    }
                    onLongClick()
                },
            )
            .padding(horizontal = 10.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (selectionMode) {
            Icon(
                imageVector = if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(14.dp),
            )
        }
        if (message.isMock) MockBadge()
        if (message.encrypted) EncryptedBadge()
        DirectionArrow(direction = message.direction)
        Text(
            text = timeLabel,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TypeTag(rat = message.rat, channel = message.channel)
        val body = remember(message.id) {
            message.messageName
                ?: "${message.channel.displayName} ${message.logCodeName}".trim()
        }
        Text(
            text = body,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface,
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
 * Single-glyph direction marker. UPLINK is rendered in a positive
 * (primary) tint and DOWNLINK in the error tint, matching the
 * "UE→network vs network→UE" colour convention used elsewhere in the
 * feature set.
 *
 * Sized to align visually with the timestamp run-on, so the eye sweeps
 * Arrow → Time → Tag → Content without a baseline jump.
 */
@Composable
private fun DirectionArrow(direction: Direction) {
    val color = when (direction) {
        Direction.UPLINK -> MaterialTheme.colorScheme.primary
        Direction.DOWNLINK -> MaterialTheme.colorScheme.error
        Direction.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = direction.arrowGlyph,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        color = color,
        modifier = Modifier.width(10.dp),
    )
}

/**
 * Compact protocol-family tag — RRC / NAS / 5G-RRC / etc. Colour scheme
 * mirrors the previous (two-line) [DirectionChip], so users coming from
 * the old layout get the same visual association. NAS reuses the
 * tertiary container to set it apart from RRC's secondary.
 */
@Composable
private fun TypeTag(rat: Rat, channel: RrcChannel) {
    val label = remember(rat, channel) { tagLabelFor(rat, channel) }
    val (container, content) = when {
        channel == RrcChannel.IMS ->
            MaterialTheme.colorScheme.primaryContainer to
                MaterialTheme.colorScheme.onPrimaryContainer
        channel == RrcChannel.NAS && rat == Rat.NR5G ->
            MaterialTheme.colorScheme.tertiaryContainer to
                MaterialTheme.colorScheme.onTertiaryContainer
        channel == RrcChannel.NAS ->
            MaterialTheme.colorScheme.tertiaryContainer to
                MaterialTheme.colorScheme.onTertiaryContainer
        rat == Rat.NR5G ->
            MaterialTheme.colorScheme.primaryContainer to
                MaterialTheme.colorScheme.onPrimaryContainer
        rat == Rat.LTE ->
            MaterialTheme.colorScheme.secondaryContainer to
                MaterialTheme.colorScheme.onSecondaryContainer
        else ->
            MaterialTheme.colorScheme.surfaceVariant to
                MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(2.dp))
            .background(container)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 8.sp,
            fontWeight = FontWeight.SemiBold,
            color = content,
        )
    }
}

/**
 * Compress the (RAT, channel) pair into the short protocol-family tag
 * the user sees. NAS is split per-RAT so the row tells you whether the
 * frame is EMM/ESM (LTE) or 5GMM/5GSM (NR5G) without opening the
 * detail sheet.
 */
private fun tagLabelFor(rat: Rat, channel: RrcChannel): String = when (channel) {
    RrcChannel.IMS -> "IMS"
    RrcChannel.NAS -> when (rat) {
        Rat.LTE -> "NAS"      // EMM / ESM
        Rat.NR5G -> "5G-NAS"  // 5GMM / 5GSM
        else -> "NAS"
    }
    else -> when (rat) {
        Rat.NR5G -> "5G-RRC"
        Rat.LTE -> "RRC"
        Rat.GSM -> "GSM"
        Rat.WCDMA -> "WCDMA"
        else -> "RRC"
    }
}

/**
 * Tiny "M" chip used to flag rows whose source is the daemon's
 * synthesised fixture stream. Real-modem rows render no badge.
 *
 * 16 dp square keeps it sized for inline use next to the timestamp;
 * the tertiary container gives it visual distance from the (already
 * coloured) protocol tag without competing for the eye.
 */
/**
 * "🔒" badge for rows whose PDU was flagged as encrypted by the daemon
 * (8 Elite / X80 firmware ciphers a subset of RRC bodies). Same chip
 * sizing as MockBadge so the row line height stays stable.
 */
@Composable
private fun EncryptedBadge() {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "🔒",
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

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
