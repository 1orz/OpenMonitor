package com.cloudorz.openmonitor.core.data.ipc

/**
 * Holder for the daemon ↔ app HMAC handshake key.
 *
 * The 32-byte pre-shared key is embedded into the App at build time as
 * `BuildConfig.DAEMON_HANDSHAKE_KEY` (a 64-char lowercase hex string sourced
 * from `local.properties::daemon.handshake.key`). [com.cloudorz.openmonitor.MonitorApp]
 * decodes it once at startup and stores the bytes here so [DaemonClient] —
 * living in `:core:core-data` and unable to import the App's BuildConfig —
 * can read them via this static reference.
 *
 * `null` when the build did not provide a key (sentinel-deny — caller
 * refuses to connect, matching the daemon-side zero-key sentinel).
 */
object DaemonHandshakeKey {
    @Volatile
    var bytes: ByteArray? = null
        set(value) {
            field = if (value != null && value.size == 32) value else null
        }

    /**
     * Decode a 64-char lowercase hex string into a 32-byte key, then set
     * [bytes]. Empty / malformed input clears the key (treated as no-key).
     */
    fun setFromHex(hex: String?) {
        bytes = if (hex.isNullOrBlank()) null else decode64Hex(hex)
    }

    private fun decode64Hex(hex: String): ByteArray? {
        if (hex.length != 64) return null
        val out = ByteArray(32)
        var i = 0
        while (i < 32) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
            i++
        }
        return out
    }
}
