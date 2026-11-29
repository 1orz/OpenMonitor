package com.cloudorz.openmonitor.ui.log

import com.cloudorz.openmonitor.core.common.logging.Log
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.common.AppLogEntry
import com.cloudorz.openmonitor.core.common.logging.AppLogSink
import com.cloudorz.openmonitor.core.common.logging.LogLevelPref
import com.cloudorz.openmonitor.core.data.ipc.DaemonClient
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject

/**
 * Level filter used for display only — writing is handled by `logd` itself,
 * we never drop records at write time any more.
 */
enum class LogLevelFilter(val char: Char, val displayName: String, val priority: Int) {
    VERBOSE('V', "Verbose", 0),
    DEBUG('D', "Debug", 1),
    INFO('I', "Info", 2),
    WARN('W', "Warn", 3),
    ERROR('E', "Error", 4);

    companion object {
        /** Persisted preference overrides; this is only the cold-cache fallback. */
        val DEFAULT = WARN

        fun fromPriority(p: Int): LogLevelFilter =
            entries.firstOrNull { it.priority == p } ?: DEFAULT
    }
}

/**
 * Identifier for a log archive. `Live` is a virtual "newest" sentinel that
 * follows whichever segment the daemon is currently appending to.
 */
sealed interface LogArchive {
    data object Live : LogArchive
    data class Segment(val startMs: Long) : LogArchive
}

/**
 * Unified log reader — reads the daemon-owned logtap archive.
 *
 * Before this change there were two log pipelines (app-side xLog files and
 * daemon-side `daemon.log` rolling files), parsed by two regexes, and
 * rendered in two tabs. After the switch to the logtap architecture:
 *
 *  * App and daemon both just call `android.util.Log` / `__android_log_print`.
 *  * The daemon's `om-logtap` thread subscribes to `logd`, filters matching
 *    tags / pids / uids, and writes one interleaved archive under
 *    `{data_dir}/logs/<startMs>.log`.
 *  * This ViewModel reads those files — one stream, one format, one parser.
 */
