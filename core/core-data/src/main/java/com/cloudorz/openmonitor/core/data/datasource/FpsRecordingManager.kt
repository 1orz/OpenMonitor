package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.content.pm.PackageManager
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.DaemonInterest
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.data.repository.FpsRepository
import com.cloudorz.openmonitor.core.data.timeline.SessionTimelineRecorder
import com.cloudorz.openmonitor.core.model.fps.FpsThreadSample
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

enum class FpsRecordingState {
    IDLE,
    COUNTDOWN,
    RECORDING,
}

data class FpsRecordingInfo(
    val sessionId: Long = 0,
    val countdownSeconds: Int = 0,
    val elapsedSeconds: Long = 0,
    val durationLimitSeconds: Int = 0,
    val avgFps: Double = 0.0,
    val packageName: String = "",
    val appName: String = "",
) {
    val remainingSeconds: Long
        get() = if (durationLimitSeconds > 0) {
            (durationLimitSeconds - elapsedSeconds).coerceAtLeast(0)
        } else {
            0
        }
}

@Singleton
class FpsRecordingManager @Inject constructor(
    private val fpsDataSource: FpsDataSource,
    private val fpsRepository: FpsRepository,
    private val aggregatedMonitorDataSource: AggregatedMonitorDataSource,
    private val batteryDataSource: BatteryDataSource,
    private val cpuDataSource: CpuDataSource,
    private val gpuDataSource: GpuDataSource,
    private val thermalDataSource: ThermalDataSource,
    private val monitorDataSource: MonitorDataSource,
    private val daemonClient: DaemonClient,
    private val refreshIntervalProvider: RefreshIntervalProvider,
    private val sessionTimelineRecorder: SessionTimelineRecorder,
    @param:ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "OM-FpsRecordingMgr"
        private const val COUNTDOWN_SECONDS = 3
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(FpsRecordingState.IDLE)
    val state: StateFlow<FpsRecordingState> = _state.asStateFlow()

    private val _info = MutableStateFlow(FpsRecordingInfo())
    val info: StateFlow<FpsRecordingInfo> = _info.asStateFlow()

    private var recordingJob: Job? = null
    private var elapsedTickerJob: Job? = null
    private var fpsAccumulator = mutableListOf<Double>()
    private var powerAccumulator = mutableListOf<Double>()
    private var recordingStartTime = 0L
    private val finishing = AtomicBoolean(false)

    init {
        // Each frame row stores CPU / GPU / memory / thermal / process data,
        // so keep every daemon collector running for the whole session (from
        // the countdown on, so the first rows aren't stale) — even when only
        // the FPS overlay is open and the main UI is in the background.
        // Driven by the state flow so stop / auto-stop / restart can't race
        // each other into a stale declaration.
        scope.launch {
            _state.map { it != FpsRecordingState.IDLE }
                .distinctUntilChanged()
                .collect { active ->
                    daemonClient.setInterest(
                        DaemonInterest.OWNER_FPS_RECORDING,
                        if (active) DaemonInterest.ALL else null,
                    )
                }
        }
    }

    fun startRecording(durationSeconds: Int) {
        if (_state.value != FpsRecordingState.IDLE) return

        finishing.set(false)
        _state.value = FpsRecordingState.COUNTDOWN
        _info.value = FpsRecordingInfo(
            durationLimitSeconds = durationSeconds,
            countdownSeconds = COUNTDOWN_SECONDS,
        )

        recordingJob = scope.launch {
            // Countdown phase
            for (i in COUNTDOWN_SECONDS downTo 1) {
                _info.value = _info.value.copy(countdownSeconds = i)
                delay(1000)
            }

            // Start actual recording
            fpsAccumulator.clear()
            powerAccumulator.clear()
            recordingStartTime = System.currentTimeMillis()

            // Render resolution comes from the daemon's last SurfaceFlinger
            // probe of the foreground BLAST/buffer layer — this is the actual
            // render target (often lower than the device screen for games),
            // which is what FPS analysis cares about. Empty when the daemon
            // hasn't latched a layer yet; UI hides the row in that case.
            val sessionId = fpsRepository.startSession(
                packageName = "",
                appName = "",
                mode = "FLOAT",
                viewSize = fpsDataSource.getRenderResolution().orEmpty(),
            )

            _state.value = FpsRecordingState.RECORDING
            _info.value = _info.value.copy(
                sessionId = sessionId,
                countdownSeconds = 0,
                elapsedSeconds = 0,
            )

            // CPU cluster topology is static; fetch once per session and reuse
            // for the per-tick cycles/sec computation. Empty list = couldn't
            // resolve clusters → cycles column stays empty (chart will hide).
            val clusterCoreIndices: List<List<Int>> = try {
                cpuDataSource.getStaticStatus().clusters.map { it.coreIndices }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                emptyList()
            }

            Log.d(TAG, "Recording started, sessionId=$sessionId, limit=${durationSeconds}s")

            // Independent ticker for elapsed time — updates UI every second precisely
            elapsedTickerJob = scope.launch {
                while (true) {
                    delay(1000)
                    val elapsed = (System.currentTimeMillis() - recordingStartTime) / 1000
                    val avg = if (fpsAccumulator.isNotEmpty()) fpsAccumulator.average() else 0.0
                    _info.value = _info.value.copy(elapsedSeconds = elapsed, avgFps = avg)

                    // Auto-stop when reaching duration limit
                    if (durationSeconds in 1..elapsed) {
                        Log.d(TAG, "Duration limit reached, auto-stopping")
                        // Run on a fresh coroutine: finishRecording cancels this
                        // ticker job, which would abort the endSession() write.
                        scope.launch { finishRecording(sessionId) }
                        return@launch
                    }
                }
            }

            // Hold daemon topic subscriptions for the full recording window.
            // The sampling loop reads `thermalZones` / `processTop` via the
            // aggregated snapshot; without these holds the daemon wouldn't
            // populate those fields unless some other UI surface happened to
            // be collecting. See [MonitorDataSource.holdThermalZonesSubscription].
            val thermalHold = monitorDataSource.holdThermalZonesSubscription()
            val procHold = monitorDataSource.holdProcTopSubscription()
            val threadSamplerJob = launchThreadSampler(sessionId)
            // Cellular / thermal / charger / refresh-rate events for the
            // session timeline, stamped on the same wall clock as the frames.
            val timelineJob = sessionTimelineRecorder.launchIn(this, sessionId, recordingStartTime)
            try {
                // Sampling loop: collect data independently of UI timer
                while (_state.value == FpsRecordingState.RECORDING) {
                    try {
                        val fpsData = fpsDataSource.getDaemonFps()

                        // Collect system metrics in parallel with FPS
                        val snapshot = try { aggregatedMonitorDataSource.collectSnapshot() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        val battery = try { batteryDataSource.getBatteryStatus() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        val gpuInfo = try { gpuDataSource.getGpuInfo() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        // GPU temperature lives in the daemon snapshot's always-on
                        // CpuBlock / GpuBlock summary fields; only fall back to a
                        // zone-enumeration read when the snapshot was missing it.
                        val gpuTemp = snapshot?.gpuTempCelsius
                            ?: try { thermalDataSource.getGpuTemperature() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

                        // Per-core frequencies (MHz) for the recording schema's
                        // existing frequency column. Cycles no longer derive from
                        // these — see below.
                        val coreCount = try { cpuDataSource.getCpuCoreCount() } catch (e: CancellationException) { throw e } catch (_: Exception) { 0 }
                        val coreFreqsKHz = mutableListOf<Long>()
                        for (i in 0 until coreCount) {
                            try {
                                coreFreqsKHz.add(cpuDataSource.getCoreInfo(i).currentFreqKHz)
                            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                                coreFreqsKHz.add(0L)
                            }
                        }
                        val coreFreqs = coreFreqsKHz.map { it / 1000 } // MHz for the schema

                        // Cluster cycles/sec = sum of the daemon's real per-core
                        // cycles over each cluster. The daemon computes them in a
                        // single window from PMU counters or a time_in_state
                        // residency integral — no more load × instantaneous-freq
                        // estimate, and no cross-process window mismatch.
                        val coreCycles = snapshot?.cpuCoreCyclesPerSec
                        val clusterCyclesPerSec = if (clusterCoreIndices.isNotEmpty() && !coreCycles.isNullOrEmpty()) {
                            clusterCoreIndices.map { indices ->
                                indices.sumOf { i -> (coreCycles.getOrNull(i) ?: 0L).coerceAtLeast(0L) }
                            }
                        } else emptyList()
                        val cycleSource = snapshot?.cpuCycleSource ?: 0

                        if (fpsData != null) {
                            fpsAccumulator.add(fpsData.fps)

                            val pw = battery?.powerW?.let { abs(it) } ?: 0.0
                            if (pw > 0) powerAccumulator.add(pw)

                            // Extract package from fps layer and resolve app name
                            val pkg = extractPackageFromLayer(fpsData.window)
                            if (pkg.isNotEmpty() && pkg != _info.value.packageName) {
                                val name = resolveAppName(pkg)
                                val version = resolveAppVersion(pkg)
                                _info.value = _info.value.copy(packageName = pkg, appName = name)
                                // Persist to DB session (keeps latest app as session-level label)
                                try {
                                    fpsRepository.updateSessionAppInfo(sessionId, pkg, name, version)
                                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                                    Log.w(TAG, "Failed to update session app info", e)
                                }
                            }

                            // Frame time is the real worst present-to-present
                            // interval for the window (SurfaceFlinger --latency),
                            // already populated on fpsData by the snapshot adapter.
                            // Never synthesize 1000/fps: that's the reciprocal of a
                            // windowed *average* and erases the very frame spikes a
                            // frame-time chart exists to surface.
                            fpsRepository.recordFrameRich(
                                sessionId = sessionId,
                                fpsData = fpsData,
                                cpuLoad = snapshot?.cpuLoadPercent ?: 0.0,
                                cpuTemp = snapshot?.cpuTempCelsius ?: 0.0,
                                gpuLoad = snapshot?.gpuLoadPercent ?: gpuInfo?.loadPercent ?: 0.0,
                                gpuTemp = gpuTemp ?: 0.0,
                                gpuFreqMhz = snapshot?.gpuFreqMhz ?: gpuInfo?.currentFreqMHz?.toInt() ?: 0,
                                batteryCapacity = battery?.capacity ?: 0,
                                batteryCurrentMa = battery?.currentMa ?: 0,
                                batteryTemp = battery?.temperatureCelsius ?: 0.0,
                                powerW = pw,
                                cpuCoreLoads = snapshot?.cpuCoreLoads ?: emptyList(),
                                cpuCoreFreqs = coreFreqs,
                                packageName = _info.value.packageName,
                                ddrFreqMbps = snapshot?.ddrFreqMbps ?: 0,
                                memUsedMb = snapshot?.memUsedMb ?: 0,
                                memTotalMb = snapshot?.memTotalMb ?: 0,
                                cpuClusterCyclesPerSec = clusterCyclesPerSec,
                                cycleSource = cycleSource,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Sample failed", e)
                    }

                    // Honor the user's collection interval so "提高数据采样率"
                    // (采集间隔=快/500ms) actually doubles the recording rate.
                    // The daemon pushes snapshots at this same interval, so
                    // sampling faster than it would only re-read stale data.
                    // Bounded to [500, 1000] ms: never slower than the old 1 Hz
                    // (recordings shouldn't get coarser than before), never
                    // faster than the daemon's 500 ms fps window.
                    val sampleMs = refreshIntervalProvider.intervalMs.value.coerceIn(500L, 1000L)
                    delay(sampleMs)
                }
            } finally {
                timelineJob.cancel()
                threadSamplerJob.cancel()
                procHold.close()
                thermalHold.close()
            }
        }
    }

    /**
     * Watches the foreground app's pid via `processTop` and persists the
     * daemon's `threads_pid` stream into `fps_thread_samples` while the
     * recording is active. Re-subscribes when the pid changes (app switch
     * during a session). Throttles writes to ~1 Hz — daemon snapshots arrive
     * at 500 ms but `proc_sampler` only refreshes thread data once per second
     * anyway, so the second tick within a window is a duplicate.
     */
    private fun CoroutineScope.launchThreadSampler(sessionId: Long): Job = launch {
        var currentPid = -1
        var collectJob: Job? = null
        while (_state.value == FpsRecordingState.RECORDING) {
            val pkg = _info.value.packageName
            val pid = if (pkg.isBlank()) -1 else {
                monitorDataSource.latestSnapshot()?.processTop
                    ?.firstOrNull { it.packageName == pkg }?.pid ?: -1
            }
            if (pid != currentPid) {
                collectJob?.cancel()
                currentPid = pid
                if (pid > 0) {
                    collectJob = launch {
                        var lastWrite = 0L
                        monitorDataSource.threadsForPid(pid).collect { threads ->
                            if (threads.isEmpty()) return@collect
                            val now = System.currentTimeMillis()
                            if (now - lastWrite < 950L) return@collect
                            lastWrite = now
                            val samples = threads.map { t ->
                                FpsThreadSample(
                                    timestamp = now,
                                    tid = t.tid,
                                    name = t.name,
                                    cpuPct = t.cpuLoadPercent,
                                )
                            }
                            try {
                                fpsRepository.appendThreadSamples(sessionId, samples)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to append thread samples", e)
                            }
                        }
                    }
                }
            }
            delay(1000L)
        }
        collectJob?.cancel()
    }

    fun stopRecording() {
        if (_state.value != FpsRecordingState.RECORDING && _state.value != FpsRecordingState.COUNTDOWN) return

        val wasCountdown = _state.value == FpsRecordingState.COUNTDOWN
        val sessionId = _info.value.sessionId

        // Set IDLE *before* cancel so the while-loop condition sees it immediately
        _state.value = FpsRecordingState.IDLE

        recordingJob?.cancel()
        recordingJob = null
        elapsedTickerJob?.cancel()
        elapsedTickerJob = null

        if (wasCountdown) {
            _info.value = FpsRecordingInfo()
            return
        }

        scope.launch {
            finishRecording(sessionId)
        }
    }

    private suspend fun finishRecording(sessionId: Long) {
        if (!finishing.compareAndSet(false, true)) return
        // A duplicate finish (auto-stop racing a manual stop) that arrives
        // after the first one already reset _info must not re-write the
        // session with the cleared accumulators (avgFps = 0).
        if (_info.value.sessionId != sessionId) {
            finishing.set(false)
            return
        }
        try {
            _state.value = FpsRecordingState.IDLE
            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
            recordingJob?.cancel()
            recordingJob = null
            val durationSeconds = ((System.currentTimeMillis() - recordingStartTime) / 1000).toInt()
            val avgFps = if (fpsAccumulator.isNotEmpty()) fpsAccumulator.average() else 0.0
            val avgPower = if (powerAccumulator.isNotEmpty()) powerAccumulator.average() else 0.0

            try {
                // NonCancellable: the session summary must be persisted even if
                // the calling coroutine is cancelled mid-write.
                withContext(NonCancellable) {
                    fpsRepository.endSession(
                        sessionId = sessionId,
                        avgFps = avgFps,
                        avgPowerW = avgPower,
                        durationSeconds = durationSeconds,
                    )
                }
                Log.d(TAG, "Recording finished, sessionId=$sessionId, avgFps=%.1f, ${durationSeconds}s".format(avgFps))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.e(TAG, "Failed to end session", e)
            }
        } finally {
            _info.value = FpsRecordingInfo()
            fpsAccumulator.clear()
            powerAccumulator.clear()
            finishing.set(false)
        }
    }

    private fun extractPackageFromLayer(layer: String): String {
        if (layer.isBlank()) return ""
        val bracketMatch = Regex("""\[([a-zA-Z][a-zA-Z0-9_.]*)/""").find(layer)
        if (bracketMatch != null) return bracketMatch.groupValues[1]
        val dashMatch = Regex("""- ([a-zA-Z][a-zA-Z0-9_.]*)/""").find(layer)
        if (dashMatch != null) return dashMatch.groupValues[1]
        val slashMatch = Regex("""([a-zA-Z][a-zA-Z0-9_.]*)/[a-zA-Z]""").find(layer)
        if (slashMatch != null) return slashMatch.groupValues[1]
        return ""
    }

    private fun resolveAppName(packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    private fun resolveAppVersion(packageName: String): String {
        return try {
            val pi = context.packageManager.getPackageInfo(packageName, 0)
            val versionName = pi.versionName ?: ""
            val versionCode = pi.longVersionCode
            if (versionName.isNotEmpty()) "$versionName ($versionCode)" else versionCode.toString()
        } catch (_: PackageManager.NameNotFoundException) {
            ""
        }
    }
}
