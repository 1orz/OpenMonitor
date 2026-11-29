package com.cloudorz.openmonitor.core.model.fps

/**
 * Marker category for a [SessionTimelineEvent]. Drives the marker colour /
 * icon on the FPS session charts and the CSV `category` column. Persisted by
 * [storageName] (the enum name), so renaming a constant breaks old rows —
 * add new constants instead.
 */
enum class SessionEventCategory {
    /** Daemon-recognised modem event (handover, RRC re-establishment, NAS reject, …). */
    CELLULAR,

    /** Serving cell changed (framework CellInfo — works in BASIC mode too). */
    CELL_CHANGE,

    /** Data RAT changed (LTE ↔ NR NSA ↔ NR SA, or lost service). */
    RAT_CHANGE,

    /** PowerManager thermal status changed. */
    THERMAL,

    /** Charger plugged / unplugged. */
    CHARGER,

    /** Display refresh rate changed. */
    REFRESH_RATE,
    ;

    val storageName: String get() = name

    companion object {
        /** Unknown names (rows from a newer build) fall back to [CELLULAR]. */
        fun fromStorage(name: String): SessionEventCategory =
            entries.firstOrNull { it.name == name } ?: CELLULAR
    }
}

/**
 * One timestamped system / cellular event captured while an FPS recording
 * was running. Stored in `fps_session_events`, linked to the FPS session.
 *
 * [label] and [detail] are locale-neutral text (they go into the CSV export
 * verbatim); the UI localises only the [category] name.
 */
data class SessionTimelineEvent(
    /** Wall-clock epoch millis — same clock as `FpsFrameRecord.timestamp`. */
    val timestamp: Long,
    val category: SessionEventCategory,
    /** Stable machine identifier, e.g. `handover`, `rrc_reestablishment`, `lte_attach_reject`. */
    val kind: String,
    /** Short one-line description, e.g. `LTE → NR NSA`. */
    val label: String,
    /** Optional extra context (`rat=lte outcome=failure`); empty when none. */
    val detail: String = "",
)
