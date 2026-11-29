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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.feature.signal.R

/**
 * Inline placeholder used by tabs whose section header is shown but the
 * underlying data isn't available — either the active mode lacks the
 * capability or the device simply has no rows for this RAT. Renders a
 * single rounded-bottom card so it visually attaches to the
 * [MonitorSectionHeader] above.
 */
@Composable
fun LockedSectionPlaceholder(
    modifier: Modifier = Modifier,
    requiredMode: PrivilegeMode? = null,
    empty: Boolean = false,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = when {
                    empty -> stringResource(R.string.signal_section_empty)
                    else -> stringResource(R.string.signal_section_locked)
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
            )
            if (requiredMode != null) {
                CapabilityChip(status = FieldStatus.LockedByMode(requiredMode))
            }
        }
    }
}
