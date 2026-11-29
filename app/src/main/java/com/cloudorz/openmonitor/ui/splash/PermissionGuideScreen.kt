package com.cloudorz.openmonitor.ui.splash

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.ui.hapticClick
import androidx.compose.ui.platform.LocalView
import com.cloudorz.openmonitor.ui.component.AppIcon
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.common.RootFrameworkDetector
import com.cloudorz.openmonitor.core.common.ShizukuVariantDetector
import com.cloudorz.openmonitor.core.data.ipc.MonitorLauncher
import kotlinx.coroutines.launch

/**
 * State machine for the mode-pick wizard. The two CHECK_* states are
 * split out so the user gets a specific "Checking root permission…"
 * label and a fast-fail (with a meaningful error message) when the
 * privileged channel isn't actually available — without them, the
 * user just stared at "deploying daemon" for 8 s with no idea
 * whether root was missing, Shizuku binder was dead, or the daemon
 * binary itself was broken.
 */
private enum class GuideState {
    PROBING,
    DETECTED,
    CHECK_ROOT,
    CHECK_SHIZUKU,
    LAUNCHING_DAEMON,
    DAEMON_FAILED,
}

/**
 * Why the launch sequence failed. Drives the failure dialog body so
 * the user knows where to look — "root denied" tells them to check
 * KernelSU / Magisk, "shizuku not ready" tells them to start Shizuku
 * Manager, generic daemon failure leaves the existing "retry / use
 * basic" path.
 */
private enum class LaunchFailureKind {
    RootNotAvailable,
    ShizukuNotReady,
    DaemonLaunchTimeout,
    /** The daemon is up but refuses this app (uid / signing certificate). */
    DaemonRejected,
    Generic,
}

