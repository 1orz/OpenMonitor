package com.cloudorz.openmonitor.feature.signal.ui.components

import com.cloudorz.openmonitor.core.common.PrivilegeMode
import com.cloudorz.openmonitor.core.model.signal.SourceCapability

/**
 * Three-state classification of a single capability-gated field. The
 * diagnostics tab and per-row inline chips both read this to pick the
 * green / yellow / gray rendering.
 */
sealed class FieldStatus {
    data object Available : FieldStatus()
    data class LockedByMode(val requiredMode: PrivilegeMode) : FieldStatus()
    data class Unsupported(val reasonRes: Int) : FieldStatus()
}

/**
 * Centralized derivation of a [FieldStatus] from a capability flag.
 * `capability` may be null while the upstream snapshot is still booting;
 * we treat that as locked at the [requiredMode] level so the UI shows
 * yellow chips instead of false greens.
 */
fun deriveFieldStatus(
    capability: SourceCapability?,
    fieldFlag: SourceCapability.() -> Boolean,
    requiredMode: PrivilegeMode,
): FieldStatus {
    val flag = capability?.fieldFlag() ?: false
    return if (flag) FieldStatus.Available else FieldStatus.LockedByMode(requiredMode)
}
