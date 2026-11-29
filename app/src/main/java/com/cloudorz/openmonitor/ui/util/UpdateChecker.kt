package com.cloudorz.openmonitor.ui.util

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri
import com.cloudorz.openmonitor.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionName: String = "",
    val versionCode: Int = 0,
    val downloadUrl: String = "",
    val changelog: String = "",
    /** GitHub release page, for flows we can't complete in-app (downgrades). */
    val releaseUrl: String = "",
    /**
     * Hex SHA-256 of the asset, from the GitHub API's `digest` field. Only set
     * when the metadata came straight from api.github.com: a digest relayed by
     * a third-party mirror is no stronger than the binary it serves.
     */
    val sha256: String? = null,
    val hasUpdate: Boolean = false,
    val isDowngrade: Boolean = false,
    val isError: Boolean = false,
)

object UpdateChecker {

    private const val API_URL = "https://api.github.com/repos/1orz/OpenMonitor/releases?per_page=30"

    /** Release metadata may come through a mirror, so never follow a download
     *  URL that doesn't point at our own GitHub release assets. */
    private const val DOWNLOAD_URL_PREFIX = "https://github.com/1orz/OpenMonitor/releases/download/"
    private const val RELEASE_PAGE_PREFIX = "https://github.com/1orz/OpenMonitor/releases"
    private const val PREFS_NAME = "update_checker"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_CACHED_JSON = "cached_json_v2"
    private const val KEY_CACHED_TRUSTED = "cached_json_trusted"
    private const val CACHE_DURATION_MS = 24 * 60 * 60 * 1000L // 24h

    // Assets are named OpenMonitor-v1.2.3_10203-<abi>-release.apk (stable/beta)
    // or OpenMonitor-v1.2.3-alpha.1_10203-<abi>-alpha.apk (alpha).
    private val APK_REGEX = Regex("""OpenMonitor-v(.+?)_(\d+)-(.+?)-(?:release|alpha)\.apk""")

    suspend fun check(
        context: Context,
        channel: UpdateChannel,
        mirror: DownloadMirror = DownloadMirror.OFFICIAL,
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)

        val cached = if (now - lastCheck < CACHE_DURATION_MS) {
            prefs.getString(KEY_CACHED_JSON, null)?.let { body ->
                runCatching { JSONArray(body) }.getOrNull()
            }?.let { it to prefs.getBoolean(KEY_CACHED_TRUSTED, false) }
        } else null

        val (releases, trusted) = cached ?: fetchReleases(mirror)
            ?: return@withContext UpdateInfo(isError = true)

        // Don't cache empty arrays — GitHub may still be publishing, and we
        // shouldn't block re-checks for 24h when there's nothing to compare against.
        if (cached == null && releases.length() > 0) {
            prefs.edit {
                putLong(KEY_LAST_CHECK, now)
                putString(KEY_CACHED_JSON, releases.toString())
                putBoolean(KEY_CACHED_TRUSTED, trusted)
            }
        }

        pickForChannel(releases, channel, trusted)
    }

    fun clearCache(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    /**
     * Try the user's selected mirror first; if it fails, transparently retry
     * against `api.github.com` direct. The fallback covers the case where a
     * proxy is set but happens to be down — we'd rather show "Up to date" than
     * "check failed" because of a third-party outage.
     *
     * The second value is true only when the JSON came from api.github.com
     * directly, i.e. its asset digests can be trusted.
     */
    private fun fetchReleases(mirror: DownloadMirror): Pair<JSONArray, Boolean>? {
        val mirrored = mirror.rewrite(API_URL)
        if (mirrored != API_URL) {
            fetchReleasesFrom(mirrored)?.let { return it to false }
        }
        return fetchReleasesFrom(API_URL)?.let { it to true }
    }

    private fun fetchReleasesFrom(url: String): JSONArray? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "OpenMonitor-Android")
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            JSONArray(body)
        } catch (_: Exception) {
            null
        }
    }

    private fun pickForChannel(releases: JSONArray, channel: UpdateChannel, trusted: Boolean): UpdateInfo {
        val deviceAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            val tag = release.optString("tag_name", "")
            val prerelease = release.optBoolean("prerelease", false)
            if (!matchesChannel(channel, tag, prerelease)) continue
            val assets = release.optJSONArray("assets") ?: continue
            val releaseUrl = release.optString("html_url", "")
                .takeIf { it.startsWith(RELEASE_PAGE_PREFIX) } ?: RELEASE_PAGE_PREFIX
            val info = pickAsset(assets, deviceAbi, release.optString("body", ""), releaseUrl, trusted)
                ?: continue
            return info
        }
        return UpdateInfo()
    }

    private fun matchesChannel(channel: UpdateChannel, tag: String, prerelease: Boolean): Boolean {
        val isAlpha = tag.contains("-alpha")
        val isBeta = tag.contains("-beta")
        return when (channel) {
            UpdateChannel.STABLE -> !prerelease && !isAlpha && !isBeta
            UpdateChannel.BETA -> isBeta
            UpdateChannel.ALPHA -> isAlpha
        }
    }

    private fun pickAsset(
        assets: JSONArray,
        deviceAbi: String,
        changelog: String,
        releaseUrl: String,
        trusted: Boolean,
    ): UpdateInfo? {
        var bestMatch: UpdateInfo? = null
        var universalMatch: UpdateInfo? = null

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            if (!name.endsWith(".apk")) continue

            val match = APK_REGEX.find(name) ?: continue
            val versionName = match.groupValues[1]
            val versionCode = match.groupValues[2].toIntOrNull() ?: continue
            val abi = match.groupValues[3]
            val downloadUrl = asset.optString("browser_download_url", "")
            if (!downloadUrl.startsWith(DOWNLOAD_URL_PREFIX)) continue
            val sha256 = if (trusted) {
                asset.optString("digest", "")
                    .takeIf { it.startsWith("sha256:") }
                    ?.removePrefix("sha256:")
                    ?.lowercase()
            } else null

            val info = UpdateInfo(
                versionName = versionName,
                versionCode = versionCode,
                downloadUrl = downloadUrl,
                changelog = changelog,
                releaseUrl = releaseUrl,
                sha256 = sha256,
                hasUpdate = versionCode > BuildConfig.VERSION_CODE,
                isDowngrade = versionCode < BuildConfig.VERSION_CODE,
            )

            when {
                abi == deviceAbi -> bestMatch = info
                abi == "universal" -> universalMatch = info
            }
        }

        return bestMatch ?: universalMatch
    }

    fun openDownload(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (_: Exception) {}
    }
}
