package com.cloudorz.openmonitor.core.ui.component

import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.model.thermal.ThermalThrottleLevel
import com.cloudorz.openmonitor.core.ui.R

/** Small "Est." pill shown next to values computed without root. */
@Composable
fun EstimateBadge(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text = stringResource(R.string.basic_estimated),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@StringRes
fun thermalLevelLabelRes(level: ThermalThrottleLevel): Int = when (level) {
    ThermalThrottleLevel.NONE -> R.string.basic_thermal_level_none
    ThermalThrottleLevel.LIGHT -> R.string.basic_thermal_level_light
    ThermalThrottleLevel.MODERATE -> R.string.basic_thermal_level_moderate
    ThermalThrottleLevel.SEVERE -> R.string.basic_thermal_level_severe
    ThermalThrottleLevel.CRITICAL -> R.string.basic_thermal_level_critical
    ThermalThrottleLevel.EMERGENCY -> R.string.basic_thermal_level_emergency
    ThermalThrottleLevel.SHUTDOWN -> R.string.basic_thermal_level_shutdown
    ThermalThrottleLevel.UNKNOWN -> R.string.basic_thermal_level_unknown
}

/** Green → amber → red as the platform throttles harder. */
fun thermalLevelColor(level: ThermalThrottleLevel): Color = when (level) {
    ThermalThrottleLevel.NONE -> Color(0xFF4CAF50)
    ThermalThrottleLevel.LIGHT -> Color(0xFF8BC34A)
    ThermalThrottleLevel.MODERATE -> Color(0xFFFFC107)
    ThermalThrottleLevel.SEVERE -> Color(0xFFFF9800)
    ThermalThrottleLevel.CRITICAL,
    ThermalThrottleLevel.EMERGENCY,
    ThermalThrottleLevel.SHUTDOWN -> Color(0xFFF44336)
    ThermalThrottleLevel.UNKNOWN -> Color(0xFF9E9E9E)
}

/** Colour for a normalised thermal headroom (1.0 == SEVERE). */
fun thermalHeadroomColor(headroom: Float): Color = when {
    headroom < 0.5f -> Color(0xFF4CAF50)
    headroom < 0.85f -> Color(0xFFFFC107)
    else -> Color(0xFFF44336)
}

/**
 * Inline prompt for the PACKAGE_USAGE_STATS app-op, which BASIC mode needs
 * for the foreground app (per-app battery attribution, session labels).
 */
@Composable
fun UsageAccessBanner(
    modifier: Modifier = Modifier,
    onGrant: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.QueryStats,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.basic_usage_access_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.basic_usage_access_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            TextButton(onClick = { onGrant?.invoke() ?: UsageAccess.openSettings(context) }) {
                Text(stringResource(R.string.basic_usage_access_action))
            }
        }
    }
}

/** PACKAGE_USAGE_STATS helpers shared by BASIC-mode screens. */
object UsageAccess {
    fun isGranted(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Opens this app's usage-access toggle where the OEM settings support the
     * package URI, else the global usage-access list.
     */
    fun openSettings(context: Context) {
        val direct = Intent(
            Settings.ACTION_USAGE_ACCESS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(direct)
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: ActivityNotFoundException) {
                // No settings activity at all (very stripped ROMs) — nothing to do.
            }
        }
    }
}
