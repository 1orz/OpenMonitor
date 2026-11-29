package com.cloudorz.openmonitor.feature.floatmonitor

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.cloudorz.openmonitor.core.ui.R

private const val PREFS_NAME = "monitor_settings"
private const val KEY_FLOAT_ALPHA_NORMAL = "float_alpha_normal"
private const val KEY_FLOAT_ALPHA_PINNED = "float_alpha_pinned"
// Must stay in sync with FloatMonitorService.KEY_MINI_VERTICAL_ANCHOR /
// KEY_MINI_Y_OFFSET_DP. Duplicated because this screen doesn't depend on
// the service module.
private const val KEY_MINI_VERTICAL_ANCHOR = "mini_vertical_anchor"
private const val KEY_MINI_Y_OFFSET_DP = "mini_y_offset_dp"
private const val ANCHOR_TOP = 0
private const val ANCHOR_BOTTOM = 1
// Must stay in sync with FloatMonitorService.DEFAULT_FLOAT_ALPHA_NORMAL
// / DEFAULT_FLOAT_ALPHA_PINNED. Duplicated because this screen doesn't
// depend on the service module.
private const val DEFAULT_NORMAL = 0.83f
private const val DEFAULT_PINNED = 0.65f

// 20% lower bound — anything below and the window becomes a ghost the user
// can't hit back to dismiss, which has burned people with overlay apps.
private const val MIN_ALPHA = 0.2f

// Upper bound for the mini-monitor vertical offset. 160 dp clears even the
// tallest notch / punch-hole while staying well short of the screen middle.
private const val MAX_MINI_OFFSET_DP = 160f

@Composable
fun FloatAlphaSettingsScreen() {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var normal by remember {
        mutableFloatStateOf(prefs.getFloat(KEY_FLOAT_ALPHA_NORMAL, DEFAULT_NORMAL))
    }
    var pinned by remember {
        mutableFloatStateOf(prefs.getFloat(KEY_FLOAT_ALPHA_PINNED, DEFAULT_PINNED))
    }
    var miniAnchor by remember {
        mutableIntStateOf(prefs.getInt(KEY_MINI_VERTICAL_ANCHOR, ANCHOR_TOP))
    }
    var miniOffsetDp by remember {
        mutableFloatStateOf(prefs.getInt(KEY_MINI_Y_OFFSET_DP, 0).toFloat())
    }

    // Keep sliders in sync if another part of the app (or a second
    // instance of this screen) rewrites the prefs while we're open.
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            when (key) {
                KEY_FLOAT_ALPHA_NORMAL -> normal = p.getFloat(key, DEFAULT_NORMAL)
                KEY_FLOAT_ALPHA_PINNED -> pinned = p.getFloat(key, DEFAULT_PINNED)
                KEY_MINI_VERTICAL_ANCHOR -> miniAnchor = p.getInt(key, ANCHOR_TOP)
                KEY_MINI_Y_OFFSET_DP -> miniOffsetDp = p.getInt(key, 0).toFloat()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(
            text = stringResource(R.string.float_alpha_settings_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        AlphaSliderSection(
            label = stringResource(R.string.float_alpha_normal),
            value = normal,
            onValueChange = { normal = it },
            onValueChangeFinished = {
                prefs.edit { putFloat(KEY_FLOAT_ALPHA_NORMAL, normal) }
            },
        )

        AlphaSliderSection(
            label = stringResource(R.string.float_alpha_pinned),
            value = pinned,
            onValueChange = { pinned = it },
            onValueChangeFinished = {
                prefs.edit { putFloat(KEY_FLOAT_ALPHA_PINNED, pinned) }
            },
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        MiniPositionSection(
            anchor = miniAnchor,
            offsetDp = miniOffsetDp,
            onAnchorChange = {
                miniAnchor = it
                prefs.edit { putInt(KEY_MINI_VERTICAL_ANCHOR, it) }
            },
            // Persist on every drag tick so the overlay follows the thumb
            // live (the service listens on this key). Guarded on the integer
            // dp value so we write at most ~160 times across the full range
            // instead of once per frame.
            onOffsetChange = { v ->
                if (v.toInt() != miniOffsetDp.toInt()) {
                    prefs.edit { putInt(KEY_MINI_Y_OFFSET_DP, v.toInt()) }
                }
                miniOffsetDp = v
            },
        )
    }
}

@Composable
private fun AlphaSliderSection(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${(value * 100).toInt()}%",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(4.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = MIN_ALPHA..1.0f,
        )
    }
}

/** Mini-monitor vertical placement: top/bottom anchor + offset from that edge. */
@Composable
private fun MiniPositionSection(
    anchor: Int,
    offsetDp: Float,
    onAnchorChange: (Int) -> Unit,
    onOffsetChange: (Float) -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.float_mini_position_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(R.string.float_mini_position_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = anchor == ANCHOR_TOP,
                onClick = { onAnchorChange(ANCHOR_TOP) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            ) {
                Text(stringResource(R.string.float_mini_anchor_top))
            }
            SegmentedButton(
                selected = anchor == ANCHOR_BOTTOM,
                onClick = { onAnchorChange(ANCHOR_BOTTOM) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            ) {
                Text(stringResource(R.string.float_mini_anchor_bottom))
            }
        }

        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.float_mini_y_offset),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${offsetDp.toInt()} dp",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(4.dp))
        Slider(
            value = offsetDp,
            onValueChange = onOffsetChange,
            valueRange = 0f..MAX_MINI_OFFSET_DP,
        )
    }
}
