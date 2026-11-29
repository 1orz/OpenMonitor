package com.cloudorz.openmonitor.feature.fps

import com.cloudorz.openmonitor.core.common.logging.Log
import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cloudorz.openmonitor.core.data.CsvExporter
import com.cloudorz.openmonitor.core.data.datasource.CpuDataSource
import com.cloudorz.openmonitor.core.data.datasource.DeviceNameSource
import com.cloudorz.openmonitor.core.data.datasource.SocDatabase
import com.cloudorz.openmonitor.core.data.repository.FpsRepository
import com.cloudorz.openmonitor.core.model.fps.FpsFrameRecord
import com.cloudorz.openmonitor.core.model.fps.FpsWatchSession
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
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

data class SessionDeviceInfo(
    val cpuName: String,
    val deviceName: String,
    val osVersion: String,
)

data class CpuClusterInfo(
    val coreIndices: List<Int>,
    val microarchName: String?,
)

data class FpsSessionDetailState(
    val session: FpsWatchSession? = null,
    val records: List<FpsFrameRecord> = emptyList(),
    val loading: Boolean = true,
    val deviceInfo: SessionDeviceInfo? = null,
    val cpuClusters: List<CpuClusterInfo> = emptyList(),
    /** Cellular / system events captured during the recording, oldest first. */
    val timelineEvents: List<SessionTimelineEvent> = emptyList(),
)

@HiltViewModel
class FpsSessionDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val application: Application,
    private val fpsRepository: FpsRepository,
    private val csvExporter: CsvExporter,
    private val socDatabase: SocDatabase,
    private val deviceNameSource: DeviceNameSource,
    private val cpuDataSource: CpuDataSource,
) : ViewModel() {

    private var sessionId: Long = savedStateHandle.get<String>("sessionId")?.toLongOrNull() ?: 0L

    private val _state = MutableStateFlow(FpsSessionDetailState())
    val state: StateFlow<FpsSessionDetailState> = _state.asStateFlow()

    private var initialized = false

    init {
        _state.value = _state.value.copy(deviceInfo = buildDeviceInfo())
        loadCpuClusters()
        if (sessionId > 0L) loadSession()
    }

    private fun loadCpuClusters() {
        viewModelScope.launch {
            try {
                val globalStatus = cpuDataSource.getStaticStatus()
                val clusters = globalStatus.clusters.map { cluster ->
                    val archName = cluster.coreIndices.firstNotNullOfOrNull { idx ->
                        globalStatus.cores.getOrNull(idx)?.microarchName
                    }
                    CpuClusterInfo(
                        coreIndices = cluster.coreIndices,
                        microarchName = archName,
                    )
                }
                _state.value = _state.value.copy(cpuClusters = clusters)
            } catch (e: Exception) {
                Log.w("OM-FpsDetailVM", "Failed to load CPU clusters", e)
            }
        }
    }

    private fun buildDeviceInfo(): SessionDeviceInfo {
        val soc = socDatabase.getSocInfo()
        val cpuName = soc.name.ifBlank { Build.HARDWARE }
        val deviceName = deviceNameSource.getDeviceName()
            ?: "${Build.BRAND} ${Build.MODEL}".trim()
        val osVersion = "Android ${Build.VERSION.RELEASE}"
        return SessionDeviceInfo(cpuName = cpuName, deviceName = deviceName, osVersion = osVersion)
    }

    /** Called from composable when sessionId comes from Navigation3 NavKey. */
    fun initSessionId(id: String) {
        val parsed = id.toLongOrNull() ?: return
        if (parsed == sessionId && initialized) return
        sessionId = parsed
        loadSession()
    }

    private fun loadSession() {
        initialized = true
        viewModelScope.launch {
            fpsRepository.getSessionById(sessionId)
                .catch { e -> Log.w("OM-FpsDetailVM", "session flow error", e) }
                .collect { session ->
                    _state.value = _state.value.copy(session = session)
                }
        }
        viewModelScope.launch {
            fpsRepository.getSessionFrames(sessionId)
                .catch { e -> Log.w("OM-FpsDetailVM", "frames flow error", e) }
                .collect { records ->
                    _state.value = _state.value.copy(records = records, loading = false)
                }
        }
        viewModelScope.launch {
            fpsRepository.getTimelineEvents(sessionId)
                .catch { e -> Log.w("OM-FpsDetailVM", "timeline flow error", e) }
                .collect { events ->
                    _state.value = _state.value.copy(timelineEvents = events)
                }
        }
    }

    private fun buildFileName(ext: String): String {
        val session = _state.value.session
        val pkg = session?.packageName?.takeIf { it.isNotBlank() }?.replace('.', '_') ?: "unknown"
        val ts = session?.beginTime?.takeIf { it > 0 } ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
        return "fps_rec_${pkg}_$stamp.$ext"
    }

    fun saveCsvToDownloads(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val fileName = buildFileName("csv")
            val msg = withContext(Dispatchers.IO) {
                saveToDownloads(fileName, "text/csv") { out ->
                    csvExporter.exportFpsSession(sessionId, out)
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
                    Log.w("OM-FpsDetailVM", "Share image prep failed", e)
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
                    ) { out -> csvExporter.exportFpsSession(sessionId, out) }
                } catch (e: Exception) {
                    Log.w("OM-FpsDetailVM", "Share CSV prep failed", e)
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
            Log.w("OM-FpsDetailVM", "Save to Downloads failed", e)
            application.getString(com.cloudorz.openmonitor.core.ui.R.string.fps_save_failed)
        }
    }
}
