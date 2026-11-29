package com.cloudorz.openmonitor.core.model.signal

/**
 * Field-availability matrix for the active privilege mode on the current
 * device. Used by the diagnostics UI to mark a field "available" /
 * "needs-upgrade" / "device-unsupported" without the data layer leaking
 * raw permission state into the ViewModel.
 *
 * Fields without an explicit override default to the most pessimistic
 * setting; the data layer flips them on per-mode in [CellularRepository].
 */
data class SourceCapability(
    val canReadServingCells: Boolean = true,
    val canReadNeighbors: Boolean = true,
    val canReadNrFrequencyRange: Boolean = false,
    val canReadCarrierAggregationMatrix: Boolean = false,
    val canReadEndcStatus: Boolean = false,
    val canReadFullServiceState: Boolean = false,
    val canReadImeiPerSlot: Boolean = false,
    val canReadBasebandVersion: Boolean = false,
    val canReadVolteStatus: Boolean = false,
    val canSetPreferredNetworkType: Boolean = false,
    val canReadModemDiag: Boolean = false,
    val canLockBand: Boolean = false,
)
