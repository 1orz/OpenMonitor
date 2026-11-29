package com.cloudorz.openmonitor.feature.signaling.vm

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.signaling.PcapRecordingResult
import com.cloudorz.openmonitor.core.data.signaling.SignalingDataSource
import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import com.cloudorz.openmonitor.core.model.signaling.SignalingMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * High-level protocol-family bucket used by the filter chip row above the
 * signaling list. Mirrors the visible TypeTag labels in `SignalingMessageRow`
 * so users see the same names they're filtering on.
 */
enum class SignalingTypeFilter(val displayLabel: String) {
    ALL("全部"),
    IMS("IMS"),
    RRC("RRC"),
    NR_RRC("5G-RRC"),
    NAS("NAS"),
    NR_NAS("5G-NAS"),
    OTHER("其他"),
    ;

    fun matches(message: SignalingMessage): Boolean = when (this) {
        ALL -> true
        IMS -> message.channel == RrcChannel.IMS
        RRC -> message.channel != RrcChannel.IMS &&
            message.channel != RrcChannel.NAS &&
            message.rat == Rat.LTE
        NR_RRC -> message.channel != RrcChannel.IMS &&
            message.channel != RrcChannel.NAS &&
            message.rat == Rat.NR5G
        NAS -> message.channel == RrcChannel.NAS && message.rat == Rat.LTE
        NR_NAS -> message.channel == RrcChannel.NAS && message.rat == Rat.NR5G
        OTHER -> {
            val bucketed = IMS.matches(message) ||
                RRC.matches(message) ||
                NR_RRC.matches(message) ||
                NAS.matches(message) ||
                NR_NAS.matches(message)
            !bucketed
        }
    }
}

/**
 * Recording state of the in-screen PCAP toggle. Held flat in
 * [SignalingUiState] so the chip can render without juggling nested
 * sealed-classes.
 */
data class RecordingState(
    val isRecording: Boolean = false,
    /** Daemon-assigned id of the active recording (null when idle). */
    val recordingId: String? = null,
    /**
     * Epoch ms at which the active recording started. Drives the
     * mm:ss timer rendered inside the chip. Null when idle.
     */
    val startedAtMs: Long? = null,
    /** Stats from the most recent successful stop, for the post-stop snackbar. */
    val lastRecording: PcapRecordingResult? = null,
    /**
     * Error message from the most recent start/stop attempt, if any. The
     * UI consumes + clears this via [SignalingViewModel.clearError] after
     * showing a snackbar.
     */
    val errorMessage: String? = null,
    /**
     * True while a start/stop RPC is in flight. The chip is disabled and
     * [SignalingViewModel.toggleRecording] is a no-op until it clears, so a
     * double-tap can't fire a second start that fails with "already
     * running" and clobbers the first start's result.
     */
    val busy: Boolean = false,
)

/**
 * Multi-select + export state. Held flat so the screen can short-circuit
 * "is this row selected?" lookups without ferrying around the whole VM
 * surface. Long-press a row to enter [mode]; long-press again or hit
 * Cancel to exit. Active recording and active selection are independent
 * — the user can record while selecting.
 */
data class SelectionState(
    /** True once the user enters multi-select via long-press. */
    val mode: Boolean = false,
    /** Ids of rows the user has ticked while in [mode]. */
    val ids: Set<String> = emptySet(),
    /**
     * Result of the most recent successful export, surfaced as a snackbar
     * with a "copy path" action. Cleared by [SignalingViewModel.clearLastExport].
     */
    val lastExport: ExportResult? = null,
    /** Most recent export failure message; consumed once and cleared. */
    val errorMessage: String? = null,
    /** True while export is being written to disk — disables UI buttons. */
    val exporting: Boolean = false,
)

/** Returned by [SignalingViewModel.exportSelected]. */
data class ExportResult(
    val path: String,
    val count: Int,
    val bytes: Long,
)

/** Direction filter cycled by the small ↑↓· icon. */
enum class DirectionFilter(val glyph: String) {
    ALL("∙"),
    UPLINK("↑"),
    DOWNLINK("↓"),
    UNKNOWN("?"),
    ;

    fun matches(d: Direction): Boolean = when (this) {
        ALL -> true
        UPLINK -> d == Direction.UPLINK
        DOWNLINK -> d == Direction.DOWNLINK
        UNKNOWN -> d == Direction.UNKNOWN
    }

