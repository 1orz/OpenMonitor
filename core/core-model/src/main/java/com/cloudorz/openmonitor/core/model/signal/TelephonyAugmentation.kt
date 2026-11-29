package com.cloudorz.openmonitor.core.model.signal

/**
 * Hidden ServiceState / TelephonyRegistry fields parsed out of
 * `dumpsys telephony.registry` (and where available, ServiceState.toString()
 * via Shizuku binder). All fields are nullable — a missing field on a
 * particular OEM stack does not invalidate the others.
 */
data class TelephonyAugmentation(
    val nrFrequencyRange: NrFrequencyRange? = null,
    val endcAvailable: Boolean? = null,
    val isUsingCa: Boolean? = null,
    val nrState: String? = null,
    val physicalChannels: List<PhysicalChannelConfig> = emptyList(),
    val cellBandwidthsKhz: List<Int> = emptyList(),
    val lastUpdateMs: Long = 0L,
    /**
     * True when this was derived from public framework APIs
     * (ServiceState.getCellBandwidths, CellInfo connection status,
     * TelephonyDisplayInfo) instead of `dumpsys`: a summary that may lack
     * per-carrier PCI / band and whose padding carriers only carry a
     * bandwidth. UI should label it as an estimate.
     */
    val fromFramework: Boolean = false,
    /**
     * `TelephonyDisplayInfo.getOverrideNetworkType()` label (e.g. "NR_NSA",
     * "NR_ADVANCED", "LTE_CA") — the status-bar icon state. Null when not
     * reported (API 29 or no callback yet).
     */
    val displayOverride: String? = null,
)

enum class NrFrequencyRange {
    LOW,
    MID,
    HIGH,
    MMWAVE,
    UNKNOWN;

    companion object {
        /**
         * Translates the integer reported by `mNrFrequencyRange=N` in
         * `dumpsys telephony.registry`. Mirrors AOSP
         * [android.telephony.ServiceState.FrequencyRange] constants
         * (1=LOW, 2=MID, 3=HIGH, 4=MMWAVE).
         */
        fun fromInt(value: Int?): NrFrequencyRange = when (value) {
            1 -> LOW
            2 -> MID
            3 -> HIGH
            4 -> MMWAVE
            else -> UNKNOWN
        }
    }
}

/**
 * One row of `mPhysicalChannelConfigs` from `dumpsys telephony.registry`. The
 * fields that flow in here mirror the AOSP `PhysicalChannelConfig.toString()`
 * output — every entry is optional because OEM stacks vary in how much they
 * dump (some drop ul* fields, some drop freqRange, etc.).
 *
 * [downlinkChannel] / [uplinkChannel] are EARFCN for LTE and NR-ARFCN for NR.
 * [frequencyRange] mirrors ServiceState.FrequencyRange (1=LOW 2=MID 3=HIGH
 * 4=MMWAVE) on NR carriers; null on LTE.
 */
data class PhysicalChannelConfig(
    val pci: Int? = null,
    val band: Int? = null,
    val bandwidthKhz: Int? = null,
    val uplinkBandwidthKhz: Int? = null,
    val downlinkChannel: Int? = null,
    val uplinkChannel: Int? = null,
    val frequencyRange: Int? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.NONE,
    val rat: RatType = RatType.UNKNOWN,
)

enum class ConnectionStatus {
    PRIMARY,
    SECONDARY,
    NONE;

    companion object {
        fun fromString(value: String?): ConnectionStatus = when {
            value == null -> NONE
            value.equals("PrimaryServing", ignoreCase = true) -> PRIMARY
            value.equals("SecondaryServing", ignoreCase = true) -> SECONDARY
            else -> NONE
        }
    }
}
