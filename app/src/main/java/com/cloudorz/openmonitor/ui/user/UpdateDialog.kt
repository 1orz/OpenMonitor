package com.cloudorz.openmonitor.ui.user

import android.app.DownloadManager
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.unit.dp
import com.cloudorz.openmonitor.BuildConfig
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.ui.util.DownloadMirror
import com.cloudorz.openmonitor.ui.util.DownloadState
import com.cloudorz.openmonitor.ui.util.UpdateChecker
import com.cloudorz.openmonitor.ui.util.UpdateDownloader
import com.cloudorz.openmonitor.ui.util.UpdateInfo
import com.cloudorz.openmonitor.ui.util.UpdateInstaller
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import kotlinx.coroutines.launch

@Composable
fun UpdateDialog(
    info: UpdateInfo,
    mirror: DownloadMirror,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var downloadId by remember { mutableStateOf<Long?>(null) }
    var state by remember { mutableStateOf<DownloadState>(DownloadState.Idle) }
    var verifying by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val downloadUrl = remember(info.downloadUrl, mirror) { mirror.rewrite(info.downloadUrl) }

    LaunchedEffect(downloadId) {
        val id = downloadId ?: return@LaunchedEffect
        UpdateDownloader.observe(context, id).collect { state = it }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.update_dialog_title, info.versionName))
        },
        text = {
            Column {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (info.changelog.isNotBlank()) {
                        Markdown(
                            content = info.changelog,
                            typography = markdownTypography(
                                h1 = MaterialTheme.typography.titleLarge,
                                h2 = MaterialTheme.typography.titleMedium,
                                h3 = MaterialTheme.typography.titleSmall,
                                h4 = MaterialTheme.typography.bodyLarge,
                                h5 = MaterialTheme.typography.bodyMedium,
                                h6 = MaterialTheme.typography.bodySmall,
                                textLink = TextLinkStyles(
                                    style = SpanStyle(color = MaterialTheme.colorScheme.primary),
                                ),
                            ),
                        )
                    } else {
                        Text(
                            stringResource(R.string.update_dialog_no_changelog),
                            color = MaterialTheme.colorScheme.outline,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                if (info.isDowngrade) {
                    // PackageInstaller rejects a lower versionCode over an installed
                    // release build, so don't offer a download that can't install.
                    Text(
                        text = stringResource(
                            R.string.update_dialog_downgrade_notice,
                            info.versionName,
                            BuildConfig.VERSION_NAME,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    DownloadStatusRow(
                        state = state,
                        versionCode = info.versionCode,
                    )
                }
            }
        },
        confirmButton = {
            val current = state
            if (info.isDowngrade) {
                Button(onClick = { UpdateChecker.openDownload(context, info.releaseUrl) }) {
                    Text(stringResource(R.string.update_dialog_open_release))
                }
            } else when (current) {
                is DownloadState.Idle -> {
                    Button(onClick = {
                        downloadId = UpdateDownloader.startOrResume(
                            context = context,
                            url = downloadUrl,
                            versionName = info.versionName,
                            versionCode = info.versionCode,
                        )
                    }) {
                        Text(stringResource(R.string.update_dialog_download))
                    }
                }

                is DownloadState.Running -> {
                    TextButton(onClick = {
                        UpdateDownloader.cancel(context)
                        downloadId = null
                        state = DownloadState.Idle
                    }) {
                        Text(stringResource(R.string.update_dialog_cancel_download))
                    }
                }

                is DownloadState.Completed -> {
                    Button(
                        enabled = !verifying,
                        onClick = {
                            verifying = true
                            scope.launch {
                                // The APK may have come through a third-party mirror:
                                // check package/signer/version (+digest) before installing.
                                val verified = UpdateInstaller.verify(
                                    context = context,
                                    downloadedUri = current.uri,
                                    expectedVersionCode = info.versionCode,
                                    expectedSha256 = info.sha256,
                                )
                                verifying = false
                                if (verified != null) {
                                    UpdateInstaller.installApk(context, verified)
                                } else {
                                    UpdateDownloader.cancel(context)
                                    downloadId = null
                                    state = DownloadState.Failed(UpdateInstaller.ERROR_VERIFICATION_FAILED)
                                }
                            }
                        },
                    ) {
                        Text(
                            stringResource(
                                if (verifying) R.string.update_dialog_verifying
                                else R.string.update_dialog_install,
                            ),
                        )
                    }
                }

                is DownloadState.Failed -> {
                    Button(onClick = {
                        UpdateDownloader.cancel(context)
                        downloadId = UpdateDownloader.startOrResume(
                            context = context,
                            url = downloadUrl,
                            versionName = info.versionName,
                            versionCode = info.versionCode,
                        )
                        state = DownloadState.Idle
                    }) {
                        Text(stringResource(R.string.update_dialog_retry))
                    }
                }
            }
        },
        dismissButton = {
            val dismissLabel = if (state is DownloadState.Running) {
                R.string.update_dialog_minimize
            } else {
                R.string.update_dialog_close
            }
            TextButton(onClick = onDismiss) {
                Text(stringResource(dismissLabel))
            }
        },
    )
}

@Composable
private fun DownloadStatusRow(state: DownloadState, versionCode: Int) {
    val context = LocalContext.current
    when (state) {
        is DownloadState.Idle -> {
            // Nothing to show — user hasn't tapped Download yet.
        }

        is DownloadState.Running -> {
            val progress = if (state.bytesTotal > 0) {
                state.bytesDownloaded.toFloat() / state.bytesTotal.toFloat()
            } else 0f
            Column(modifier = Modifier.fillMaxWidth()) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val sizeText = if (state.bytesTotal > 0) {
                        "${Formatter.formatShortFileSize(context, state.bytesDownloaded)} / " +
                            Formatter.formatShortFileSize(context, state.bytesTotal)
                    } else {
                        Formatter.formatShortFileSize(context, state.bytesDownloaded)
                    }
                    Text(
                        text = sizeText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Spacer(Modifier.fillMaxWidth().weight(1f, fill = false))
                    Text(
                        text = Formatter.formatShortFileSize(context, state.bytesPerSec) + "/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        is DownloadState.Completed -> {
            Text(
                text = stringResource(R.string.update_dialog_ready_to_install, versionCode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        is DownloadState.Failed -> {
            Text(
                text = if (state.reason == UpdateInstaller.ERROR_VERIFICATION_FAILED) {
                    stringResource(R.string.update_dialog_verify_failed)
                } else {
                    stringResource(
                        R.string.update_dialog_failed_reason,
                        describeFailure(state.reason),
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

private fun describeFailure(reason: Int): String = when (reason) {
    DownloadManager.ERROR_HTTP_DATA_ERROR -> "HTTP data error"
    DownloadManager.ERROR_CANNOT_RESUME -> "cannot resume"
    DownloadManager.ERROR_INSUFFICIENT_SPACE -> "insufficient space"
    DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage not mounted"
    DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "file already exists"
    DownloadManager.ERROR_FILE_ERROR -> "file error"
    DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "too many redirects"
    DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "unhandled HTTP code"
    else -> "code $reason"
}