    /** Cycle ALL → UP → DOWN → UNKNOWN → ALL. */
    fun next(): DirectionFilter = when (this) {
        ALL -> UPLINK
        UPLINK -> DOWNLINK
        DOWNLINK -> UNKNOWN
        UNKNOWN -> ALL
    }
}

data class SignalingUiState(
    val messages: List<SignalingMessage> = emptyList(),
    val selectedId: String? = null,
    val filter: SignalingTypeFilter = SignalingTypeFilter.ALL,
    val directionFilter: DirectionFilter = DirectionFilter.ALL,
    /** Free-text search applied to message_name / log_code_name / pdu_hex / decoded. */
    val searchQuery: String = "",
    val recording: RecordingState = RecordingState(),
    val selection: SelectionState = SelectionState(),
) {
    val selectedMessage: SignalingMessage?
        get() = selectedId?.let { id -> messages.firstOrNull { it.id == id } }
}

@OptIn(FlowPreview::class)
@HiltViewModel
class SignalingViewModel internal constructor(
    private val dataSource: SignalingDataSource,
    private val appContext: Context,
    /** Runs the per-frame filter/search pass; injectable for tests. */
    computeDispatcher: CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(
        dataSource: SignalingDataSource,
        @ApplicationContext appContext: Context,
    ) : this(dataSource, appContext, Dispatchers.Default)

    private val selectedId = MutableStateFlow<String?>(null)
    // Bundled filter criteria — family chip + direction toggle + free-text
    // search live in one flow so the combine block stays inside the
    // 5-flow ceiling.
    private val criteria = MutableStateFlow(FilterCriteria())
    // Raw search text, bound synchronously to the text field. Only a
    // debounced copy reaches [criteria] so typing doesn't re-filter the
    // whole buffer on every keystroke.
    private val rawQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = rawQuery.asStateFlow()
    private val recording = MutableStateFlow(RecordingState())
    private val selection = MutableStateFlow(SelectionState())

    val uiState: StateFlow<SignalingUiState> = combine(
        dataSource.messages,
        selectedId,
        criteria,
        recording,
        selection,
    ) { messages, currentSelectedId, currentCriteria, currentRecording, currentSelection ->
        // Dedupe defends against burst dupes (LazyColumn crashes on duplicate keys).
        val unique = messages.distinctBy { it.id }
        val needle = currentCriteria.query.trim()
        // Apply chip + direction + query filters *after* dedupe so the
        // count chip totals remain consistent across filter switches.
        val visible = unique.filter { m ->
            currentCriteria.family.matches(m) &&
                currentCriteria.direction.matches(m.direction) &&
                matchesQuery(m, needle)
        }
        val safeSelected = currentSelectedId?.takeIf { id -> visible.any { it.id == id } }
        // Drop selected ids that no longer exist (rolled out of the buffer)
        // so the action-bar count stays honest.
        val visibleIds = visible.mapTo(HashSet(visible.size)) { it.id }
        val prunedSelection = if (currentSelection.mode) {
            currentSelection.copy(ids = currentSelection.ids.intersect(visibleIds))
        } else {
            currentSelection
        }
        SignalingUiState(
            messages = visible,
            selectedId = safeSelected,
            filter = currentCriteria.family,
            directionFilter = currentCriteria.direction,
            searchQuery = currentCriteria.query,
            recording = currentRecording,
            selection = prunedSelection,
        )
    }
        // Up to 3000 messages are re-filtered (and multi-KB decoded blobs
        // searched) on every new frame — keep that off the main thread.
        .flowOn(computeDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = SignalingUiState(),
        )

    init {
        viewModelScope.launch {
            rawQuery
                // Clearing applies immediately; typing settles first.
                .debounce { if (it.isEmpty()) 0L else QUERY_DEBOUNCE_MS }
                .distinctUntilChanged()
                .collect { q -> criteria.update { it.copy(query = q) } }
        }
    }

    fun select(id: String?) {
        selectedId.value = id
    }

    fun setFilter(value: SignalingTypeFilter) {
        criteria.value = criteria.value.copy(family = value)
    }

    fun setDirectionFilter(value: DirectionFilter) {
        criteria.value = criteria.value.copy(direction = value)
    }

    /** Tap of the small direction-cycle icon. */
    fun cycleDirectionFilter() {
        criteria.value = criteria.value.copy(direction = criteria.value.direction.next())
    }

    fun setSearchQuery(value: String) {
        rawQuery.value = value
    }

    fun clearSearchQuery() {
        rawQuery.value = ""
    }

    /**
     * Idempotent subscribe — called by [SignalingScreen] on its first
     * composition so the daemon's diag_log_stream subscription only
     * starts when the user reaches the Signaling tab (lazy). The
     * underlying data source guards against double-start, so swiping
     * away and back is a no-op.
     */
    fun ensureSubscribed() {
        dataSource.start()
    }

    /**
     * Manual "clear list" — wipes the shared buffer in the data source.
     * Also exits any in-progress selection mode so the action bar doesn't
     * keep showing a stale count.
     */
    fun clearMessages() {
        dataSource.clear()
        selectedId.value = null
        selection.value = SelectionState()
    }

    /**
     * Manual "refresh" — clear the list AND ask the daemon to re-run
     * its DCI init handshake. Use after another DIAG consumer left the
     * modem's MD session dangling and no frames are arriving.
     */
    fun refresh() {
        selectedId.value = null
        selection.value = SelectionState()
        viewModelScope.launch {
            dataSource.refresh()
        }
    }

    /**
     * Toggle PCAP recording. While idle, asks the daemon to start a
     * recording under [DEFAULT_RECORDING_DIR]; while recording, asks it
     * to stop and surfaces the stats in [RecordingState.lastRecording].
     *
     * Coroutine-scoped on `viewModelScope` so the RPC outlives a quick
     * configuration-change recomposition. Concurrent presses are
     * deduped via [RecordingState.busy] — pressing the chip again while
     * a start/stop request is still in flight is a no-op.
     */
    fun toggleRecording() {
        val current = recording.value
        if (current.busy) return
        recording.update { it.copy(busy = true) }
        if (current.isRecording) {
            viewModelScope.launch {
                // The daemon allows a single capture and its stop ignores the
                // id, so a missing id must not strand an active recording.
                dataSource.stopPcapRecording(current.recordingId.orEmpty()).fold(
                    onSuccess = { result ->
                        recording.value = RecordingState(
                            isRecording = false,
                            lastRecording = rehomePcapToDownloads(result),
                        )
                    },
                    onFailure = { err ->
                        // Recording state stays "recording" on failure so the
                        // user can retry — but we surface the error.
                        recording.update {
                            it.copy(busy = false, errorMessage = err.message ?: "unknown")
                        }
                    },
                )
            }
        } else {
            viewModelScope.launch {
                dataSource.startPcapRecording(DEFAULT_RECORDING_DIR).fold(
                    onSuccess = { id ->
                        recording.value = RecordingState(
                            isRecording = true,
                            recordingId = id,
                            startedAtMs = System.currentTimeMillis(),
                        )
                    },
                    onFailure = { err ->
                        // Update the live state rather than writing back the
                        // pre-launch snapshot.
                        recording.update {
                            it.copy(busy = false, errorMessage = err.message ?: "unknown")
                        }
                    },
                )
            }
        }
    }

    /**
     * Clear the one-shot snackbar message after the UI has consumed it.
     * Mirrors the post-stop result clear so subsequent screen-on events
     * don't re-show stale toasts.
     */
    fun clearLastRecording() {
        recording.update { it.copy(lastRecording = null) }
    }

    fun clearError() {
        recording.update { it.copy(errorMessage = null) }
    }

    // ---- Multi-select + export ----

    /**
     * Long-press handler. If selection mode isn't on yet, switch it on and
     * tick this row. If it is on, toggle membership. Re-entering mode with
     * the same single id ticked is treated as a no-op (avoids the
     * "long-press, finger slipped" UX trap of accidentally deselecting).
     */
    fun toggleSelection(id: String) {
        val curr = selection.value
        if (!curr.mode) {
            selection.value = SelectionState(mode = true, ids = setOf(id))
            return
        }
        val next = if (id in curr.ids) curr.ids - id else curr.ids + id
        selection.value = curr.copy(ids = next)
    }

    /**
     * Row tap. In selection mode → toggle the tick; otherwise open the
     * detail sheet.
     */
    fun handleRowTap(id: String) {
        val curr = selection.value
        if (curr.mode) {
            val next = if (id in curr.ids) curr.ids - id else curr.ids + id
            selection.value = curr.copy(ids = next)
            return
        }
        select(id)
    }

    fun cancelSelection() {
        selection.value = SelectionState()
    }

    fun selectAllVisible() {
        val curr = selection.value
        if (!curr.mode) return
        val ids = uiState.value.messages.mapTo(HashSet()) { it.id }
        selection.value = curr.copy(ids = ids)
    }

    /**
     * Serialize the currently-ticked messages to a JSON file under public
     * Downloads. Uses MediaStore on Android Q+ (minSdk = 29) so we don't
     * need WRITE_EXTERNAL_STORAGE. Falls through to a direct write only
     * on devices where MediaStore.Downloads is unavailable (shouldn't
     * happen with the project's minSdk, but keeps the call total).
     *
     * On success exits selection mode and surfaces an [ExportResult] for
     * the snackbar. Errors land in [SelectionState.errorMessage] and the
     * selection stays on so the user can retry.
     */
    fun exportSelected() {
        val curr = selection.value
        if (curr.exporting) return
        val picked = uiState.value.messages.filter { it.id in curr.ids }
        if (picked.isEmpty()) {
            selection.value = curr.copy(errorMessage = "no rows selected")
            return
        }
        selection.value = curr.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { writeExport(picked) }
            }
            result.fold(
                onSuccess = { exp ->
                    selection.value = SelectionState(
                        lastExport = exp,
                    )
                },
                onFailure = { e ->
                    selection.value = curr.copy(
                        exporting = false,
                        errorMessage = e.message ?: e.javaClass.simpleName,
                    )
                },
            )
        }
    }

    fun clearLastExport() {
        selection.value = selection.value.copy(lastExport = null)
    }

    fun clearExportError() {
        selection.value = selection.value.copy(errorMessage = null)
    }

    /**
     * Re-home a freshly-stopped capture from the daemon's private
     * `data_dir` into public `Downloads/OpenMonitor` (the same place FPS
     * recordings land) so the user can actually find it. The bytes are
     * streamed back over IPC because the App can't read the daemon's
     * files directly in ADB/shell mode (SELinux).
     *
     * Best-effort: if the read-back or MediaStore write fails we return
     * the original [result] (daemon path) so the snackbar still shows
     * *something* rather than silently losing the capture reference.
     */
    private suspend fun rehomePcapToDownloads(result: PcapRecordingResult): PcapRecordingResult {
        val fileName = result.path.substringAfterLast('/').ifEmpty { "openmonitor-capture.pcap" }
        return withContext(Dispatchers.IO) {
            try {
                dataSource.readPcapExport(result.path).fold(
                    onSuccess = { bytes -> result.copy(path = writePcapToDownloads(fileName, bytes)) },
                    onFailure = { result },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Includes OutOfMemoryError: a long capture is buffered in
                // full by the read-back, and an Error escaping here would
                // crash the process from viewModelScope. The capture is
                // still on the daemon side, so fall back to its path.
                result
            }
        }
    }

    /**
     * Write capture [bytes] into `Downloads/OpenMonitor/<fileName>` via
     * MediaStore (no storage permission needed on API 29+). Returns the
     * user-facing relative path for the snackbar. On failure the pending
     * row is deleted so no partial file is left in Downloads.
     */
    private fun writePcapToDownloads(fileName: String, bytes: ByteArray): String {
        val relativeDir = Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor"
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.tcpdump.pcap")
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore.Downloads.insert returned null")
        try {
            resolver.openOutputStream(uri, "w")?.use { it.write(bytes) }
                ?: error("MediaStore openOutputStream returned null")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        return "$relativeDir/$fileName"
    }

    /**
     * Serialise [picked] as a JSON document and land it under public
     * Downloads. Returns the absolute / displayable path + byte count.
     */
    private fun writeExport(picked: List<SignalingMessage>): ExportResult {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val fileName = "openmonitor-signaling-$ts.json"
        val json = encodeMessages(picked).toString().toByteArray(Charsets.UTF_8)

        // API 29+ — MediaStore.Downloads is the no-permission path.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore.Downloads.insert returned null")
            resolver.openOutputStream(uri, "w")?.use { it.write(json) }
                ?: error("MediaStore openOutputStream returned null")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return ExportResult(
                path = "Downloads/$fileName",
                count = picked.size,
                bytes = json.size.toLong(),
            )
        }
        // Fallback for the (impossible-given-minSdk-29) older path.
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        FileOutputStream(file).use { it.write(json) }
        return ExportResult(path = file.absolutePath, count = picked.size, bytes = json.size.toLong())
    }

    private val jsonFmt = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        // Lenient embedding of the per-row decoded blob — SIP text isn't
        // valid JSON, so we fall back to a String literal there.
        encodeDefaults = true
    }

    private fun encodeMessages(picked: List<SignalingMessage>): JsonElement = buildJsonObject {
        put("app", "OpenMonitor")
        put("schema", "openmonitor.signaling.v1")
        put("exported_at_ms", System.currentTimeMillis())
        put("count", picked.size)
        put("messages", buildJsonArray {
            picked.forEach { m -> addJsonObject { encodeMessage(m) } }
        })
    }

    private fun JsonObjectBuilder.encodeMessage(m: SignalingMessage) {
        put("id", m.id)
        put("timestamp_ms", m.timestamp)
        put("rat", m.rat.name)
        put("direction", m.direction.name)
        put("channel", m.channel.name)
        put("log_code", m.logCode)
        put("log_code_hex", m.logCodeHex)
        put("log_code_name", m.logCodeName)
        putJsonObject("cell") {
            put("pci", m.cell.pci)
            put("arfcn", m.cell.arfcn)
            put("rat", m.cell.rat.name)
        }
        put("pdu_hex", m.pduHex)
        put("pdu_length_bytes", m.pduLengthBytes)
        m.messageName?.let { put("message_name", it) }
        m.source?.let { put("source", it) }
        val raw = m.decodedJson
        if (raw != null) {
            // Try to embed structured; fall back to a string when the daemon
            // emitted a non-JSON blob (SIP text uses this path).
            val parsed = runCatching { jsonFmt.parseToJsonElement(raw) }.getOrNull()
            if (parsed != null) {
                put("decoded", parsed)
            } else {
                put("decoded_text", JsonPrimitive(raw))
            }
        }
    }

    companion object {
        /**
         * Default destination for PCAP files. Same writable shell-owned
         * directory the daemon already uses for other artefacts, so the
         * daemon does not need extra SELinux contexts to land the file.
         */
        const val DEFAULT_RECORDING_DIR: String = "/data/local/tmp/openmonitor-pcap/"

        /** Quiet period before a typed search query re-filters the list. */
        private const val QUERY_DEBOUNCE_MS: Long = 150L
    }

    // NOTE: subscription lifecycle (start/stop) is owned by the section-level
    // `SignalViewModel`, not here. The Signaling tab can be composed/disposed
    // repeatedly as the user swipes the HorizontalPager; if we start/stop the
    // data source on this ViewModel's lifecycle the modem stream churns and
    // the buffer resets on every tab switch. We only observe `dataSource`
    // here.
}

/** Bundle the three filter knobs so the combine block stays at 5 flows. */
private data class FilterCriteria(
    val family: SignalingTypeFilter = SignalingTypeFilter.ALL,
    val direction: DirectionFilter = DirectionFilter.ALL,
    val query: String = "",
)

/**
 * Free-text search across the user-visible fields of a message: the
 * decoded summary (`messageName`), log-code name + hex, PDU hex, and the
 * decoded JSON / SIP text. Case-insensitive substring; empty [needle]
 * always matches. [needle] must already be trimmed. Uses
 * `contains(ignoreCase)` rather than `lowercase()` so the multi-KB
 * decoded blobs aren't copied per message per frame.
 */
private fun matchesQuery(m: SignalingMessage, needle: String): Boolean {
    if (needle.isEmpty()) return true
    return m.messageName?.contains(needle, ignoreCase = true) == true ||
        m.logCodeName.contains(needle, ignoreCase = true) ||
        m.logCodeHex.contains(needle, ignoreCase = true) ||
        m.pduHex.contains(needle, ignoreCase = true) ||
        m.decodedJson?.contains(needle, ignoreCase = true) == true
}
