package com.cloudorz.openmonitor.core.data.floatpreset

/**
 * Pure per-app preset auto-switch state machine, fed by periodic foreground
 * samples. Kept free of Android types so it is unit-testable; the float
 * service owns the polling loop and performs the returned [Action]s.
 *
 * Debounce: a foreground package must stay put for [debounceMs] before it is
 * acted on, so a quick hop through the launcher / recents / a share sheet
 * doesn't flap the overlay. Each settled package is acted on once; samples of
 * [ignoredPackages] (System UI, our own app) and blank samples are skipped
 * entirely so pulling down the shade or opening OpenMonitor's settings over a
 * game neither commits a switch nor resets the pending candidate.
 */
class FloatPresetAutoSwitcher(
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val ignoredPackages: Set<String> = emptySet(),
) {
    sealed interface Action {
        data object None : Action

        /**
         * Apply [presetId]. [captureBaseline] is true when nothing was
         * auto-applied before, i.e. the caller should snapshot the current
         * layout first so [Revert] can restore it.
         */
        data class Apply(val presetId: String, val captureBaseline: Boolean) : Action

        /** Left every mapped app: go back to the default preset (or the captured baseline). */
        data object Revert : Action
    }

    private var candidate: String? = null
    private var candidateSinceMs = 0L
    private var settledPackage: String? = null

    /** Preset currently applied by this switcher, or null when the layout is the user's own. */
    var activePresetId: String? = null
        private set

    fun onForegroundSample(
        packageName: String?,
        nowMs: Long,
        mappings: Map<String, String>,
        availablePresetIds: Set<String>,
    ): Action {
        if (packageName.isNullOrBlank() || packageName in ignoredPackages) return Action.None

        if (packageName != candidate) {
            candidate = packageName
            candidateSinceMs = nowMs
        }
        if (nowMs - candidateSinceMs < debounceMs) return Action.None
        if (packageName == settledPackage) return Action.None
        settledPackage = packageName

        val target = FloatPresets.resolveForPackage(packageName, mappings, availablePresetIds)
        val active = activePresetId
        return when {
            target == null && active == null -> Action.None
            target == null -> {
                activePresetId = null
                Action.Revert
            }
            target == active -> Action.None
            else -> {
                activePresetId = target
                Action.Apply(target, captureBaseline = active == null)
            }
        }
    }

    /**
     * The user applied a preset (or toggled monitors) by hand: their choice
     * wins, so nothing is reverted when the current app is left. The settled
     * package is kept, so the current app's mapping doesn't immediately fight
     * the manual choice either.
     */
    fun onManualOverride() {
        activePresetId = null
    }

    /**
     * Seed [activePresetId] from persisted state after a service / process
     * restart, so an app that is still mapped is recognised as already
     * switched (no second Apply that would capture the preset as baseline)
     * and leaving it still reverts.
     */
    fun restoreActive(presetId: String?) {
        activePresetId = presetId?.takeIf { it.isNotBlank() }
    }

    /** Auto-switch was turned off: revert if we had switched, and forget all state. */
    fun onDisabled(): Action {
        val hadActive = activePresetId != null
        candidate = null
        candidateSinceMs = 0L
        settledPackage = null
        activePresetId = null
        return if (hadActive) Action.Revert else Action.None
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 2_000L
    }
}
