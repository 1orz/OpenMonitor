package com.cloudorz.openmonitor.core.data.ipc

import android.content.Context
import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.common.ShellExecutor
import com.cloudorz.openmonitor.core.common.logging.Log
import com.topjohnwu.superuser.Shell
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Brings up the privileged openmonitor-daemon binary. The binary takes no
 * arguments — it derives launch mode (root vs adb) and data dir from its
 * own uid at startup. The app connects via TCP on 127.0.0.1:9876 through
 * [DaemonClient].
 *
 *  - **ROOT (libsu)**: [Shell.cmd] exec's the packaged binary via su.
 *  - **Shizuku**: [ShellExecutor.execute] routes to the Shizuku UserService
 *    and runs the binary inside its process.
 *  - **ADB**: the user starts the binary manually from a host shell; the
 *    app skips exec and goes straight to socket discovery.
 */
@Singleton
class MonitorLauncher @Inject constructor(
    private val shellExecutor: ShellExecutor,
    private val daemonClient: DaemonClient,
    @param:ApplicationContext private val context: Context,
    @param:Named("appGitCommit") private val appGitCommit: String,
) {
    companion object {
        private const val TAG = "OM-MonitorLauncher"
        private const val SERVER_BIN = "libopenmonitor-daemon.so"
        private const val DISCOVERY_ATTEMPTS = 10
        private const val DISCOVERY_DELAY_MS = 300L
        private const val TCP_REACHABILITY_TIMEOUT_MS = 200
    }

    private val launchMutex = Mutex()

    val binaryPath: String
        get() = "${context.applicationInfo.nativeLibraryDir}/$SERVER_BIN"

    /**
     * Full adb shell command the user runs on their host to launch the
     * daemon in ADB mode. Shown verbatim in the UI so copy-paste Just Works.
     */
    fun adbLaunchCommand(): String = binaryPath

    /**
     * Why the daemon refused this app on the last attempt (uid / signing
     * certificate not trusted), or null. Set when [ensureRunning] returns
     * false because of a rejection rather than an unreachable daemon, so the
     * UI can show the reason instead of a generic timeout.
     */
    val lastRejectionReason: String?
        get() = daemonClient.lastRejection?.reason

    /** Ensure a privileged daemon is running and connected. Idempotent. */
    suspend fun ensureRunning(): Boolean = withContext(Dispatchers.IO) {
        launchMutex.withLock { ensureRunningLocked(allowMismatchRetry = true) }
    }

    /**
     * Locked body of [ensureRunning]. Split out so we can recurse exactly
     * once on a protocol mismatch / stale-daemon rejection — a second one
     * on the retry means the freshly-launched daemon is also incompatible,
     * which is a real bug (stale binary in the APK, daemon built for another
     * signing key), not a stale daemon left over from a previous build.
     */
    private suspend fun ensureRunningLocked(allowMismatchRetry: Boolean): Boolean {
        val outcome = daemonClient.connectDetailed()
        when (outcome) {
            DaemonClient.ConnectFailure.Ok -> {
                if (!shouldRelaunch()) return true
                val info = daemonClient.daemonInfo.value
                Log.w(TAG,
                    "relaunch needed: connected runner=${info?.runner} " +
                        "launcher=${info?.launcher} commit=${info?.gitCommit} " +
                        "→ target_mode=${shellExecutor.mode}"
                )
                // The old daemon may be running as a uid we can't kill from
                // here (e.g. user just downgraded ROOT → SHIZUKU). Ask it
                // to quit itself via the exit cmd — any uid can call
                // process::exit on its own pid. Use the blocking variant so
                // the bytes hit the wire before we close the socket.
                daemonClient.requestExitBlocking()
                daemonClient.disconnect()
                waitForTcpReleased()
            }

            DaemonClient.ConnectFailure.Rejected -> {
                // The daemon does not trust this app (uid or APK signing
                // certificate). Respawning only helps when the listener is a
                // stale daemon from another build — e.g. built for the
                // release key while this is a debug install. A daemon from
                // this very build rejecting us won't change its mind, so
                // surface the reason instead of looping relaunches.
                val rejection = daemonClient.lastRejection
                val sameBuild = rejection != null && appGitCommit.isNotEmpty() &&
                    rejection.gitCommit.equals(appGitCommit, ignoreCase = true)
                if (sameBuild || !allowMismatchRetry || !canRelaunch()) {
                    Log.e(TAG, "daemon rejected this app (${rejection?.reason}) — giving up")
                    return false
                }
                Log.w(TAG,
                    "stale daemon (commit ${rejection?.gitCommit}) rejected this app, " +
                        "killing it and respawning"
                )
                pkillDaemons()
                waitForTcpReleased()
                return ensureRunningLocked(allowMismatchRetry = false)
            }

            DaemonClient.ConnectFailure.ProtocolMismatch -> {
                // A stale daemon from a previous APK build is still holding
                // the port and speaks an older wire protocol (e.g. the
                // pre-v7 HMAC handshake). ROOT/SHIZUKU can SIGKILL it and
                // respawn; ADB-mode daemons are user-owned, so we just
                // surface the failure.
                if (!allowMismatchRetry) {
                    Log.e(TAG, "second protocol mismatch — daemon and app still incompatible, giving up")
                    return false
                }
                if (!canRelaunch()) {
                    Log.w(TAG, "protocol mismatch in ${shellExecutor.mode} mode — please restart the daemon manually")
                    return false
                }
                Log.w(TAG, "protocol mismatch detected, killing stale daemon and respawning")
                pkillDaemons()
                waitForTcpReleased()
                return ensureRunningLocked(allowMismatchRetry = false)
            }

            DaemonClient.ConnectFailure.IoError -> {
                // Daemon not reachable (yet). Fall through to launch.
            }
        }

        return when (shellExecutor.mode) {
            PrivilegeMode.ROOT -> launchViaLibsu()
            PrivilegeMode.SHIZUKU -> launchViaShizuku()
            PrivilegeMode.ADB -> pollConnect("ADB")
            PrivilegeMode.BASIC -> false
        }
    }

    /**
     * True when the connected daemon should be torn down before we start a
     * new one. Two triggers:
     *
     * 1. **Runner mismatch** — user switched privilege mode (e.g. ROOT →
     *    SHIZUKU), but the listener is still held by the old daemon whose
     *    uid bucket no longer matches the requested mode. Without this
     *    check `connect()` succeeds against the stale daemon and the new
     *    privilege flow never runs.
     * 2. **Commit mismatch** — APK upgrade replaced the binary on disk but
     *    the previous instance is still alive.
     *
     * Only ROOT and SHIZUKU can relaunch — ADB-launched daemons are owned
     * by the user, so we leave them alone and the UI surfaces the mismatch.
     */
    private fun shouldRelaunch(): Boolean {
        if (!canRelaunch()) return false
        val info = daemonClient.daemonInfo.value ?: return false

        val expectedRunner = when (shellExecutor.mode) {
            PrivilegeMode.ROOT -> "root"
            PrivilegeMode.SHIZUKU -> "shell"
            else -> return false
        }
        if (info.runner != expectedRunner) return true

        if (appGitCommit.isNotEmpty() && info.gitCommit.isNotEmpty() &&
            !info.gitCommit.equals(appGitCommit, ignoreCase = true)) {
            return true
        }
        return false
    }

    /** Only ROOT / SHIZUKU daemons are ours to kill and respawn. */
    private fun canRelaunch(): Boolean =
        shellExecutor.mode == PrivilegeMode.ROOT || shellExecutor.mode == PrivilegeMode.SHIZUKU

    /**
     * Poll until 127.0.0.1:9876 stops accepting connections, giving the old
     * daemon enough time to drop its listener after we sent `cmd:exit` or
     * pkill'd it. The daemon's accept loop ticks every ~200 ms checking
     * `exit_flag`; 1.5 s is comfortably above worst case.
     *
     * If the port never closes (rare — daemon stuck or pkill couldn't reach
     * it), proceed anyway: the new daemon will then fail to bind with
     * EADDRINUSE and the launcher will report failure to the caller.
     */
    private suspend fun waitForTcpReleased(maxWaitMs: Long = 1500L) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (!isTcpReachable()) {
                Log.i(TAG, "old daemon tcp port released")
                return
            }
            delay(100)
        }
        Log.w(TAG, "old daemon tcp port still reachable after ${maxWaitMs}ms — proceeding anyway")
    }

    private suspend fun isTcpReachable(): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(DaemonClient.TCP_HOST, DaemonClient.TCP_PORT),
                    TCP_REACHABILITY_TIMEOUT_MS)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    suspend fun shutdown() {
        // Blocking variant so the `exit` cmd is flushed to the socket before we
        // disconnect — the fire-and-forget requestExit() loses that race and the
        // graceful-exit path silently falls through to the pkill fallback.
        daemonClient.requestExitBlocking()
        daemonClient.disconnect()
        delay(500)
        pkillDaemons()
    }

    /**
     * Kill any lingering daemon processes. Covers upgrade leftovers (v1 -> v2),
     * daemons built for another signing key, and mode-switch stragglers. No-op if
     * nothing matches. Called both from [shutdown] (post-graceful fallback)
     * and before exec in [launchViaLibsu]/[launchViaShizuku].
     *
     * Routes through the current [ShellExecutor] so Shizuku mode gets its
     * privileged shell (shell or root uid) instead of the app-uid libsu path,
     * which can't kill a root-owned daemon. Falls back to libsu for ROOT mode
     * and skips entirely for ADB/BASIC.
     */
    private suspend fun pkillDaemons() {
        // Match new and legacy names so an upgrade from libopenmonitor-server.so
        // doesn't leave the old daemon running alongside the new one.
        val cmd = "pkill -9 -f libopenmonitor-daemon 2>/dev/null; " +
            "pkill -9 -f openmonitor-daemon 2>/dev/null; " +
            "pkill -9 -f libopenmonitor-server 2>/dev/null; " +
            "pkill -9 -f openmonitor-server 2>/dev/null"
        when (shellExecutor.mode) {
            PrivilegeMode.SHIZUKU -> runCatching { shellExecutor.execute(cmd) }
            PrivilegeMode.ROOT -> runCatching { Shell.cmd(cmd).exec() }
            PrivilegeMode.ADB, PrivilegeMode.BASIC -> Unit
        }
    }

    private suspend fun launchViaLibsu(): Boolean {
        // Kill stale/legacy daemon before exec'ing a fresh one. We only reach
        // here after the fast-path connect() in ensureRunning() already failed,
        // so any surviving process is either incompatible or zombie.
        pkillDaemons()

        val cmd = buildRootLaunchCommand()
        val launched = try {
            val result = Shell.cmd(cmd).exec()
            // Log stdout + exitcode + stderr regardless of success so
            // post-mortem debugging doesn't have to guess. libsu's
            // "failure" can mean exit != 0 with empty stderr (some
            // shell builds), in which case stdout + exitcode are the
            // only diagnostic signal.
            Log.i(TAG,
                "libsu launch result: code=${result.code} " +
                    "out=${result.out.joinToString("|").take(200)} " +
                    "err=${result.err.joinToString("|").take(200)}"
            )
            if (result.isSuccess) {
                Log.i(TAG, "daemon launched via libsu: $binaryPath")
                true
            } else {
                Log.e(TAG, "libsu launch reported non-zero exit (${result.code}) — proceeding to pollConnect anyway, the daemon may still have forked")
                // Don't return false here. With our `cmd &; echo done`
                // form the daemon really IS launched as long as the
                // shell fork succeeded; libsu's `code` field is just
                // wonky on some MIUI / OPPO toybox builds. Let
                // pollConnect decide whether the daemon's socket
                // actually came up.
                true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "libsu launch threw: ${e.message}")
            false
        }
        if (!launched) return false

        return pollConnect("libsu")
    }

    private fun buildRootLaunchCommand(): String {
        // Daemon launch via libsu's long-running su shell.
        //
        // Three concerns to satisfy simultaneously:
        //   1. The daemon must NOT inherit libsu's pipe fds — otherwise
        //      libsu's stdout reader blocks waiting for EOF that only
        //      arrives when the daemon dies. → `</dev/null >/dev/null 2>&1`.
        //   2. The daemon must run independently of libsu's shell —
        //      otherwise the shell tracks the daemon as a foreground
        //      job and waits for it. → `&`.
        //   3. libsu's pipe-based command feed needs a definite
        //      stdout terminator so its internal sentinel can fire
        //      and mark this command as complete. → trailing
        //      `echo om-daemon-launched`.
        //
        // Earlier subshell wrapper `( setsid ... & )` was logged as
        // "libsu launch failed" on Xiaomi MIUI — libsu's exec
        // reports failure when the parsed line ends in a subshell
        // group, even though the daemon itself launches fine. The
        // simpler form below avoids the subshell while still giving
        // libsu a clean completion sentinel.
        return "${shellQuote(binaryPath)} " +
            "</dev/null >/dev/null 2>&1 & echo om-daemon-launched"
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /**
     * Shizuku mode — ask Shizuku's [ShellUserService] to exec our binary.
     * The daemon double-forks (parent exits immediately) so the IPC
     * executeCommand call returns immediately after the first fork; the
     * surviving child runs under Shizuku's uid (2000 or 0) and binds its
     * socket. The data dir is derived from uid inside the daemon.
     */
    private suspend fun launchViaShizuku(): Boolean {
        // Kill stale/legacy daemon before exec'ing a fresh one (same rationale
        // as launchViaLibsu — we only get here when connect() already failed).
        pkillDaemons()

        // Same stdio-detach + background-fork pattern as the libsu
        // path. See buildRootLaunchCommand for the rationale.
        val cmd = "'$binaryPath' </dev/null >/dev/null 2>&1 & echo om-daemon-launched"
        val result = try {
            shellExecutor.execute(cmd)
        } catch (e: Throwable) {
            Log.e(TAG, "Shizuku exec threw: ${e.message}")
            return false
        }
        if (result.exitCode != 0) {
            Log.e(TAG, "Shizuku launch exit=${result.exitCode} stderr=${result.stderr}")
            return false
        }
        Log.i(TAG, "daemon launched via Shizuku shell")
        return pollConnect("Shizuku")
    }

    /**
     * Poll [DaemonClient.connectDetailed] up to [DISCOVERY_ATTEMPTS] times,
     * waiting [DISCOVERY_DELAY_MS] between each attempt. Returns true on
     * first successful connection, false right away if the daemon rejects
     * this app (polling again would not change its answer).
     */
    private suspend fun pollConnect(label: String): Boolean {
        Log.i(TAG, "$label: polling daemon socket")
        repeat(DISCOVERY_ATTEMPTS) {
            when (daemonClient.connectDetailed()) {
                DaemonClient.ConnectFailure.Ok -> return true
                DaemonClient.ConnectFailure.Rejected -> {
                    Log.e(TAG, "$label: daemon rejected this app: ${daemonClient.lastRejection?.reason}")
                    return false
                }
                DaemonClient.ConnectFailure.IoError,
                DaemonClient.ConnectFailure.ProtocolMismatch -> Unit
            }
            delay(DISCOVERY_DELAY_MS)
        }
        Log.w(TAG, "$label: daemon not reachable after ${DISCOVERY_ATTEMPTS * DISCOVERY_DELAY_MS}ms")
        return false
    }
}
