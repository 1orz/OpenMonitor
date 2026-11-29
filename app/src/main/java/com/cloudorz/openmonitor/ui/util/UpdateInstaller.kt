package com.cloudorz.openmonitor.ui.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

object UpdateInstaller {

    private const val TAG = "UpdateInstaller"

    /** [DownloadState.Failed] reason used when the downloaded APK fails [verify]. */
    const val ERROR_VERIFICATION_FAILED = -1000

    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
    }

    /**
     * Copies the downloaded APK into app-private cache and checks it before we
     * hand anything to the installer: the download may have come through a
     * third-party mirror, and the platform only rejects a *same-package*
     * update with a different key — an APK under another package name would
     * install as a new app.
     *
     * Checks: package name is ours, versionCode is the one we asked for, the
     * signer is (or rotated from) our own signing cert, and — when trusted
     * metadata provided one — the SHA-256 digest matches.
     *
     * Returns a FileProvider URI for the verified private copy, or null.
     */
    suspend fun verify(
        context: Context,
        downloadedUri: Uri,
        expectedVersionCode: Int,
        expectedSha256: String?,
    ): Uri? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val file = File(dir, "update.apk")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(downloadedUri)
                ?: return@withContext null
            input.use { ins ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
                Log.w(TAG, "digest mismatch: expected $expectedSha256, got $actualSha256")
                file.delete()
                return@withContext null
            }

            val pm = context.packageManager
            val archive = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            if (archive == null ||
                archive.packageName != context.packageName ||
                archive.longVersionCode != expectedVersionCode.toLong() ||
                !signedByUs(pm, context.packageName, archive)
            ) {
                Log.w(TAG, "APK verification failed: pkg=${archive?.packageName} vc=${archive?.longVersionCode}")
                file.delete()
                return@withContext null
            }

            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: Exception) {
            Log.w(TAG, "APK verification error", e)
            file.delete()
            null
        }
    }

    private fun signedByUs(pm: PackageManager, packageName: String, archive: PackageInfo): Boolean {
        val signing = archive.signingInfo ?: return false
        return if (signing.hasMultipleSigners()) {
            val signers = signing.apkContentsSigners
            !signers.isNullOrEmpty() && signers.all {
                pm.hasSigningCertificate(packageName, it.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)
            }
        } else {
            // Lineage includes past certs, so a key rotation still verifies; the
            // lineage itself is signature-checked by the archive parser.
            signing.signingCertificateHistory.orEmpty().any {
                pm.hasSigningCertificate(packageName, it.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)
            }
        }
    }

    /** [apkUri] must be the URI returned by [verify]. */
    fun installApk(context: Context, apkUri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, UpdateDownloader.APK_MIME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    }
}
