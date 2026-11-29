package com.cloudorz.openmonitor.ui.splash

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import androidx.compose.material.icons.filled.LocationOn
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.ui.hapticClick
import androidx.compose.ui.platform.LocalView
import com.cloudorz.openmonitor.core.common.logging.Log

@SuppressLint("BatteryLife")
@Composable
fun PermissionSetupScreen(
    onAllGranted: () -> Unit,
    viewModel: PermissionSetupViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val packageUri = "package:${context.packageName}".toUri()

    // Bump this counter to force recomposition when returning from settings
    var refreshTick by remember { mutableIntStateOf(0) }

    // Auto-grant state (from VM) — banner only renders when the user
    // is on a privileged mode; otherwise we fall back to manual cards.
    val currentMode by viewModel.currentMode.collectAsStateWithLifecycle()
    val autoGrantInFlight by viewModel.autoGrantInFlight.collectAsStateWithLifecycle()
    val autoGrantAttempted by viewModel.autoGrantAttempted.collectAsStateWithLifecycle()
    val canAutoGrant = currentMode == PrivilegeMode.ROOT || currentMode == PrivilegeMode.SHIZUKU

    // Re-check permissions every time the screen resumes
    LifecycleResumeEffect(Unit) {
        refreshTick++
        onPauseOrDispose {}
    }

    // ── Permission states ──
    val overlayGranted = remember(refreshTick) {
        val canDraw = Settings.canDrawOverlays(context)
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val opMode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
            Process.myUid(),
            context.packageName,
        )
        Log.i("OM-PermSetup", 
            "overlay check: canDrawOverlays=$canDraw, appOpsMode=$opMode " +
                "(0=ALLOWED, 1=IGNORED, 2=ERRORED, 3=DEFAULT), " +
                "uid=${Process.myUid()}, pkg=${context.packageName}, " +
                "sdk=${Build.VERSION.SDK_INT}, brand=${Build.MANUFACTURER}/${Build.MODEL}",
        )
        canDraw
    }
    val usageGranted = remember(refreshTick) { hasUsageStatsPermission(context) }
    val batteryGranted = remember(refreshTick) { isIgnoringBatteryOptimizations(context) }
    val notificationGranted = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
    val installGranted = remember(refreshTick) {
        context.packageManager.canRequestPackageInstalls()
    }
    val locationGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }
    val cellularGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
    }

    // Only the four hard-required perms gate Next: overlay (float window),
    // usage stats (process list), notification (foreground service banner),
    // install unknown apps (self-update). Cellular / Location / Battery
    // optimization stay editable but won't block the user from reaching the
    // main UI — Signal renders a permission CTA when its perms are missing,
    // and the FPS recorder is the only thing the battery exemption affects.
    val allGranted = overlayGranted && usageGranted && notificationGranted &&
        installGranted

    // ── Launchers ──
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { refreshTick++ }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }

    val cellularLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.perm_setup_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = stringResource(R.string.perm_setup_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(20.dp))

            // ── Auto-grant banner ── (root / shizuku only)
            // Routes the canonical pm/appops chain through the chosen
            // executor so the user doesn't have to tap 5+ system dialogs.
            // ADB users got the same commands prepended to their daemon
            // launch line; BASIC has no privileged channel so the
            // banner hides and the manual cards below take over.
            if (canAutoGrant) {
                AutoGrantBanner(
                    inFlight = autoGrantInFlight,
                    attempted = autoGrantAttempted,
                    onRun = {
                        view.hapticClick()
                        viewModel.runAutoGrant(onCompleted = { refreshTick++ })
                    },
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // ── 1. Overlay — direct to app's overlay toggle ──
            PermissionCard(
                icon = Icons.Filled.Layers,
                iconTint = Color(0xFF2196F3),
                title = stringResource(R.string.perm_overlay_title),
                description = stringResource(R.string.perm_overlay_desc),
                granted = overlayGranted,
                onGrant = { settingsLauncher.launch(overlayPermissionIntent(context)) },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── 2. Usage Stats — direct to app's usage access page ──
            PermissionCard(
                icon = Icons.Filled.QueryStats,
                iconTint = Color(0xFFFF9800),
                title = stringResource(R.string.perm_usage_title),
                description = stringResource(R.string.perm_usage_desc),
                granted = usageGranted,
                onGrant = {
                    // Try direct link to this app's usage access page (API 30+)
                    val direct = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, packageUri)
                    if (direct.resolveActivity(context.packageManager) != null) {
                        settingsLauncher.launch(direct)
                    } else {
                        // Fallback to general usage access settings list
                        settingsLauncher.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    }
                },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── 3. Notification ──
            PermissionCard(
                icon = Icons.Filled.Notifications,
                iconTint = Color(0xFF4CAF50),
                title = stringResource(R.string.perm_notification_title),
                description = stringResource(R.string.perm_notification_desc),
                granted = notificationGranted,
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── 4. Install unknown apps — for in-app update install ──
            PermissionCard(
                icon = Icons.Filled.InstallMobile,
                iconTint = Color(0xFF00BCD4),
                title = stringResource(R.string.perm_install_title),
                description = stringResource(R.string.perm_install_desc),
                granted = installGranted,
                onGrant = {
                    settingsLauncher.launch(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            packageUri,
                        ),
                    )
                },
            )

            Spacer(modifier = Modifier.height(24.dp))

            // ── Optional section label ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.HorizontalDivider(modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.perm_optional_section),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                androidx.compose.material3.HorizontalDivider(modifier = Modifier.weight(1f))
            }

            Spacer(modifier = Modifier.height(12.dp))

            // ── Cellular (optional) — for PCI/RSRP/cell info ──
            PermissionCard(
                icon = Icons.Outlined.SignalCellularAlt,
                iconTint = Color(0xFF3F51B5),
                title = stringResource(R.string.perm_cellular_title),
                description = stringResource(R.string.perm_cellular_desc),
                granted = cellularGranted,
                onGrant = {
                    cellularLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── Location (optional) — for WiFi SSID/BSSID ──
            PermissionCard(
                icon = Icons.Filled.LocationOn,
                iconTint = Color(0xFF9C27B0),
                title = stringResource(R.string.perm_location_title),
                description = stringResource(R.string.perm_location_desc),
                granted = locationGranted,
                onGrant = {
                    val perms = buildList {
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        }
                    }.toTypedArray()
                    locationLauncher.launch(perms)
                },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── Battery Optimization (optional) — daemon survives doze on AOSP ──
            // Moved here from the required section in 2026-05; we still
            // try to flip it via auto-grant (cmd deviceidle whitelist +pkg)
            // because it's free to attempt and improves screen-off polling.
            PermissionCard(
                icon = Icons.Filled.BatteryChargingFull,
                iconTint = Color(0xFFE91E63),
                title = stringResource(R.string.perm_battery_title),
                description = stringResource(R.string.perm_battery_desc),
                granted = batteryGranted,
                onGrant = {
                    settingsLauncher.launch(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            packageUri,
                        ),
                    )
                },
            )

            Spacer(modifier = Modifier.height(32.dp))

            // ── Start button ──
            Button(
                onClick = { view.hapticClick(); onAllGranted() },
                modifier = Modifier.fillMaxWidth(),
                enabled = allGranted,
            ) {
                Text(
                    text = stringResource(R.string.perm_start),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }

            if (!allGranted) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.perm_grant_all_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

/**
 * Banner shown above the permission cards on Root / Shizuku mode.
 * Renders one prominent button that fires the [PermissionGranter]
 * canonical command set through the chosen executor — the user
 * doesn't have to tap through 5+ system settings screens.
 *
 * Tri-state copy: idle ("一键授权") / in-flight (spinner) / completed
 * ("已尝试，剩余请手动确认"). After completion the per-permission cards
 * below re-evaluate via the `refreshTick` bump and show what's still
 * red — usually OEM ROMs where appops is partially gated.
 */
@Composable
private fun AutoGrantBanner(
    inFlight: Boolean,
    attempted: Boolean,
    onRun: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.AutoFixHigh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(28.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.perm_autograntbanner_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = when {
                        inFlight -> stringResource(R.string.perm_autograntbanner_running)
                        attempted -> stringResource(R.string.perm_autograntbanner_done)
                        else -> stringResource(R.string.perm_autograntbanner_desc)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            if (inFlight) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            } else {
                FilledTonalButton(
                    onClick = onRun,
                    enabled = !inFlight,
                ) {
                    Text(
                        text = if (attempted) {
                            stringResource(R.string.perm_autograntbanner_retry)
                        } else {
                            stringResource(R.string.perm_autograntbanner_run)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    description: String,
    granted: Boolean,
    onGrant: () -> Unit,
) {
    val view = LocalView.current
    val borderColor by animateColorAsState(
        targetValue = if (granted) Color(0xFF4CAF50) else Color.Transparent,
        animationSpec = tween(300),
        label = "permBorder",
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = if (granted) 0.dp else 2.dp,
        ),
        border = if (granted) BorderStroke(1.5.dp, borderColor) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = iconTint,
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            if (granted) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = Color(0xFF4CAF50),
                )
            } else {
                FilledTonalButton(onClick = { view.hapticClick(); onGrant() }) {
                    Text(
                        text = stringResource(R.string.perm_go_grant),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

/**
 * Returns true when all *required* permissions are granted. Required
 * means the user can't reach the main UI without them — the surfaces
 * that depend on these have no workaround.
 *
 * Optional (NOT in this check, still rendered in the screen so the
 * user can grant them):
 *   - REQUEST_IGNORE_BATTERY_OPTIMIZATIONS — FPS recorder gets throttled
 *     under screen-off without it; we want it but don't gate.
 *   - READ_PHONE_STATE — Signal feature renders a permission CTA when
 *     missing; non-Signal flows don't need it.
 *   - ACCESS_FINE_LOCATION — same as READ_PHONE_STATE, used by Signal +
 *     WiFi SSID lookup.
 */
internal fun hasRequiredPermissions(context: Context): Boolean =
    Settings.canDrawOverlays(context) &&
        hasUsageStatsPermission(context) &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) &&
        context.packageManager.canRequestPackageInstalls()

private fun hasUsageStatsPermission(context: Context): Boolean {
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    @Suppress("DEPRECATION")
    val mode = appOps.unsafeCheckOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS,
        Process.myUid(),
        context.packageName,
    )
    return mode == AppOpsManager.MODE_ALLOWED
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

/**
 * Returns an Intent that opens this app's overlay permission toggle.
 *
 * Some OEM ROMs (OPPO/ColorOS, OnePlus/OxygenOS, Realme, vivo/OriginOS)
 * redirect ACTION_MANAGE_OVERLAY_PERMISSION to a generic list page instead
 * of the per-app toggle. For these, fall back to the app detail settings
 * which always contains the overlay toggle on the app's own page.
 */
private fun overlayPermissionIntent(context: Context): Intent {
    val packageUri = "package:${context.packageName}".toUri()
    val brand = Build.MANUFACTURER.lowercase()
    // These brands are known to redirect the overlay intent to a list page
    val brokenOverlayIntent = brand in setOf(
        "oppo", "oneplus", "realme", "vivo", "iqoo", "oplus",
    )
    return if (brokenOverlayIntent) {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
    } else {
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri)
    }
}
