package com.cloudorz.openmonitor.ui.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * One-shot TCP-connect probe for a download mirror — used as a coarse
 * connectivity / latency signal under the mirror dropdown in settings.
 *
 * We deliberately do not issue an HTTP request: half the mirrors aggressively
 * redirect or rate-limit unauthenticated probes, and the only failure mode we
 * care about for "is this proxy reachable from here" is the TCP handshake
 * itself. A successful `connect()` means the user can at least open a TLS
 * session; it does not promise the upstream proxy is healthy.
 */
sealed interface MirrorLatency {
    data object Probing : MirrorLatency
    data class Ok(val ms: Long) : MirrorLatency
    data object Failed : MirrorLatency
}

object MirrorProbe {
    private const val TIMEOUT_MS = 3_000

    suspend fun probe(mirror: DownloadMirror): MirrorLatency = withContext(Dispatchers.IO) {
        val sock = Socket()
        try {
            val started = System.nanoTime()
            sock.connect(InetSocketAddress(mirror.probeHost, mirror.probePort), TIMEOUT_MS)
            val ms = (System.nanoTime() - started) / 1_000_000L
            MirrorLatency.Ok(ms)
        } catch (_: Exception) {
            MirrorLatency.Failed
        } finally {
            runCatching { sock.close() }
        }
    }
}
