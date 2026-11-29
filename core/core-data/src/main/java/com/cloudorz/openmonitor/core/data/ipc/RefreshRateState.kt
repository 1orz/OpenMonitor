package com.cloudorz.openmonitor.core.data.ipc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Daemon `refresh_rate_state` reply (see `daemon-rust/src/refresh.rs`). */
@Serializable
data class RefreshRateState(
    /** `oplus` / `vivo` / `generic` — which vendor control path is active. */
    val vendor: String = "generic",
    /** Live panel rate (LTPO-aware) or active mode rate, × 100. `-1` = unknown. */
    @SerialName("current_hz_x100") val currentHzX100: Int = -1,
    /** Lockable rates at the current resolution, ascending. */
    val rates: List<Int> = emptyList(),
    /** Rate the display is pinned to, `null` = system policy. */
    @SerialName("locked_hz") val lockedHz: Int? = null,
    /** LTPO / adaptive refresh on; `null` = no vendor LTPO control. */
    val ltpo: Boolean? = null,
)
