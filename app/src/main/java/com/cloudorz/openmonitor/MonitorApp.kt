package com.cloudorz.openmonitor

import android.app.Application
import android.os.Build
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.cloudorz.openmonitor.core.data.ipc.DaemonHandshakeKey
import com.cloudorz.openmonitor.core.common.logging.AppLogSink
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.common.logging.LogLevelPref
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.repository.BatteryRepository
import com.cloudorz.openmonitor.core.ui.HapticFeedbackManager
import com.cloudorz.openmonitor.data.repository.ThemeSettingsRepository
import com.cloudorz.openmonitor.worker.DatabaseCleanupWorker
import com.topjohnwu.superuser.Shell
import dagger.hilt.android.HiltAndroidApp
import org.lsposed.hiddenapibypass.HiddenApiBypass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class MonitorApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    // Eagerly construct so its init block syncs BatteryDisplayConfig at startup.
    @Inject
    lateinit var themeSettingsRepository: ThemeSettingsRepository

    @Inject
    lateinit var daemonClient: DaemonClient

    // Eagerly construct so its init block binds the BASIC-mode battery
    // recorder on every process start (service restart, boot), not only
    // when a battery/overview screen happens to inject it.
    @Inject
    lateinit var batteryRepository: BatteryRepository

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L")
            } catch (t: Throwable) {
                Log.w("OM-MonitorApp", "HiddenApiBypass init failed", t)
            }
        }
        AppLogSink.setMinPriority(LogLevelPref.read(this))
        AppLogSink.init(filesDir)
        installCrashLogger()
        DaemonHandshakeKey.setFromHex(BuildConfig.DAEMON_HANDSHAKE_KEY)
        HapticFeedbackManager.init(this)
        scheduleDatabaseCleanup()
        syncLogLevelOnConnect()
    }

    /**
     * Re-push the persisted log level on every successful daemon connect.
     * The daemon's `MIN_PRIORITY` is in-memory-only; a daemon restart
     * resets it to its WARN default. Snapping back here keeps app and
     * daemon in step regardless of which side bounced.
     */
    private fun syncLogLevelOnConnect() {
        appScope.launch {
            daemonClient.connected.collect { connected ->
                if (connected) {
                    daemonClient.setLogLevel(LogLevelPref.read(this@MonitorApp))
                }
            }
        }
    }

    /**
     * Route uncaught exceptions through our own `OM-Crash` tag so the
     * daemon-side logtap archives them (tag-prefix filter). Keeps the
     * previous default handler in place so Android's system crash dialog
     * still runs.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("OM-Crash", "uncaught on ${thread.name}", throwable)
            } catch (_: Throwable) {
                // Don't mask the original exception if our own logger path
                // misbehaves; previous handler will still get it.
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun scheduleDatabaseCleanup() {
        val cleanupRequest = PeriodicWorkRequestBuilder<DatabaseCleanupWorker>(
            1, TimeUnit.DAYS,
        ).build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            DatabaseCleanupWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            cleanupRequest,
        )
    }

    companion object {
        init {
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_MOUNT_MASTER)
                    .setTimeout(15)
            )
        }
    }
}
