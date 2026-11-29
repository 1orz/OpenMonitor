package com.cloudorz.openmonitor.core.data.ipc

import com.cloudorz.openmonitor.core.model.fps.FpsData
import com.cloudorz.openmonitor.core.model.memory.MemoryInfo
import com.cloudorz.openmonitor.core.model.memory.ZramStats
import com.cloudorz.openmonitor.core.model.monitor.MonitorSnapshot
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ProcessState
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import com.cloudorz.openmonitor.core.model.thermal.ThermalZone
import com.cloudorz.openmonitor.daemon.DaemonSnapshot

/**
 * Translates the daemon's [DaemonSnapshot] (JSON wire format) into the domain
 * [MonitorSnapshot] expected by feature Repositories.
 *
 * We keep the domain model fields (nullable, richer names) separate from the
 * wire format so the daemon can evolve without churning feature code. Missing
 * sentinel values (`-1` in the snapshot) map to `null` domain fields.
 */
object MonitorSnapshotAdapter {

    fun toDomain(snap: DaemonSnapshot): MonitorSnapshot {
        val coreLoads = snap.cpu.load.takeWhile { it >= 0 }.map { it.toDouble() }
        val coreFreqs = snap.cpu.freq.takeWhile { it >= 0 }.map { it }
        // Per-core cycles/sec from the daemon (indexed by core; -1 for a core
        // with no reading this window — kept raw, the recorder coerces to 0
        // when summing per cluster). Trim to the present-core count.
        val coreCycles = snap.cpu.coreCyclesPerSec
            .take(coreLoads.size)
            .takeIf { coreLoads.isNotEmpty() && snap.cpu.coreCyclesPerSec.isNotEmpty() }

        val cpuAvg: Double? = if (coreLoads.isEmpty()) null else coreLoads.average()

        return MonitorSnapshot(
            cpuLoadPercent = cpuAvg,
            cpuCoreLoads = coreLoads.takeIf { it.isNotEmpty() },
            cpuCoreFreqs = coreFreqs.takeIf { it.isNotEmpty() },
            cpuCoreCyclesPerSec = coreCycles,
            cpuCycleSource = snap.cpu.cycleSource,
            gpuLoadPercent = snap.gpu.load.takeIf { it >= 0 }?.toDouble(),
            gpuFreqMhz = snap.gpu.freq.takeIf { it >= 0 },
            cpuTempCelsius = snap.cpu.tempX10.takeIf { it >= 0 }?.let { it / 10.0 },
            gpuTempCelsius = snap.gpu.tempX10.takeIf { it >= 0 }?.let { it / 10.0 },
            batteryCurrentMa = snap.batt.currentMa.takeIf { it != 0 || snap.batt.status != 0 },
            batteryCurrentUa = (snap.batt.currentMa.takeIf { it != 0 }?.toLong() ?: 0L)
                .times(1000L)
                .toInt()
                .takeIf { it != 0 },
            batteryCurrentRaw = snap.batt.currentRaw.takeIf { it != Long.MIN_VALUE },
            batteryVoltageUv = snap.batt.voltageMv.takeIf { it > 0 }?.let { it * 1000 },
            batteryCapacity = snap.batt.capacity.takeIf { it in 0..100 },
            batteryTempX10 = snap.batt.tempX10.takeIf { it >= 0 },
            batteryStatusCode = snap.batt.status.takeIf { it != 0 },
            ddrFreqMbps = snap.mem.ddrMbps.takeIf { it >= 0 },
            memTotalMb = snap.mem.totalMb.takeIf { it >= 0 },
            memUsedMb = if (snap.mem.totalMb >= 0 && snap.mem.availMb >= 0) {
                (snap.mem.totalMb - snap.mem.availMb).coerceAtLeast(0)
            } else null,
            memoryDetail = buildMemoryInfo(snap),
            zramStats = buildZramStats(snap),
            fpsData = buildFpsData(snap),
            thermalZones = buildThermalZones(snap),
            processTop = buildProcessTop(snap),
            threads = buildThreads(snap),
            threadsOfPid = snap.procs.threadsOf.takeIf { it != 0 },
            daemonRunner = "rust-daemon",
            timestamp = snap.tsNs / 1_000_000L,
        )
    }

    private fun buildFpsData(snap: DaemonSnapshot): FpsData? {
        val fps = snap.fps.x100.takeIf { it >= 0 }?.let { it / 100.0 } ?: return null
        // Real worst present-to-present frame time for the window (ms), from
        // the daemon's `--latency` probe. `-1` (unavailable/idle) maps to 0 so
        // the frame-time chart's `> 0` guard hides empty samples rather than
        // plotting a fabricated value.
        val maxFrameTimeMs = snap.fps.frameTimeMaxX100
            .takeIf { it > 0 }
            ?.let { ((it + 50) / 100) }
            ?: 0
        val avgFrameTimeMs = snap.fps.frameTimeAvgX100
            .takeIf { it > 0 }
            ?.let { it / 100.0 }
            ?: 0.0
        // Real per-frame present-to-present series (ms) for the per-frame bar
        // chart; empty when the daemon had no `--latency` data this window.
        val frameTimesMs = if (snap.fps.frameTimesX100.isNotEmpty()) {
            IntArray(snap.fps.frameTimesX100.size) { (snap.fps.frameTimesX100[it] + 50) / 100 }
        } else {
            intArrayOf()
        }
        return FpsData(
            fps = fps,
            jankCount = snap.fps.jank,
            bigJankCount = snap.fps.bigJank,
            maxFrameTimeMs = maxFrameTimeMs,
            avgFrameTimeMs = avgFrameTimeMs,
            frameTimesMs = frameTimesMs,
            window = snap.fps.layer,
        )
    }

