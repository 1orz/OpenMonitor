package com.cloudorz.openmonitor.core.data.ipc

import kotlinx.serialization.json.JsonObject

/**
 * One DIAG indication pushed by the daemon. Mirror of the daemon-side
 * `DaemonFrame::DiagIndication` variant; the payload schema follows
 * the same shape as the one-shot `diag_query` response with the same
 * `source` tag (so collectors can reuse `DiagRepository.parseSignalInfo`
 * / `parseSysInfo` / etc.).
 */
data class DiagIndicationFrame(
    /** `sig_info` | `sys_info` | `serving_system` | `rf_band` */
    val source: String,
    /** Wall-clock microseconds since UNIX epoch (daemon-side). */
    val tsUs: Long,
    /** Service-specific JSON payload. */
    val payload: JsonObject,
)
