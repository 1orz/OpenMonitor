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
    /**
     * True when the CA matrix / EN-DC flags come from public framework APIs
     * (ServiceState.getCellBandwidths, CellInfo connection status,
     * TelephonyDisplayInfo) rather than `dumpsys`. The data is a summary:
     * carrier count, bandwidths and whatever the modem reports for
     * secondary-serving cells — no per-CC PCI list. UI labels it as a
     * framework estimate.
     */
    val caFromFramework: Boolean = false,
    /** TelephonyDisplayInfo (5G NSA / 5G+ / LTE-CA icon state), API 30+. */
    val canReadDisplayInfo: Boolean = false,
)
