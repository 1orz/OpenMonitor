package com.cloudorz.openmonitor.ui.util

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Running(
        val bytesDownloaded: Long,
        val bytesTotal: Long,
        val bytesPerSec: Long,
    ) : DownloadState

    data class Completed(val uri: Uri) : DownloadState
    data class Failed(val reason: Int) : DownloadState
}

object UpdateDownloader {
    private const val PREFS = "update_downloader"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val KEY_EXPECTED_VERSION = "expected_version_code"
    private const val POLL_INTERVAL_MS = 500L

    /**
     * Enqueue a new download, or return the existing download id if one is already
     * in-flight / completed for this exact version. DownloadManager itself supports
     * resuming interrupted downloads.
     */
    fun startOrResume(
        context: Context,
        url: String,
        versionName: String,
        versionCode: Int,
    ): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dm = context.getSystemService(DownloadManager::class.java)
            ?: error("DownloadManager unavailable")

        val existingId = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        val expectedVersion = prefs.getInt(KEY_EXPECTED_VERSION, 0)
        if (existingId != -1L && expectedVersion == versionCode) {
            val status = queryStatus(dm, existingId)
            if (status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PAUSED ||
                status == DownloadManager.STATUS_SUCCESSFUL
            ) {
                return existingId
            }
            // Failed or stale — remove and re-enqueue below.
            dm.remove(existingId)
        } else if (existingId != -1L) {
            // Stored id belongs to a different version; discard it.
            dm.remove(existingId)
        }

        val fileName = "OpenMonitor-v${versionName}.apk"
        val request = DownloadManager.Request(url.toUri()).apply {
            // Title shows in the system DownloadManager notification. Use the
            // file name verbatim so the row never falls back to "OpenMonitor 0 0"
            // when the server hasn't reported Content-Length yet.
            setTitle(fileName)
            setDescription("v$versionName · build $versionCode")
            setMimeType(APK_MIME)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val id = dm.enqueue(request)
        prefs.edit {
            putLong(KEY_DOWNLOAD_ID, id)
            putInt(KEY_EXPECTED_VERSION, versionCode)
        }
        return id
    }

    fun observe(context: Context, downloadId: Long): Flow<DownloadState> = flow {
        val dm = context.getSystemService(DownloadManager::class.java)
            ?: run {
                emit(DownloadState.Failed(DownloadManager.ERROR_UNKNOWN))
                return@flow
            }

        // Sliding-window speed: DownloadManager updates COLUMN_BYTES_DOWNLOADED_SO_FAR
        // in chunks, so a raw inst-bps poll alternates between "0" and a big spike
        // every few hundred ms. Average over the last ~3 s instead of one tick.
        // Each entry: (timestamp_ms, bytes_so_far).
        val window = ArrayDeque<Pair<Long, Long>>()
        val windowMs = 3000L

        while (true) {
            val snapshot = querySnapshot(dm, downloadId)
            if (snapshot == null) {
                emit(DownloadState.Failed(DownloadManager.ERROR_UNKNOWN))
                return@flow
            }
            when (snapshot.status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uri = dm.getUriForDownloadedFile(downloadId)
                    if (uri != null) emit(DownloadState.Completed(uri))
                    else emit(DownloadState.Failed(DownloadManager.ERROR_UNKNOWN))
                    return@flow
                }
                DownloadManager.STATUS_FAILED -> {
                    emit(DownloadState.Failed(snapshot.reason))
                    return@flow
                }
                else -> {
                    val now = System.currentTimeMillis()
                    window.addLast(now to snapshot.bytesSoFar)
                    while (window.isNotEmpty() && now - window.first().first > windowMs) {
                        window.removeFirst()
                    }
                    val speed = if (window.size >= 2) {
                        val (t0, b0) = window.first()
                        val (t1, b1) = window.last()
                        val dt = (t1 - t0).coerceAtLeast(1L)
                        ((b1 - b0).coerceAtLeast(0L) * 1000L / dt)
                    } else 0L
                    emit(
                        DownloadState.Running(
                            bytesDownloaded = snapshot.bytesSoFar,
                            bytesTotal = snapshot.bytesTotal,
                            bytesPerSec = speed,
                        ),
                    )
                }
            }
            delay(POLL_INTERVAL_MS)
        }
    }.flowOn(Dispatchers.IO)

    fun cancel(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        if (id != -1L) {
            context.getSystemService(DownloadManager::class.java)?.remove(id)
        }
        prefs.edit { clear() }
    }

    private data class Snapshot(
        val status: Int,
        val bytesSoFar: Long,
        val bytesTotal: Long,
        val reason: Int,
    )

    private fun querySnapshot(dm: DownloadManager, id: Long): Snapshot? {
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            return Snapshot(
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                bytesSoFar = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                bytesTotal = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
            )
        }
    }

    private fun queryStatus(dm: DownloadManager, id: Long): Int =
        querySnapshot(dm, id)?.status ?: -1

    const val APK_MIME = "application/vnd.android.package-archive"
}
