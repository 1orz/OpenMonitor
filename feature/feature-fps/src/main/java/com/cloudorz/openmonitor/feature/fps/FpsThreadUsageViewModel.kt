package com.cloudorz.openmonitor.feature.fps

import com.cloudorz.openmonitor.core.common.logging.Log
import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.CsvExporter
import com.cloudorz.openmonitor.core.data.repository.FpsRepository
import com.cloudorz.openmonitor.core.model.fps.FpsThreadSample
import com.cloudorz.openmonitor.core.model.fps.FpsWatchSession
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

private const val TOP_THREAD_COUNT = 10

data class FpsThreadSeries(
    val tid: Int,
    val name: String,
    val avgPct: Double,
    val maxPct: Double,
    /** Aligned to the session timeline; one entry per recorded second. */
    val series: List<Double>,
    val firstTimestamp: Long,
    val lastTimestamp: Long,
)

data class FpsThreadUsageState(
    val loading: Boolean = true,
    val threads: List<FpsThreadSeries> = emptyList(),
    val sessionStart: Long = 0L,
    val sessionEnd: Long = 0L,
)

@HiltViewModel
class FpsThreadUsageViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val application: Application,
    private val fpsRepository: FpsRepository,
    private val csvExporter: CsvExporter,
) : ViewModel() {

    private var sessionId: Long = savedStateHandle.get<String>("sessionId")?.toLongOrNull() ?: 0L
    private var session: FpsWatchSession? = null

    private val _state = MutableStateFlow(FpsThreadUsageState())
    val state: StateFlow<FpsThreadUsageState> = _state.asStateFlow()

    private var initialized = false

    init {
        if (sessionId > 0L) {
            loadSessionMeta()
            load()
        }
    }

    fun initSessionId(id: String) {
        val parsed = id.toLongOrNull() ?: return
        if (parsed == sessionId && initialized) return
        sessionId = parsed
        loadSessionMeta()
        load()
    }

    private fun loadSessionMeta() {
        viewModelScope.launch {
            fpsRepository.getSessionById(sessionId)
                .catch { _ -> }
                .collect { session = it }
        }
    }

    private fun load() {
        initialized = true
        viewModelScope.launch {
            val series = withContext(Dispatchers.Default) { aggregate(fpsRepository.getThreadSamples(sessionId)) }
            _state.value = FpsThreadUsageState(
                loading = false,
                threads = series.list,
                sessionStart = series.start,
                sessionEnd = series.end,
            )
        }
    }

    private data class Aggregated(
        val list: List<FpsThreadSeries>,
        val start: Long,
        val end: Long,
    )

    private fun aggregate(samples: List<FpsThreadSample>): Aggregated {
        if (samples.isEmpty()) return Aggregated(emptyList(), 0L, 0L)
        val start = samples.first().timestamp
        val end = samples.last().timestamp
        // Align to per-second buckets so each thread's series has the same x axis.
        val bucketCount = ((end - start) / 1000L).toInt().coerceAtLeast(0) + 1
        val byTid = samples.groupBy { it.tid }
        val list = byTid.mapNotNull { (tid, list) ->
            val series = DoubleArray(bucketCount)
            list.forEach { s ->
                val idx = ((s.timestamp - start) / 1000L).toInt().coerceIn(0, bucketCount - 1)
                // Last writer wins within a bucket; daemon already throttles to 1 Hz.
                series[idx] = s.cpuPct
            }
            val max = series.maxOrNull() ?: 0.0
            // Drop threads whose entire series is 0 — they add noise without signal.
            if (max <= 0.0) return@mapNotNull null
            val name = list.lastOrNull()?.name ?: ""
            val nonZero = series.filter { it > 0.0 }
            val avg = if (nonZero.isNotEmpty()) nonZero.average() else 0.0
            FpsThreadSeries(
                tid = tid,
                name = name,
                avgPct = avg,
                maxPct = max,
                series = series.toList(),
                firstTimestamp = list.first().timestamp,
                lastTimestamp = list.last().timestamp,
            )
        }.sortedByDescending { it.avgPct }
            .take(TOP_THREAD_COUNT)
        return Aggregated(list, start, end)
    }

    private fun buildFileName(ext: String): String {
        val pkg = session?.packageName?.takeIf { it.isNotBlank() }?.replace('.', '_') ?: "unknown"
        val ts = session?.beginTime?.takeIf { it > 0 } ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
        return "fps_threads_${pkg}_$stamp.$ext"
    }

    fun saveCsvToDownloads(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val fileName = buildFileName("csv")
            val msg = withContext(Dispatchers.IO) {
                saveToDownloads(fileName, "text/csv") { out ->
                    csvExporter.exportFpsThreadSamples(sessionId, out)
                }
            }
            onResult(msg)
        }
    }

    fun saveImageToDownloads(bitmap: Bitmap, onResult: (String) -> Unit) {
        viewModelScope.launch {
            val fileName = buildFileName("png")
            val msg = withContext(Dispatchers.IO) {
                try {
                    saveToDownloads(fileName, "image/png") { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
            onResult(msg)
        }
    }

    fun shareImage(
        bitmap: Bitmap,
        onReady: (Uri) -> Unit,
        onError: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val fileName = buildFileName("png")
            val uri = withContext(Dispatchers.IO) {
                try {
                    publishToMediaStore(
                        collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        relativePath = Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor",
                        displayName = fileName,
                        mimeType = "image/png",
                    ) { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
                } catch (e: Exception) {
                    Log.w("OM-FpsThreadVM", "Share image prep failed", e)
                    null
                } finally {
                    bitmap.recycle()
                }
            }
            if (uri != null) onReady(uri)
            else onError(application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_share_failed))
        }
    }

    fun shareCsv(
        onReady: (Uri) -> Unit,
        onError: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val fileName = buildFileName("csv")
            val uri = withContext(Dispatchers.IO) {
                try {
                    publishToMediaStore(
                        collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        relativePath = Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor",
                        displayName = fileName,
                        mimeType = "text/csv",
                    ) { out -> csvExporter.exportFpsThreadSamples(sessionId, out) }
                } catch (e: Exception) {
                    Log.w("OM-FpsThreadVM", "Share CSV prep failed", e)
                    null
                }
            }
            if (uri != null) onReady(uri)
            else onError(application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_share_failed))
        }
    }

    private suspend fun publishToMediaStore(
        collection: Uri,
        relativePath: String,
        displayName: String,
        mimeType: String,
        write: suspend (java.io.OutputStream) -> Unit,
    ): Uri? {
        val resolver = application.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { write(it) }
                ?: run { resolver.delete(uri, null, null); return null }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        resolver.update(uri, done, null, null)
        return uri
    }

    private suspend fun saveToDownloads(
        fileName: String,
        mimeType: String,
        write: suspend (java.io.OutputStream) -> Unit,
    ): String {
        return try {
            val resolver = application.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OpenMonitor")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_save_failed)
            resolver.openOutputStream(uri)?.use { write(it) }
                ?: return application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_save_failed)
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_saved_to_downloads, fileName)
        } catch (e: Exception) {
            Log.w("OM-FpsThreadVM", "Save to Downloads failed", e)
            application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_save_failed)
        }
    }
}
