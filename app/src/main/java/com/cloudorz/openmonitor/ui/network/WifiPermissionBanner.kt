package com.cloudorz.openmonitor.ui.network

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.ui.hapticClick

/**
 * Inline runtime-permission CTA for the Network screen. WiFi SSID/BSSID
 * are gated on ACCESS_FINE_LOCATION (Android 10+) and additionally
 * NEARBY_WIFI_DEVICES on T+ — without these the SDK redacts both
 * strings to placeholder values regardless of WifiManager.connectionInfo.
 *
 * Mirrors [SignalPermissionBanner]'s contract:
 *   - Self-contained perm probe (no flag in the data model)
 *   - Auto-hides when granted
 *   - Single launcher requesting only what's actually missing
 *   - LifecycleResumeEffect refresh so returning from system settings
 *     immediately re-evaluates and the banner disappears.
 */
@Composable
fun WifiPermissionBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = LocalView.current
    var refreshTick by remember { mutableIntStateOf(0) }

    val locationGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }
    val nearbyWifiGranted = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.NEARBY_WIFI_DEVICES,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    LifecycleResumeEffect(Unit, LocalLifecycleOwner.current) {
        refreshTick++
        onPauseOrDispose { }
    }

    if (locationGranted && nearbyWifiGranted) return

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.LocationOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.network_wifi_perm_banner_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.network_wifi_perm_banner_explain),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(
                onClick = {
                    view.hapticClick()
                    val toRequest = buildList {
                        if (!locationGranted) {
                            add(Manifest.permission.ACCESS_FINE_LOCATION)
                            add(Manifest.permission.ACCESS_COARSE_LOCATION)
                        }
                        if (!nearbyWifiGranted &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ) {
                            add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        }
                    }.toTypedArray()
                    launcher.launch(toRequest)
                },
            ) {
                Text(text = stringResource(R.string.network_wifi_perm_banner_grant))
            }
        }
    }
}
