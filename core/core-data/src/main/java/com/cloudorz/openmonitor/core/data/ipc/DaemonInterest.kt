package com.cloudorz.openmonitor.core.data.ipc

/**
 * Subsystem names for the daemon's `set_interest` request. The daemon skips
 * collectors no connected client is interested in (e.g. SurfaceFlinger FPS
 * dumps while only a CPU overlay is up); a connection that never declares an
 * interest gets everything. Names must match `daemon-rust/src/activity.rs`.
 *
 * Several in-process consumers share one daemon connection, so each declares
 * its own set under an owner key via [DaemonClient.setInterest] and the
 * client sends the union ([effective]).
 */
object DaemonInterest {
    const val CPU = "cpu"
    const val GPU = "gpu"
    const val MEM = "mem"
    const val BATT = "batt"
    const val THERMAL = "thermal"
    const val FPS = "fps"
    const val FOCUS = "focus"
    const val PROC = "proc"

    val ALL: Set<String> = setOf(CPU, GPU, MEM, BATT, THERMAL, FPS, FOCUS, PROC)

    /**
     * What the main UI keeps declared while it is hidden: the home-screen
     * widget reads CPU load / temperature and memory from the daemon
     * snapshot, and the battery block is sampled anyway. Leaves out the
     * expensive SurfaceFlinger / `dumpsys activity` / process collectors.
     *
     * Hiding the UI must not withdraw its declaration ([effective] would
     * then fall back to "everything"): the app stays connected in the
     * background, so the daemon would keep sampling at full cost for a UI
     * nobody is looking at.
     */
    val BACKGROUND: Set<String> = setOf(CPU, MEM, THERMAL, BATT)

    /** Owner key for the main UI (everything while it is visible). */
    const val OWNER_UI = "ui"

    /**
     * Owner key for an FPS recording session, which stores CPU / GPU /
     * memory / thermal / process data per frame row whichever overlays or
     * screens happen to be open.
     */
    const val OWNER_FPS_RECORDING = "fps_rec"

    /** Owner key for the floating overlay service. */
    const val OWNER_FLOAT = "float"

    /**
     * Wire value for the given per-owner sets: `null` (= everything, the
     * daemon default) when nobody declared anything or the union already
     * covers every subsystem, otherwise the union.
     */
    fun effective(owners: Collection<Set<String>>): Set<String>? {
        if (owners.isEmpty()) return null
        val union = owners.flatMapTo(HashSet()) { it }
        return if (union.containsAll(ALL)) null else union
    }
}
