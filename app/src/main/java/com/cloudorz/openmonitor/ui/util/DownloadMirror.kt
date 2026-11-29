package com.cloudorz.openmonitor.ui.util

/**
 * GitHub download mirror options. Mainland-China users can hit transient
 * blocks / very slow speeds against `github.com` and `objects.githubusercontent.com`,
 * so we expose a few of the active community reverse-proxies as a prefix.
 *
 * Each mirror is applied as a literal URL prefix:
 *   `https://ghfast.top/` + `https://github.com/.../foo.apk`
 *
 * `OFFICIAL` rewrites nothing — that's the safe default. The mirror set is
 * deliberately small; long-tail mirrors come and go and we don't want to
 * ship dead options.
 */
enum class DownloadMirror(
    val value: Int,
    private val prefix: String?,
    /** Host probed for the connectivity latency badge in settings. */
    val probeHost: String,
    val probePort: Int = 443,
) {
    // OFFICIAL probes api.github.com — that's the only host the app talks to
    // directly when checking updates; the binary download is a CDN redirect
    // (objects.githubusercontent.com) we cannot anticipate ahead of time.
    OFFICIAL(0, null, probeHost = "api.github.com"),
    GHFAST(1, "https://ghfast.top/", probeHost = "ghfast.top"),
    GHPROXY_NET(2, "https://ghproxy.net/", probeHost = "ghproxy.net");

    fun rewrite(url: String): String {
        val p = prefix ?: return url
        if (url.isEmpty()) return url
        // Avoid double-prefixing if a caller hands us an already-rewritten URL
        // (defensive — we only ever feed this raw github.com release URLs).
        if (url.startsWith(p)) return url
        return p + url
    }

    companion object {
        fun fromValue(v: Int): DownloadMirror = entries.firstOrNull { it.value == v } ?: OFFICIAL
    }
}
