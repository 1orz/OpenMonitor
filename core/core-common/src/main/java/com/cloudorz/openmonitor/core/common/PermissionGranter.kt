package com.cloudorz.openmonitor.core.common

import android.content.Context
import android.os.Build
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Canonical list of `pm grant` / `appops set` / `dumpsys deviceidle`
 * commands the app would otherwise force the user to satisfy by
 * tapping through 7 system-settings screens. When the user has chosen
 * a privileged mode (Root / Shizuku) we run these via the chosen
 * executor and short-circuit the manual flow; in ADB mode the same
 * lines are appended to the daemon launch command so a single paste
 * does it all.
 *
 * Scope decision (matches user spec): only stock AOSP permission ops
 * are attempted. OEM-specific switches (Xiaomi 自启动 / Vivo 后台保活
 * / OPPO 锁屏清理白名单) intentionally fall through to the manual
 * "tap the per-permission card" flow — chasing per-OEM toggles is a
 * permanent treadmill we won't ride.
 */
@Singleton
class PermissionGranter @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "OM-PermissionGranter"
    }

    private val pkg: String get() = context.packageName

    /**
     * A single permission op the app wants to acquire via the
     * privileged channel. [label] is a stable id used by the UI to
     * correlate this op with the corresponding manual-fallback card;
     * [command] is the shell command executed verbatim.
     */
    data class Op(val label: String, val command: String)

    /**
     * Outcome of one [Op]. `success = exitCode == 0` — note `pm grant`
     * exits 0 even when the permission is already granted, so the UI
     * shouldn't treat success as "newly granted", just "after this
     * run, the op should be in the right state".
     */
    data class Outcome(val op: Op, val exitCode: Int, val stderr: String) {
        val success: Boolean get() = exitCode == 0
    }

    /**
     * Build the command list dynamically — `POST_NOTIFICATIONS` and
     * `NEARBY_WIFI_DEVICES` only exist on T+, so we skip them on
     * older devices to avoid the cosmetically scary "Unknown
     * permission" error in pm output.
     */
    fun commands(): List<Op> = buildList {
        add(Op("overlay", "appops set $pkg SYSTEM_ALERT_WINDOW allow"))
        add(Op("usage_stats", "appops set $pkg GET_USAGE_STATS allow"))
        add(Op("install_packages", "appops set $pkg REQUEST_INSTALL_PACKAGES allow"))
        // Battery whitelist is best-effort even on AOSP — some Pixel
        // builds gate it behind additional flags. We still try.
        add(Op("battery", "cmd deviceidle whitelist +$pkg"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Op("notifications", "pm grant $pkg android.permission.POST_NOTIFICATIONS"))
            add(Op("nearby_wifi", "pm grant $pkg android.permission.NEARBY_WIFI_DEVICES"))
        }
        add(Op("phone_state", "pm grant $pkg android.permission.READ_PHONE_STATE"))
        add(Op("location_fine", "pm grant $pkg android.permission.ACCESS_FINE_LOCATION"))
        add(Op("location_coarse", "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION"))
    }

    /**
     * Run all commands through [executor], in declared order. Failures
     * are recorded but do not abort the sequence — the next op may
     * still succeed on devices with quirky `appops` behavior.
     */
    suspend fun grantAll(executor: ShellExecutor): List<Outcome> {
        val ops = commands()
        Log.i(TAG, "auto-grant via ${executor.mode}: ${ops.size} ops")
        return ops.map { op ->
            val result = executor.execute(op.command)
            if (!result.isSuccess) {
                Log.w(TAG, "op ${op.label} failed: exit=${result.exitCode} stderr=${result.stderr.take(120)}")
            }
            Outcome(op, result.exitCode, result.stderr)
        }
    }

    /**
     * Single shell line that runs every command, semicolon-separated.
     * For ADB mode we splice this in front of the daemon launcher so
     * one host-side paste both starts the daemon and grants the perm
     * set. `;` (not `&&`) so a quirky `appops` op doesn't abort the
     * chain — mirrors the [grantAll] best-effort semantics.
     */
    fun shellOneLiner(): String = commands().joinToString(" ; ") { it.command }
}
