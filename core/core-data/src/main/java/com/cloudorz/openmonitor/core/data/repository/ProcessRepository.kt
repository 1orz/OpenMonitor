package com.cloudorz.openmonitor.core.data.repository

import com.cloudorz.openmonitor.core.data.datasource.AppInfoResolver
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import com.cloudorz.openmonitor.core.data.ipc.MonitorDataSource
import com.cloudorz.openmonitor.core.model.process.ProcessFilterMode
import com.cloudorz.openmonitor.core.model.process.ProcessInfo
import com.cloudorz.openmonitor.core.model.process.ProcessState
import com.cloudorz.openmonitor.core.model.process.ThreadInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hot streams (`observeTopProcesses`, `observeThreadsForPid`) go through the
 * daemon's topic-gated process sampler: no consumer = no sampling. Cold
 * operations (list / detail / kill) round-trip via an RPC; when the daemon
 * isn't connected they return empty results rather than falling back to a
 * shell-based sysfs walk.
 */
@Singleton
class ProcessRepository @Inject constructor(
    private val monitorDataSource: MonitorDataSource,
    private val daemonClient: DaemonClient,
    private val appInfoResolver: AppInfoResolver,
) {
    /**
     * Fills in [ProcessInfo.appLabel] for entries that carry a package
     * name. The wire / RPC decoders only populate the package name; the
     * localized label has to go through PackageManager, which we do here
     * in the repository so every consumer (overlay, process screen,
     * detail sheet) sees the same, locale-aware name.
     */
    private fun enrichLabels(list: List<ProcessInfo>): List<ProcessInfo> =
        list.map { proc ->
            if (proc.packageName.isEmpty() || proc.appLabel.isNotEmpty()) proc
            else proc.copy(appLabel = appInfoResolver.resolveLabel(proc.packageName))
        }

    fun observeProcessList(): Flow<List<ProcessInfo>> =
        monitorDataSource.topProcesses().map { enrichLabels(it) }

    fun observeTopProcesses(count: Int = 5): Flow<List<ProcessInfo>> =
        monitorDataSource.topProcesses().map { enrichLabels(it.take(count)) }

    fun observeThreadsForPid(pid: Int): Flow<List<ThreadInfo>> =
        monitorDataSource.threadsForPid(pid)

    /**
     * One-shot cold enumeration of the full process list. Used by the
     * process manager screen; wrap in a `tickerFlow` if you need periodic
     * refresh. Returns an empty list when the daemon isn't connected.
     */
    suspend fun listProcesses(
        filter: ProcessFilterMode = ProcessFilterMode.ALL,
        sort: String = "cpu",
        limit: Int = 200,
    ): List<ProcessInfo> {
        if (!daemonClient.connected.value) return emptyList()
        val args = buildJsonObject {
            put("filter", if (filter == ProcessFilterMode.APP_ONLY) "app" else "all")
            put("sort", sort)
            put("limit", limit)
        }
        return runCatching {
            val data = daemonClient.sendRequest("proc_list", args)
            enrichLabels(decodeProcListArray(data))
        }.getOrElse { emptyList() }
    }

    suspend fun getProcessList(): List<ProcessInfo> = listProcesses()

    suspend fun getProcessDetail(pid: Int): ProcessInfo? {
        if (!daemonClient.connected.value) return null
        return runCatching {
            val data = daemonClient.sendRequest(
                "proc_detail",
                buildJsonObject { put("pid", pid) },
            )
            enrichLabels(listOf(decodeProcDetail(data))).first()
        }.getOrNull()
    }

    suspend fun getThreads(pid: Int): List<ThreadInfo> {
        if (!daemonClient.connected.value) return emptyList()
        return runCatching {
            val data = daemonClient.sendRequest(
                "proc_threads",
                buildJsonObject { put("pid", pid) },
            )
            decodeThreadArray(data)
        }.getOrElse { emptyList() }
    }

    suspend fun killProcess(pid: Int): Boolean {
        if (!daemonClient.connected.value) return false
        return runCatching {
            daemonClient.sendRequest(
                "proc_kill",
                buildJsonObject { put("pid", pid) },
            )
            true
        }.getOrDefault(false)
    }

    // ---- wire decoders (RPC `data` field → domain types) ----

    private fun decodeProcListArray(data: JsonElement): List<ProcessInfo> {
        val arr: JsonArray = data.jsonArray
        return arr.map { el ->
            val o = el.jsonObject
            val uid = o.intOr("uid", -1)
            val cmdline = o.strOr("cmdline", "")
            // Prefer the short kernel comm for `name` — that's what gets
            // shown as the row headline when the process isn't an Android
            // app (no appLabel). Previously we jammed the full cmdline in
            // here, which leaked "/system/bin/…" paths into the list.
            // Cmdline is still preserved separately for detail views.
            val comm = o.strOr("name", "")
            ProcessInfo(
                pid = o.intOr("pid", 0),
                ppid = o.intOr("ppid", 0),
                name = comm,
                cmdline = cmdline,
                rssKB = o.longOr("rss_kb", 0L),
                memKB = o.longOr("rss_kb", 0L),
                state = o.str("state")?.firstOrNull()?.let(ProcessState::fromCode)
                    ?: ProcessState.UNKNOWN,
                user = o.strOr("user", ""),
                command = cmdline.ifEmpty { comm },
                packageName = extractPackageName(uid, cmdline),
            )
        }
    }

    private val pkgNameRegex =
        Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    private fun extractPackageName(uid: Int, cmdline: String): String {
        if (uid < 10_000 || cmdline.isEmpty()) return ""
        val candidate = cmdline.substringBefore(':').substringBefore(' ').trim()
        return if (pkgNameRegex.matches(candidate)) candidate else ""
    }

    private fun decodeProcDetail(data: JsonElement): ProcessInfo {
        val o = data.jsonObject
        val stateChar = o.str("state")?.firstOrNull() ?: '?'
        val uid = o.intOr("uid", -1)
        val cmdline = o.strOr("cmdline", "")
        return ProcessInfo(
            pid = o.intOr("pid", 0),
            ppid = o.intOr("ppid", 0),
            name = o.strOr("name", ""),
            cmdline = cmdline,
            command = cmdline.ifEmpty { o.strOr("name", "") },
            rssKB = o.longOr("rss_kb", 0L),
            memKB = o.longOr("rss_kb", 0L),
            swapKB = o.longOr("vm_swap_kb", 0L),
            cpusAllowed = o.strOr("cpus_allowed_list", ""),
            ctxtSwitches = o.longOr("voluntary_ctxt_switches", 0L),
            state = ProcessState.fromCode(stateChar),
            cGroup = o.strOr("cgroup", ""),
            oomAdj = o.intOr("oom_adj", 0),
            oomScore = o.intOr("oom_score", 0),
            oomScoreAdj = o.intOr("oom_score_adj", 0),
            packageName = extractPackageName(uid, cmdline),
        )
    }

    private fun decodeThreadArray(data: JsonElement): List<ThreadInfo> {
        val arr: JsonArray = data.jsonArray
        return arr.map { el ->
            val o = el.jsonObject
            ThreadInfo(
                tid = o.intOr("tid", 0),
                name = o.strOr("name", ""),
                cpuLoadPercent = o.intOr("cpu_pct_x10", 0) / 10.0,
                processor = o.intOr("last_cpu", -1),
                affinityList = o.strOr("affinity", ""),
            )
        }
    }
}

private fun JsonObject.str(key: String): String? =
    this[key]?.jsonPrimitive?.content

private fun JsonObject.strOr(key: String, default: String): String =
    str(key) ?: default

private fun JsonObject.intOr(key: String, default: Int): Int =
    str(key)?.toIntOrNull() ?: default

private fun JsonObject.longOr(key: String, default: Long): Long =
    str(key)?.toLongOrNull() ?: default
