package com.cloudorz.openmonitor.core.data.signaling

/**
 * Result of a successful PCAP recording session, parsed from the daemon's
 * `pcap_export_stop` reply. The daemon emits the JSON shape
 * `{"path": "...", "bytes": N, "records": M}`; the Kotlin layer keeps the
 * exact field semantics so the UI can render byte count and frame count
 * without recomputing them.
 *
 * `id` carries the recording identifier the daemon hands back from
 * `pcap_export_start` (also echoed on stop). It is *not* the same as a
 * path — the daemon assigns it internally so concurrent recordings could
 * be addressed individually. Today we keep exactly one recording at a
 * time, but stamping every result with its `id` keeps the IPC shape
 * forward-compatible.
 */
data class PcapRecordingResult(
    /** Daemon-assigned recording id (echoed on stop). */
    val id: String,
    /** Absolute filesystem path of the finalised `.pcap` file. */
    val path: String,
    /** Number of bytes written to disk. */
    val bytes: Long,
    /** Number of GSMTAP records appended over the recording. */
    val records: Long,
)
