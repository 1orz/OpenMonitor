package com.cloudorz.openmonitor.core.data.ipc

import com.cloudorz.openmonitor.core.data.datasource.BasicModeSnapshotSource
import com.cloudorz.openmonitor.core.data.datasource.ForegroundAppDataSource
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Domain-model Flow backed by [DaemonClient].
 *
 * Feature repositories depend on this and project out the fields they care
 * about (`.map { it.cpuLoadPercent }` / `.map { it.fpsData }` / ...). The
 * deduplication knob is [distinctUntilChanged] on the feature side -- we
 * don't want this data source to hide real-state updates.
 *
 * Replaces the old `AggregatedMonitorDataSource.collectSnapshot()` polling
 * entry point.
 */
@Singleton
class MonitorDataSource @Inject constructor(
    private val daemonClient: DaemonClient,
    private val basicModeSnapshotSource: BasicModeSnapshotSource,
    private val foregroundAppDataSource: ForegroundAppDataSource,
) {
    // App-lifetime scope for the shared snapshot stream. Mirrors the
    // self-owned-scope pattern used by DaemonClient / FpsRecordingManager.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Hot stream of the latest snapshot. While the daemon is connected this
     * tracks its ~500 ms subscription stream; while it's not (BASIC mode, or
     * a privileged mode mid-launch) we fall back to the periodic synthetic
     * snapshot from [BasicModeSnapshotSource] so the UI still sees fresh
     * battery / mem / cpu-freq numbers from the Android Framework APIs.
     *
     * Shared across all feature repositories (cpu / mem / gpu / battery /
     * thermal / proc-top / threads) so the expensive [MonitorSnapshotAdapter.toDomain]
     * transform — which rebuilds the process list with a regex match per
     * process — runs once per tick instead of once per collector. replay = 1
     * gives late subscribers the latest frame immediately; WhileSubscribed(5s)
     * keeps the upstream alive across brief screen transitions.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val snapshots: Flow<MonitorSnapshot> = daemonClient.connected
        .flatMapLatest { connected ->
            if (connected) daemonClient.snapshots.map(MonitorSnapshotAdapter::toDomain)
            else basicModeSnapshotSource.snapshots
        }
        .shareIn(scope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    /** Matches daemon connectivity -- consumers can gate UI to BASIC fallback. */
    val connected: StateFlow<Boolean> = daemonClient.connected

    /**
     * One-shot read of the most recent snapshot as a domain [MonitorSnapshot].
     * Without a daemon, falls back to the last BASIC synthetic snapshot.
     * Returns `null` when neither has produced anything yet.
     */
    fun latestSnapshot(): MonitorSnapshot? {
        // DaemonClient never resets its replay cache on disconnect, so the
        // connection state decides — not cache emptiness — or a stale daemon
        // frame would shadow the BASIC snapshot forever.
        if (!daemonClient.connected.value) return latestBasicSnapshot()
        val raw = daemonClient.snapshots.replayCache.firstOrNull() ?: return null
        return MonitorSnapshotAdapter.toDomain(raw)
    }

    /** BASIC synthetic snapshot, ignored once it is older than a few ticks. */
    private fun latestBasicSnapshot(): MonitorSnapshot? =
        basicModeSnapshotSource.latest
            ?.takeIf { System.currentTimeMillis() - it.timestamp < BASIC_SNAPSHOT_MAX_AGE_MS }

    /**
     * Foreground package reported by the daemon (via [DaemonSnapshot.focus.pkg]),
     * or — with no daemon — polled from UsageStats (needs usage access).
     * Emits null when unknown.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun foregroundPackage(): Flow<String?> = daemonClient.connected
        .flatMapLatest { connected ->
            if (connected) {
                daemonClient.snapshots.map { snap -> snap.focus.pkg.takeIf { it.isNotEmpty() } }
            } else {
                foregroundAppDataSource.observeForeground()
            }
        }

    /**
     * One-shot read of the latest daemon focus as `(pkg, userId)`.
     *
     * `userId` is the Android multi-user ID (`0` for the owner, `999` for a
     * ColorOS 分身, etc.); pair it with a process's `u<N>_a<app>` user or
     * `/proc/PID/status` Uid to disambiguate clones sharing a package name.
     *
     * Returns null when the daemon is not connected, no snapshot has arrived
     * yet, or the daemon hasn't identified a foreground package.
     */
    fun latestForegroundFocus(): Pair<String, Int>? {
        val snap = daemonClient.snapshots.replayCache.firstOrNull() ?: return null
        val pkg = snap.focus.pkg
        if (pkg.isEmpty()) return null
        return pkg to snap.focus.userId
    }

    /**
     * Screen-interactive state reported by the daemon (via [DaemonSnapshot.focus.screenOn]),
     * or `PowerManager.isInteractive` when there is no daemon.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun screenInteractive(): Flow<Boolean> = daemonClient.connected
        .flatMapLatest { connected ->
            if (connected) {
                daemonClient.snapshots.map { snap -> snap.focus.screenOn }
            } else {
                foregroundAppDataSource.observeScreenInteractive()
            }
        }

    private companion object {
        const val BASIC_SNAPSHOT_MAX_AGE_MS = 10_000L
    }

    // ---- Topic subscriptions (on-demand sampling) ---------------------

    /** Active-subscriber counts per topic. When a count transitions
     *  0 → 1 we flip the daemon flag on; 1 → 0 flips it off. */
    private val thermalZoneSubs = AtomicInteger(0)
    private val procTopSubs = AtomicInteger(0)
    private val threadsSubs = ConcurrentThreadsSubs { pid -> daemonClient.setTopics(threadsPid = pid) }

    /**
     * Stream of full thermal-zone lists. The first collector flips the
     * daemon's `thermal_zones` topic on; when the last collector cancels we
     * flip it off. Callers see one emission per snapshot tick while any
     * collector is active.
     */
    fun thermalZones(): Flow<List<ThermalZone>> =
        snapshots
            .mapNotNull { it.thermalZones }
            .onStart {
                if (thermalZoneSubs.incrementAndGet() == 1) {
                    daemonClient.setTopics(thermalZones = true)
                }
            }
            .onCompletion {
                if (thermalZoneSubs.decrementAndGet() == 0) {
                    daemonClient.setTopics(thermalZones = false)
                }
            }

    /**
     * Stream of top-N processes by CPU. Activates / deactivates the daemon's
     * `proc_top` topic with subscriber ref-counting.
     */
    fun topProcesses(): Flow<List<ProcessInfo>> =
        snapshots
            .mapNotNull { it.processTop }
            .onStart {
                if (procTopSubs.incrementAndGet() == 1) {
                    daemonClient.setTopics(procTop = true)
                }
            }
            .onCompletion {
                if (procTopSubs.decrementAndGet() == 0) {
                    daemonClient.setTopics(procTop = false)
                }
            }

    /**
     * Manual subscription handle for callers that live outside the Flow world
     * (e.g. [FpsRecordingManager] runs a long-lived coroutine that doesn't
     * collect a Flow). Increments the refcount on acquire; the returned
     * [AutoCloseable] decrements on close. Shares the counter with
     * [thermalZones] so simultaneous Flow-based and hold-based subscribers
     * aggregate correctly.
     */
    fun holdThermalZonesSubscription(): AutoCloseable =
        TopicHold(thermalZoneSubs) { on -> daemonClient.setTopics(thermalZones = on) }

    /** Manual hold handle that shares its refcount with [topProcesses]. */
    fun holdProcTopSubscription(): AutoCloseable =
        TopicHold(procTopSubs) { on -> daemonClient.setTopics(procTop = on) }

    /** Idempotent [AutoCloseable] wrapping a topic refcount. */
    private class TopicHold(
        private val counter: AtomicInteger,
        private val toggle: (Boolean) -> Unit,
    ) : AutoCloseable {
        private val released = AtomicBoolean(false)

        init {
            if (counter.incrementAndGet() == 1) toggle(true)
        }

        override fun close() {
            if (!released.compareAndSet(false, true)) return
            if (counter.decrementAndGet() == 0) toggle(false)
        }
    }

    /**
     * Stream of threads for the given pid. Only one pid can be sampled at a
     * time (the daemon topic is a single integer), so when multiple callers
     * subscribe to *different* pids the most recent one wins: only the newest
     * pid is sampled, and older subscribers get no emissions until theirs
     * becomes active again (when the newer subscribers leave).
     */
    fun threadsForPid(pid: Int): Flow<List<ThreadInfo>> = flow {
        threadsSubs.add(pid)
        try {
            snapshots
                .mapNotNull { snap ->
                    // Drop frames captured while the daemon was still
                    // sampling a previous pid — its `threadsOfPid` will
                    // still echo the old value for one tick.
                    if (snap.threadsOfPid == pid) snap.threads else null
                }
                .collect { emit(it) }
        } finally {
            threadsSubs.remove(pid)
        }
    }
}

/**
 * Tracks how many flows are subscribed to which pid's threads. Only one pid
 * is actually sampled at a time on the daemon (the topic is an int): the
 * most recently added pid is active, and when its last subscriber leaves
 * the most recently added remaining pid takes over (0 = off). [switchTo] is
 * invoked under the lock so the daemon sees switches in state order.
 */
internal class ConcurrentThreadsSubs(private val switchTo: (Int) -> Unit) {
    // Insertion-ordered so the newest remaining pid is `keys.last()`.
    private val counts = LinkedHashMap<Int, Int>()
    private var active = 0

    @Synchronized
    fun add(pid: Int) {
        // Re-insert so a re-subscribed pid counts as the newest.
        val cur = counts.remove(pid) ?: 0
        counts[pid] = cur + 1
        if (active != pid) {
            active = pid
            switchTo(pid)
        }
    }

    @Synchronized
    fun remove(pid: Int) {
        val cur = counts[pid] ?: return
        if (cur <= 1) counts.remove(pid) else counts[pid] = cur - 1
        if (pid != active || counts.containsKey(pid)) return
        active = counts.keys.lastOrNull() ?: 0
        switchTo(active)
    }
}
