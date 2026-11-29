package com.cloudorz.openmonitor.core.model.signal

/**
 * Modem-firmware and IMS feature flags pulled from `getprop`. Most fields
 * are world-readable on AOSP-compliant builds; a few `persist.dbg.*`
 * properties are restricted on hardened OEMs and only resolve under
 * SHIZUKU/ROOT.
 */
data class BasebandAugmentation(
    val baseband: String? = null,
    val rilImpl: String? = null,
    val volteEnabled: Boolean? = null,
    val vtEnabled: Boolean? = null,
    val wfcEnabled: Boolean? = null,
    val defaultNetworkPref: String? = null,
    val lastUpdateMs: Long = 0L,
)
