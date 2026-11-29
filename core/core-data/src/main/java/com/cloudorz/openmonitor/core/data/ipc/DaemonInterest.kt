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

    /** Owner key for the main UI (everything while it is visible). */
    const val OWNER_UI = "ui"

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