    private fun buildMemoryInfo(snap: DaemonSnapshot): MemoryInfo? {
        val m = snap.mem
        // Require at least the meminfo MemTotal to have a usable domain object.
        if (m.totalMb < 0) return null
        val totalKb = m.totalMb.toLong() * 1024L
        val availableKb = if (m.availMb >= 0) m.availMb.toLong() * 1024L else 0L
        return MemoryInfo(
            totalKB = totalKb,
            availableKB = availableKb,
            freeKB = m.freeKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            buffersKB = m.buffersKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            cachedKB = m.cachedKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            swapTotalKB = m.swapTotalKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            swapFreeKB = m.swapFreeKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            swapCachedKB = m.swapCachedKb.takeIf { it >= 0 }?.toLong() ?: 0L,
        )
    }

    private fun buildZramStats(snap: DaemonSnapshot): ZramStats? {
        val z = snap.zram
        // No zram present (or unreadable) → every field is -1.
        if (z.origKb < 0 && z.usedKb < 0 && z.limitKb < 0) return null
        return ZramStats(
            origDataSizeKB = z.origKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            comprDataSizeKB = z.comprKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            memUsedKB = z.usedKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            memLimitKB = z.limitKb.takeIf { it >= 0 }?.toLong() ?: 0L,
            memUsedMaxKB = z.maxKb.takeIf { it >= 0 }?.toLong() ?: 0L,
        )
    }

    /**
     * `null` when the daemon payload had an empty zones list, which we treat
     * as "topic not subscribed". The empty list is indistinguishable on the
     * wire from "subscribed but no zones on device" — in practice every
     * Android device has at least one thermal zone, so this mapping is safe.
     */
    private fun buildThermalZones(snap: DaemonSnapshot): List<ThermalZone>? {
        val raw = snap.thermal.zones
        if (raw.isEmpty()) return null
        return raw.mapIndexed { idx, z ->
            val celsius = if (z.tempX10 < 0) Double.NaN else z.tempX10 / 10.0
            ThermalZone(
                index = idx,
                name = "thermal_zone$idx",
                type = z.name,
                temperatureCelsius = celsius,
            )
        }
    }

    private fun buildProcessTop(snap: DaemonSnapshot): List<ProcessInfo>? {
        val top = snap.procs.top
        if (top.isEmpty()) return null
        return top.map { p ->
            val pkg = resolvePackageName(p.uid, p.cmdline)
            // `name` carries the short kernel comm so list rows fall back
            // to a readable label (not a /system/bin path) when the
            // process isn't an Android app. `cmdline` stays in its own
            // field for any detail view that wants the full invocation.
            ProcessInfo(
                pid = p.pid,
                ppid = p.ppid,
                name = p.name,
                cpuPercent = p.cpuPctX10 / 10.0,
                rssKB = p.rssKb.toLong(),
                memKB = p.rssKb.toLong(),
                state = p.state.firstOrNull()?.let(ProcessState::fromCode) ?: ProcessState.UNKNOWN,
                command = p.cmdline.ifEmpty { p.name },
                cmdline = p.cmdline,
                user = androidUserLabel(p.uid),
                packageName = pkg,
            )
        }
    }

    /** Validates a cmdline first token as an Android package name. */
    private val packageNamePattern =
        Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    private fun resolvePackageName(uid: Int, cmdline: String): String {
        if (uid < 10_000 || cmdline.isEmpty()) return ""
        // Split on ':' (sub-process marker) and ' ' (rare arg separator)
        // before validating, so `com.foo.bar:push` / `com.foo.bar --flag`
        // still resolve to `com.foo.bar`.
        val candidate = cmdline.substringBefore(':').substringBefore(' ').trim()
        return if (packageNamePattern.matches(candidate)) candidate else ""
    }

    private fun buildThreads(snap: DaemonSnapshot): List<ThreadInfo>? {
        val threads = snap.procs.threads
        if (threads.isEmpty() && snap.procs.threadsOf == 0) return null
        return threads.map { t ->
            ThreadInfo(
                tid = t.tid,
                name = t.name,
                cpuLoadPercent = t.cpuPctX10 / 10.0,
                processor = t.lastCpu,
                affinityList = t.affinity,
            )
        }
    }

    private fun androidUserLabel(uid: Int): String = when {
        uid < 0 -> ""
        uid == 0 -> "root"
        uid == 1000 -> "system"
        uid == 2000 -> "shell"
        uid >= 10_000 -> "u0_a${uid - 10_000}"
        else -> "uid$uid"
    }
}
