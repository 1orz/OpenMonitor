package com.cloudorz.openmonitor.feature.signal.ui.components

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.feature.signal.R

/**
 * Inline permission banner shown above the Signal tabs when READ_PHONE_STATE
 * or ACCESS_FINE_LOCATION (or both) are missing — those two are *required*
 * for any cellular data on Android 10+. The user might land here from a
 * mid-app upgrade where the new permission step isn't reflected in their
 * already-completed onboarding state, or after revoking via system settings.
 *
 * Semantics: when fully granted, the banner renders nothing (zero height).
 * When something is missing, it shows a single Card with an explanation and
 * a "Grant" button that requests *only* the missing permissions through the
 * runtime dialog. The grant state re-checks on Lifecycle resume so coming
 * back from system settings refreshes without manual refresh.
 */
@Composable
fun SignalPermissionBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = LocalView.current
    var refreshTick by remember { mutableIntStateOf(0) }

    val phoneGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
    }
    val locationGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    LifecycleResumeEffect(Unit, LocalLifecycleOwner.current) {
        refreshTick++
        onPauseOrDispose { }
    }

    if (phoneGranted && locationGranted) return

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }

    val title = if (!phoneGranted && !locationGranted) {
        stringResource(R.string.feature_signal_perm_banner_title_both)
    } else if (!phoneGranted) {
        stringResource(R.string.feature_signal_perm_banner_title_phone)
    } else {
        stringResource(R.string.feature_signal_perm_banner_title_location)
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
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
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.feature_signal_perm_banner_explain),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(
                onClick = {
                    view.hapticClick()
                    val toRequest = buildList {
                        if (!phoneGranted) add(Manifest.permission.READ_PHONE_STATE)
                        if (!locationGranted) {
                            add(Manifest.permission.ACCESS_FINE_LOCATION)
                            add(Manifest.permission.ACCESS_COARSE_LOCATION)
                        }
                    }.toTypedArray()
                    launcher.launch(toRequest)
                },
            ) {
                Text(text = stringResource(R.string.feature_signal_perm_banner_grant))
            }
        }
    }
}
