package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.model.signal.CellularSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract the cellular data layer fulfils. UI code consumes [snapshots]
 * read-only; the [start] / [stop] pair gates the underlying telephony
 * listener so the radio APIs aren't churned when no Signal screen is on
 * top.
 */
interface SignalDataSource {
    val snapshots: StateFlow<CellularSnapshot>

    fun start()
    fun stop()
}