@Composable
fun PermissionGuideScreen(
    permissionManager: PermissionManager,
    monitorLauncher: MonitorLauncher,
    onModeSelected: (PrivilegeMode) -> Unit,
) {
    val view = LocalView.current
    // Composable-lifetime scope. We deliberately use this instead of
    // the LaunchedEffect's own scope when launching ensureRunning():
    // structured concurrency on the LaunchedEffect's scope would make
    // the LaunchedEffect block wait for the async to actually finish
    // (including cancellation cleanup), which it can't do because
    // libsu's exec() ignores coroutine cancellation. Parenting to
    // launchScope detaches it — the LaunchedEffect can return on the
    // timeout deadline while the orphaned ensureRunning runs to its
    // natural completion in the background.
    val launchScope = rememberCoroutineScope()
    var guideState by remember { mutableStateOf(GuideState.PROBING) }
    var selectedMode by remember { mutableStateOf<PrivilegeMode?>(null) }
    var rootResult by remember { mutableStateOf(RootFrameworkDetector.Result()) }
    var shizukuResult by remember { mutableStateOf(ShizukuVariantDetector.Result()) }
    var waitingForShizuku by remember { mutableStateOf(false) }
    var lastFailure by remember { mutableStateOf(LaunchFailureKind.Generic) }
    var rejectionReason by remember { mutableStateOf("") }

    // Start parallel detection immediately on first composition
    LaunchedEffect(Unit) {
        val (root, shizuku) = permissionManager.detectParallel()
        rootResult = root
        shizukuResult = shizuku
        // Auto-select best recommendation so the Confirm button is ready
        selectedMode = when {
            root.isAvailable   -> PrivilegeMode.ROOT
            shizuku.isRunning  -> PrivilegeMode.SHIZUKU
            else               -> PrivilegeMode.BASIC
        }
        guideState = GuideState.DETECTED
    }

    // ── Stage 1: privileged-channel pre-check ──
    //
    // For ROOT this triggers `Shell.getShell()` via libsu — which
    // pops the KernelSU / Magisk grant dialog and blocks for the
    // user's response. For SHIZUKU it binds the UserService through
    // the existing binder. We give each 5 s before failing fast with
    // a mode-specific dialog, so the user knows whether to check
    // their root manager or restart Shizuku Manager.
    if (guideState == GuideState.CHECK_ROOT) {
        LaunchedEffect(Unit) {
            permissionManager.setMode(PrivilegeMode.ROOT)
            val available = withTimeoutOrNull(5_000L) {
                permissionManager.getExecutor(PrivilegeMode.ROOT).isAvailable()
            } ?: false
            if (available) {
                guideState = GuideState.LAUNCHING_DAEMON
            } else {
                lastFailure = LaunchFailureKind.RootNotAvailable
                guideState = GuideState.DAEMON_FAILED
            }
        }
    }
    if (guideState == GuideState.CHECK_SHIZUKU) {
        LaunchedEffect(Unit) {
            permissionManager.setMode(PrivilegeMode.SHIZUKU)
            val ready = withTimeoutOrNull(5_000L) {
                permissionManager.awaitShizukuReady(timeoutMs = 4_500L)
            } ?: false
            if (ready) {
                guideState = GuideState.LAUNCHING_DAEMON
            } else {
                lastFailure = LaunchFailureKind.ShizukuNotReady
                guideState = GuideState.DAEMON_FAILED
            }
        }
    }

    // ── Stage 2: daemon launch ──
    //
    // Bulletproof wallclock timeout using `CompletableDeferred` + an
    // independent timer coroutine. Both race to complete the same
    // CompletableDeferred — whichever resolves first wins, the other's
    // `complete()` is a no-op.
    //
    // Why this and not `withTimeoutOrNull { deferred.await() }`:
    // user reported "stuck at 16s+ with no failure dialog", suggesting
    // the previous async / withTimeoutOrNull pattern still didn't fire
    // visibly under some condition (likely an interaction between
    // recomposition + structural-concurrency + uninterruptible libsu
    // I/O). A CompletableDeferred can't be silently extended by an
    // uncancellable child — the timer's `complete(false)` always lands
    // at exactly the deadline.
    //
    // The work coroutine is launched on `launchScope` (Composable
    // lifetime) so it's NOT joined by this LaunchedEffect's structural
    // concurrency boundary. After the deferred resolves the
    // LaunchedEffect returns immediately; any still-running ensureRunning
    // continues in the background until it returns naturally.
    if (guideState == GuideState.LAUNCHING_DAEMON) {
        LaunchedEffect(Unit) {
            val mode = selectedMode ?: return@LaunchedEffect
            permissionManager.setMode(mode)
            if (mode == PrivilegeMode.BASIC) {
                onModeSelected(mode)
                return@LaunchedEffect
            }
            Log.i("OM-Guide", "LAUNCHING_DAEMON start (mode=$mode)")
            val outcome = CompletableDeferred<Boolean>()
            val startMs = System.currentTimeMillis()
            // Work: actual daemon launch.
            launchScope.launch(Dispatchers.IO) {
                val result = runCatching { monitorLauncher.ensureRunning() }
                val elapsed = System.currentTimeMillis() - startMs
                if (result.isSuccess) {
                    Log.i("OM-Guide", "ensureRunning returned ${result.getOrNull()} after ${elapsed}ms")
                    outcome.complete(result.getOrNull() == true)
                } else {
                    Log.w("OM-Guide", "ensureRunning threw after ${elapsed}ms: ${result.exceptionOrNull()?.message}")
                    outcome.complete(false)
                }
            }
            // Timer: forces resolution at 8 s.
            launchScope.launch {
                delay(8_000L)
                if (outcome.complete(false)) {
                    Log.w("OM-Guide", "LAUNCHING_DAEMON timer fired after 8000ms — forcing failure")
                }
            }
            val ok = outcome.await()
            Log.i("OM-Guide", "LAUNCHING_DAEMON resolved ok=$ok in ${System.currentTimeMillis() - startMs}ms")
            if (ok) {
                onModeSelected(mode)
            } else {
                val rejected = monitorLauncher.lastRejectionReason
                if (rejected != null) {
                    rejectionReason = rejected
                    lastFailure = LaunchFailureKind.DaemonRejected
                } else {
                    lastFailure = LaunchFailureKind.DaemonLaunchTimeout
                }
                guideState = GuideState.DAEMON_FAILED
            }
        }
    }

    // Observe Shizuku permission dialog result
    val shizukuPermissionResult by permissionManager.shizukuPermissionResult.collectAsStateWithLifecycle()
    LaunchedEffect(shizukuPermissionResult) {
        if (!waitingForShizuku) return@LaunchedEffect
        val granted = shizukuPermissionResult ?: return@LaunchedEffect
        waitingForShizuku = false
        permissionManager.resetShizukuPermissionResult()
        if (granted) {
            selectedMode = PrivilegeMode.SHIZUKU
            guideState = GuideState.CHECK_SHIZUKU
        }
    }

    // Dialogs — one spinner per launch step so the user always knows
    // what's happening rather than staring at "deploying daemon" for
    // 8 s with no context.
    when (guideState) {
        GuideState.CHECK_ROOT -> LaunchProgressDialog(R.string.guide_checking_root)
        GuideState.CHECK_SHIZUKU -> LaunchProgressDialog(R.string.guide_checking_shizuku)
        GuideState.LAUNCHING_DAEMON -> LaunchProgressDialog(R.string.daemon_launching)
        GuideState.DAEMON_FAILED -> LaunchFailureDialog(
            kind = lastFailure,
            rejectionReason = rejectionReason,
            onRetry = {
                // Re-enter the same stage we failed at — RootNotAvailable
                // re-triggers the libsu grant dialog, ShizukuNotReady
                // re-binds the service, generic launch retries the
                // daemon spawn.
                guideState = when (lastFailure) {
                    LaunchFailureKind.RootNotAvailable -> GuideState.CHECK_ROOT
                    LaunchFailureKind.ShizukuNotReady -> GuideState.CHECK_SHIZUKU
                    else -> GuideState.LAUNCHING_DAEMON
                }
            },
            onFallbackBasic = {
                guideState = GuideState.DETECTED
                permissionManager.setMode(PrivilegeMode.BASIC)
                onModeSelected(PrivilegeMode.BASIC)
            },
        )
        else -> Unit
    }
    if (waitingForShizuku) {
        ShizukuWaitingDialog(onCancel = {
            waitingForShizuku = false
            permissionManager.resetShizukuPermissionResult()
        })
    }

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

            AppIcon(size = 72.dp)

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "OpenMonitor",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = if (guideState == GuideState.PROBING) {
                    stringResource(R.string.guide_probing)
                } else {
                    stringResource(R.string.guide_select_mode)
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(32.dp))

            when (guideState) {
                GuideState.PROBING -> {
                    repeat(4) {
                        ProbingCard()
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
                else -> {
                    val recommended: PrivilegeMode? = when {
                        rootResult.isAvailable  -> PrivilegeMode.ROOT
                        shizukuResult.isRunning -> PrivilegeMode.SHIZUKU
                        else                    -> null
                    }
                    val badgeLabel = stringResource(R.string.guide_badge_recommended)

                    // ROOT card – show framework-specific icon when detected
                    val rootIcon = when (rootResult.framework) {
                        RootFrameworkDetector.Framework.MAGISK   -> R.drawable.ic_mode_magisk
                        RootFrameworkDetector.Framework.KERNELSU -> R.drawable.ic_mode_kernelsu
                        RootFrameworkDetector.Framework.APATCH   -> R.drawable.ic_mode_apatch
                        null -> R.drawable.ic_mode_root
                    }
                    DetectionCard(
                        iconRes = rootIcon,
                        title = stringResource(R.string.mode_root_title),
                        subtitle = buildRootSubtitle(rootResult),
                        tagText = stringResource(R.string.mode_root_tag),
                        tagColor = Color(0xFF4CAF50),
                        badge = if (recommended == PrivilegeMode.ROOT) badgeLabel else null,
                        isSelected = selectedMode == PrivilegeMode.ROOT,
                        onClick = { selectedMode = PrivilegeMode.ROOT },
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // SHIZUKU card
                    DetectionCard(
                        iconRes = R.drawable.ic_mode_shizuku,
                        title = stringResource(R.string.mode_shizuku_title),
                        subtitle = buildShizukuSubtitle(shizukuResult),
                        tagText = stringResource(R.string.mode_shizuku_tag),
                        tagColor = Color(0xFF2196F3),
                        badge = if (recommended == PrivilegeMode.SHIZUKU) badgeLabel else null,
                        isSelected = selectedMode == PrivilegeMode.SHIZUKU,
                        onClick = { selectedMode = PrivilegeMode.SHIZUKU },
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // ADB card
                    DetectionCard(
                        iconRes = R.drawable.ic_mode_adb,
                        title = stringResource(R.string.mode_adb),
                        subtitle = stringResource(R.string.mode_adb_subtitle),
                        tagText = stringResource(R.string.mode_shizuku_tag),
                        tagColor = Color(0xFFFF9800),
                        badge = null,
                        isSelected = selectedMode == PrivilegeMode.ADB,
                        onClick = { selectedMode = PrivilegeMode.ADB },
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // BASIC card
                    DetectionCard(
                        iconRes = R.drawable.ic_mode_basic,
                        title = stringResource(R.string.mode_basic_title),
                        subtitle = stringResource(R.string.mode_basic_subtitle),
                        tagText = stringResource(R.string.mode_basic_tag),
                        tagColor = Color(0xFF9E9E9E),
                        badge = null,
                        isSelected = selectedMode == PrivilegeMode.BASIC,
                        onClick = { selectedMode = PrivilegeMode.BASIC },
                    )

                    Spacer(modifier = Modifier.height(32.dp))

                    // Confirm button
                    val mode = selectedMode
                    if (mode != null) {
                        Button(
                            onClick = {
                                view.hapticClick()
                                when (mode) {
                                    PrivilegeMode.SHIZUKU -> {
                                        if (permissionManager.isShizukuAvailableSync()) {
                                            // Bind + verify before daemon spawn so a dead
                                            // Shizuku binder fails fast with a specific
                                            // dialog instead of being misreported as a
                                            // daemon launch timeout.
                                            guideState = GuideState.CHECK_SHIZUKU
                                        } else {
                                            permissionManager.resetShizukuPermissionResult()
                                            permissionManager.requestShizukuPermission()
                                            waitingForShizuku = true
                                        }
                                    }
                                    PrivilegeMode.ROOT -> {
                                        // libsu Shell.getShell() will pop the KernelSU /
                                        // Magisk dialog on the first call; we run it from
                                        // CHECK_ROOT so the user sees "Checking root
                                        // permission…" while waiting, and a denial / 5 s
                                        // timeout surfaces a root-specific failure dialog.
                                        guideState = GuideState.CHECK_ROOT
                                    }
                                    PrivilegeMode.ADB -> {
                                        permissionManager.setMode(mode)
                                        guideState = GuideState.LAUNCHING_DAEMON
                                    }
                                    PrivilegeMode.BASIC -> {
                                        permissionManager.setMode(mode)
                                        onModeSelected(mode)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.guide_use_mode, mode.displayName),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun buildRootSubtitle(result: RootFrameworkDetector.Result): String {
    // Strip any leading 'v' from versionName (e.g. "v3.2.4" → "v3.2.4", not "vv3.2.4")
    val ver = result.version?.let { " v${it.trimStart('v', 'V')}" } ?: ""
    val frameworkName = when (result.framework) {
        RootFrameworkDetector.Framework.MAGISK   -> "Magisk$ver"
        RootFrameworkDetector.Framework.KERNELSU -> "KernelSU$ver"
        RootFrameworkDetector.Framework.APATCH   -> "APatch$ver"
        null -> null
    }
    return when {
        frameworkName != null  -> stringResource(R.string.mode_root_detected, frameworkName)
        result.hasSuBinary     -> stringResource(R.string.mode_root_su_detected)
        else                   -> stringResource(R.string.mode_root_not_detected)
    }
}

@Composable
private fun buildShizukuSubtitle(result: ShizukuVariantDetector.Result): String {
    if (!result.isRunning) {
        return if (result.isShizukuInstalled) {
            stringResource(R.string.mode_shizuku_installed_not_running)
        } else {
            stringResource(R.string.mode_shizuku_not_installed)
        }
    }
    val ver = result.version?.let { "v${it.trimStart('v', 'V')}" } ?: ""
    val authLabel = when (result.authMethod) {
        ShizukuVariantDetector.AuthMethod.ROOT -> stringResource(R.string.mode_shizuku_auth_root)
        ShizukuVariantDetector.AuthMethod.ADB  -> stringResource(R.string.mode_shizuku_auth_adb)
        null -> ""
    }
    val parts = listOfNotNull(ver.takeIf { it.isNotEmpty() }, authLabel.takeIf { it.isNotEmpty() })
    val suffix = if (parts.isNotEmpty()) " · ${parts.joinToString(" · ")}" else ""
    val base = stringResource(R.string.mode_shizuku_running) + suffix
    return if (result.isAuthorized) base
    else "$base（${stringResource(R.string.mode_shizuku_pending)}）"
}

// ── Probing skeleton card ─────────────────────────────────────────────────────

@Composable
private fun ProbingCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
            )
            Text(
                text = stringResource(R.string.settings_detecting),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }
    }
}

// ── Detection result card ─────────────────────────────────────────────────────

@Composable
private fun DetectionCard(
    iconRes: Int,
    title: String,
    subtitle: String,
    tagText: String,
    tagColor: Color,
    badge: String?,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val borderColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(durationMillis = 200),
        label = "borderColor",
    )

    Card(
        onClick = { view.hapticClick(); onClick() },
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isSelected) 4.dp else 1.dp),
        border = BorderStroke(
            width = if (isSelected) 2.dp else 0.dp,
            color = borderColor,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(id = iconRes),
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = Color.Unspecified,
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (badge != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.primary,
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(8.dp))

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = tagColor.copy(alpha = 0.15f),
                ) {
                    Text(
                        text = tagText,
                        style = MaterialTheme.typography.labelSmall,
                        color = tagColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

// ── Dialogs ───────────────────────────────────────────────────────────────────

@Composable
private fun ShizukuWaitingDialog(onCancel: () -> Unit) {
    val view = LocalView.current
    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { view.hapticClick(); onCancel() }) { Text(stringResource(android.R.string.cancel)) }
        },
        icon = {
            CircularProgressIndicator(modifier = Modifier.size(48.dp))
        },
        title = {
            Text(text = stringResource(R.string.shizuku_wait_title), textAlign = TextAlign.Center)
        },
        text = {
            Text(
                text = stringResource(R.string.shizuku_wait_desc),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

/**
 * Step-labelled spinner. Replaces the old generic "DaemonLaunching"
 * dialog so the user can tell whether we're waiting on libsu's
 * KernelSU grant dialog ("Checking root permission…"), the Shizuku
 * binder ("Binding to Shizuku…"), or the daemon spawn itself
 * ("Deploying daemon…").
 *
 * Shows an elapsed-time counter underneath so the user can see the
 * operation isn't actually hung — when it ticks past the timeout
 * budget without a state transition, something internal is dragging.
 * `dialogKey` resets the timer when the dialog's logical purpose
 * changes (different step) without unmounting the dialog itself.
 */
@Composable
private fun LaunchProgressDialog(stepResId: Int) {
    val startMs = remember(stepResId) { System.currentTimeMillis() }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(stepResId) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(100L)
        }
    }
    val elapsedMs = (nowMs - startMs).coerceAtLeast(0L)
    val seconds = elapsedMs / 1000.0
    AlertDialog(
        onDismissRequest = {},
        confirmButton = {},
        icon = {
            CircularProgressIndicator(modifier = Modifier.size(48.dp))
        },
        title = {
            Text(text = stringResource(stepResId), textAlign = TextAlign.Center)
        },
        text = {
            Text(
                text = "%.1fs".format(seconds),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

/**
 * Stage-specific failure dialog. Maps [LaunchFailureKind] to the
 * matching body string + retry destination — when the user taps
 * Retry on a root failure we re-enter CHECK_ROOT (re-trigger libsu's
 * grant dialog), on Shizuku failure we re-bind, on generic daemon
 * failure we re-spawn.
 */
@Composable
private fun LaunchFailureDialog(
    kind: LaunchFailureKind,
    rejectionReason: String,
    onRetry: () -> Unit,
    onFallbackBasic: () -> Unit,
) {
    val view = LocalView.current
    val titleRes = when (kind) {
        LaunchFailureKind.RootNotAvailable -> R.string.guide_root_unavailable_title
        LaunchFailureKind.ShizukuNotReady -> R.string.guide_shizuku_unavailable_title
        else -> R.string.daemon_launch_failed
    }
    val body = when (kind) {
        LaunchFailureKind.RootNotAvailable -> stringResource(R.string.guide_root_unavailable_body)
        LaunchFailureKind.ShizukuNotReady -> stringResource(R.string.guide_shizuku_unavailable_body)
        LaunchFailureKind.DaemonLaunchTimeout -> stringResource(R.string.guide_daemon_launch_timeout_body)
        LaunchFailureKind.DaemonRejected -> stringResource(R.string.daemon_rejected_body, rejectionReason)
        LaunchFailureKind.Generic -> stringResource(R.string.guide_daemon_launch_timeout_body)
    }
    AlertDialog(
        onDismissRequest = {},
        confirmButton = {
            Button(onClick = { view.hapticClick(); onRetry() }) {
                Text(stringResource(R.string.daemon_retry))
            }
        },
        dismissButton = {
            TextButton(onClick = { view.hapticClick(); onFallbackBasic() }) {
                Text(stringResource(R.string.daemon_fallback_basic))
            }
        },
        title = {
            Text(text = stringResource(titleRes), textAlign = TextAlign.Center)
        },
        text = {
            Text(text = body)
        },
    )
}