@HiltViewModel
class LogViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val daemonClient: DaemonClient,
) : ViewModel() {

    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    private val _filterLevel = MutableStateFlow(
        LogLevelFilter.fromPriority(LogLevelPref.read(context))
    )
    val filterLevel: StateFlow<LogLevelFilter> = _filterLevel.asStateFlow()

    private val _selectedArchive = MutableStateFlow<LogArchive>(LogArchive.Live)
    val selectedArchive: StateFlow<LogArchive> = _selectedArchive.asStateFlow()

    private val _archives = MutableStateFlow<List<LogArchive.Segment>>(emptyList())
    val archives: StateFlow<List<LogArchive.Segment>> = _archives.asStateFlow()

    private val _rawLines = MutableStateFlow<List<AppLogEntry>>(emptyList())

    val logs: StateFlow<List<AppLogEntry>> = combine(_rawLines, _filterLevel) { lines, level ->
        if (level == LogLevelFilter.VERBOSE) lines
        else lines.filter { levelPriority(it.level) >= level.priority }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var pollingJob: kotlinx.coroutines.Job? = null

    fun startObserving() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            launch {
                while (isActive) {
                    refreshArchives()
                    delay(ARCHIVE_LIST_INTERVAL_MS)
                }
            }
            launch {
                while (isActive) {
                    if (!_paused.value) fetchLines()
                    delay(TAIL_INTERVAL_MS)
                }
            }
        }
    }

    fun stopObserving() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun togglePause() {
        _paused.value = !_paused.value
        if (!_paused.value) {
            viewModelScope.launch { fetchLines() }
        }
    }

    fun setFilterLevel(level: LogLevelFilter) {
        _filterLevel.value = level
        // Persist + propagate to both write paths so future log lines on
        // disk respect the new floor. Existing on-disk lines below the
        // new level stay archived; the display filter on `logs` keeps
        // them out of the current view.
        LogLevelPref.write(context, level.priority)
        AppLogSink.setMinPriority(level.priority)
        daemonClient.setLogLevel(level.priority)
    }

    fun selectArchive(archive: LogArchive) {
        _selectedArchive.value = archive
        viewModelScope.launch { fetchLines() }
    }

    /**
     * Wipe every segment on disk across all candidate dirs.
     *
     * App-side `applogs/` we unlink ourselves via `AppLogSink.clearAll()`
     * (no SELinux issues — the app owns its own filesDir). The daemon
     * dirs (`<filesDir>/logs/` in root mode, `/data/local/tmp/openmonitor/
     * logs/` in shell mode) need the IPC route: under root mode the dir
     * is owned by root with 0755, under shell mode the leftover entries
     * are `shell_data_file` which `untrusted_app` cannot unlink. Daemon
     * runs in both contexts and finishes the cleanup.
     */
    fun clearAll() {
        viewModelScope.launch {
            runCatching {
                val appRemoved = withContext(Dispatchers.IO) { AppLogSink.clearAll() }
                val daemonRemoved = daemonClient.clearAllLogs()
                Log.i("OM-LogViewModel", "clearAll app=$appRemoved daemon=$daemonRemoved")
                _selectedArchive.value = LogArchive.Live
                refreshArchives()
                _rawLines.value = emptyList()
            }.onFailure { e ->
                Log.w("OM-LogViewModel", "clearAll failed", e)
            }
        }
    }

    fun clearCurrent() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                when (val archive = _selectedArchive.value) {
                    is LogArchive.Segment -> {
                        // App-owned segments unlink directly; daemon-owned go
                        // through the daemon (it runs in the privileged ctx).
                        // findSourceDir tells us which one this is.
                        val (file, source) = findSegmentFileAndSource(archive.startMs)
                            ?: return@runCatching Unit
                        when (source) {
                            AppLogEntry.Source.App -> file.delete()
                            AppLogEntry.Source.Daemon -> {
                                // Falls back to bulk daemon clear; per-file
                                // daemon-side delete isn't worth a new IPC
                                // for this rare path.
                                daemonClient.clearAllLogs()
                            }
                        }
                        // Reset selection to Live so the dropdown label
                        // stops pointing at a tombstoned segment.
                        _selectedArchive.value = LogArchive.Live
                    }
                    LogArchive.Live -> {
                        AppLogSink.clearAll()
                        daemonClient.clearAllLogs()
                    }
                }
                refreshArchives()
            }.onFailure { e ->
                Log.w("OM-LogViewModel", "clearCurrent failed", e)
            }
            _rawLines.value = emptyList()
        }
    }

    // ── Internals ──────────────────────────────────────────────────

    private suspend fun refreshArchives() = withContext(Dispatchers.IO) {
        _archives.value = listSegments()
    }

    private suspend fun fetchLines() = withContext(Dispatchers.IO) {
        val tagged: List<Pair<String, AppLogEntry.Source>> = when (val archive = _selectedArchive.value) {
            LogArchive.Live -> mergedTail(TAIL_LINES)
            is LogArchive.Segment -> {
                val match = findSegmentFileAndSource(archive.startMs)
                if (match == null) emptyList()
                else tailFile(match.first, TAIL_LINES).map { it to match.second }
            }
        }
        _rawLines.value = tagged.mapNotNull { (line, src) -> parseLine(line, src) }
    }

    /**
     * Tail across every segment in chronological order, paired with the
     * source dir each line came from. File names are millisecond start
     * timestamps so directory order + per-file append order gives wall
     * clock order for free.
     */
    private fun mergedTail(maxLines: Int): List<Pair<String, AppLogEntry.Source>> {
        val segments = candidateDirs().flatMap { (dir, source) ->
            dir.listFiles()?.toList()?.mapNotNull { f ->
                val ts = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                if (f.extension != "log") null else Triple(ts, f, source)
            } ?: emptyList()
        }.sortedBy { it.first }
        val buf = ArrayDeque<Pair<String, AppLogEntry.Source>>(maxLines)
        for ((_, file, source) in segments) {
            for (line in tailFile(file, maxLines)) {
                buf.addLast(line to source)
                while (buf.size > maxLines) buf.removeFirst()
            }
        }
        return buf.toList()
    }

    /**
     * Sources of on-disk log segments:
     *   * App: `<filesDir>/applogs/` — written by [AppLogSink] in this
     *     process. Owned by app uid, easily unlinked.
     *   * Daemon (root mode): `<filesDir>/logs/` — root-owned, dir is
     *     chmod'd 0777 by the daemon's logtap at startup.
     *   * Daemon (shell mode): `/data/local/tmp/openmonitor/logs/` —
     *     shell-uid-owned; only the daemon (or shell) can finish the
     *     unlink because the SELinux context is `shell_data_file`.
     *
     * `LogViewModel` merges across all of them so the same view shows
     * app + daemon history regardless of which mode the daemon is in.
     */
    private fun candidateDirs(): List<Pair<File, AppLogEntry.Source>> = listOf(
        File(context.filesDir, AppLogSink.DIR_NAME) to AppLogEntry.Source.App,
        File(context.filesDir, "logs") to AppLogEntry.Source.Daemon,
        File("/data/local/tmp/openmonitor/logs") to AppLogEntry.Source.Daemon,
    ).filter { it.first.isDirectory }

    private fun findSegmentFileAndSource(startMs: Long): Pair<File, AppLogEntry.Source>? {
        val name = "$startMs.log"
        return candidateDirs()
            .map { (dir, source) -> File(dir, name) to source }
            .firstOrNull { it.first.exists() }
    }

    private fun listSegments(): List<LogArchive.Segment> =
        candidateDirs()
            .flatMap { (dir, _) -> dir.listFiles()?.toList() ?: emptyList() }
            .mapNotNull { f ->
                val ts = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                if (f.extension != "log") null else LogArchive.Segment(ts)
            }
            .distinctBy { it.startMs }
            .sortedByDescending { it.startMs }

    private fun tailFile(file: File, maxLines: Int): List<String> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return try {
            val raf = java.io.RandomAccessFile(file, "r")
            val len = raf.length()
            val read = minOf(len, 512L * 1024)
            raf.seek(len - read)
            val buf = ByteArray(read.toInt())
            raf.readFully(buf)
            raf.close()
            val lines = String(buf, Charsets.UTF_8).lines().filter { it.isNotBlank() }
            val trimmed = if (len - read > 0 && lines.isNotEmpty()) lines.drop(1) else lines
            trimmed.takeLast(maxLines)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ── Parsing ────────────────────────────────────────────────────

    private fun parseLine(line: String, source: AppLogEntry.Source): AppLogEntry? {
        // Both [AppLogSink] and the daemon's logtap emit the same header:
        // [ 2024-05-12T15:42:10.123 10123:  1234:  1235 I/OpenMonitor-DaemonClient ] body
        val m = LINE_REGEX.matchEntire(line.trim()) ?: return null
        val (isoTs, _uid, _pid, _tid, lvl, tag, body) = m.destructured
        val time = isoToLocalTime(isoTs)
        return AppLogEntry(
            time = time,
            level = lvl[0],
            tag = tag.trim(),
            message = body,
            source = source,
        )
    }

    private fun isoToLocalTime(iso: String): String {
        // "2024-05-12T15:42:10.123" — the wall-clock time the daemon formatted
        // already matches device local time; just trim the date.
        val t = iso.indexOf('T')
        return if (t >= 0) iso.substring(t + 1) else iso
    }

    private fun levelPriority(c: Char): Int = when (c) {
        'V' -> 0; 'D' -> 1; 'I' -> 2; 'W' -> 3; 'E', 'F' -> 4; else -> 0
    }

    companion object {
        private const val ARCHIVE_LIST_INTERVAL_MS = 30_000L
        private const val TAIL_INTERVAL_MS = 2_000L
        private const val TAIL_LINES = 800

        private val LINE_REGEX = Regex(
            """^\[\s+(\S+)\s+(\d+):\s*(\d+):\s*(\d+)\s+([VDIWEFS?])/(\S+)\s*\]\s*(.*)$""",
        )

        /** For clipboard export of the current archive selection. */
        private val SEGMENT_LABEL_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        fun segmentLabel(startMs: Long): String = SEGMENT_LABEL_FORMAT.format(startMs)
    }
}
