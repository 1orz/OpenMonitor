package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.PhysicalChannelConfig
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation

/**
 * Builds a [TelephonyAugmentation] from public framework data only — the
 * BASIC-mode (no dumpsys) substitute for [DumpsysTelephonyAugmenter]:
 *
 *  - `ServiceState.getCellBandwidths()` (API 28): one entry per serving
 *    component carrier, PCC first → carrier count + bandwidths.
 *  - `CellInfo.getCellConnectionStatus()` (API 28): PRIMARY_SERVING /
 *    SECONDARY_SERVING cells → per-carrier PCI / ARFCN / band where the modem
 *    reports them (SCells, and on many modems the NSA NR leg).
 *  - `TelephonyDisplayInfo.getOverrideNetworkType()` (API 30): the 5G NSA /
 *    5G+ / LTE-CA icon state.
 *
 * Inputs are plain values so the mapping is unit-testable on the JVM.
 */
object FrameworkTelephonyMapper {

    // android.telephony.CellInfo.CONNECTION_*
    const val CONNECTION_NONE = 0
    const val CONNECTION_PRIMARY_SERVING = 1
    const val CONNECTION_SECONDARY_SERVING = 2

    // android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_*
    const val OVERRIDE_NONE = 0
    const val OVERRIDE_LTE_CA = 1
    const val OVERRIDE_LTE_ADVANCED_PRO = 2
    const val OVERRIDE_NR_NSA = 3
    const val OVERRIDE_NR_NSA_MMWAVE = 4
    const val OVERRIDE_NR_ADVANCED = 5

    /** First NR-ARFCN of FR2 (24.25 GHz) — TS 38.104 §5.4.2.1. */
    private const val NR_ARFCN_FR2_START = 2_016_667

    /** One cell as seen through CellInfo. Null fields = not reported. */
    data class CarrierInput(
        val rat: RatType,
        val connectionStatus: Int,
        val pci: Int? = null,
        val arfcn: Int? = null,
        val band: Int? = null,
        val bandwidthKhz: Int? = null,
    )

    /**
     * @return null when there is nothing framework-derived to show (API 29
     *   device with no bandwidths, no secondary cells and no display info).
     */
    fun map(
        overrideNetworkType: Int?,
        cellBandwidthsKhz: List<Int>,
        carriers: List<CarrierInput>,
        nowMs: Long,
    ): TelephonyAugmentation? {
        val bandwidths = cellBandwidthsKhz.filter { it > 0 }
        val primary = carriers.firstOrNull { it.connectionStatus == CONNECTION_PRIMARY_SERVING }
        val secondaries = carriers.filter { it.connectionStatus == CONNECTION_SECONDARY_SERVING }

        // Only publish a carrier list when there is real CA evidence
        // (bandwidth list or reported SCells). A lone primary would render as
        // "Single Carrier", which we can't actually know from the framework;
        // the tabs' own primary-only fallback says so honestly instead.
        val hasCaEvidence = bandwidths.isNotEmpty() || secondaries.isNotEmpty()
        val channels = if (hasCaEvidence) buildChannels(primary, secondaries, bandwidths) else emptyList()

        val overrideKnown = overrideNetworkType != null
        if (!hasCaEvidence && !overrideKnown) return null

        val nrSecondary = secondaries.any { it.rat == RatType.NR }
        val endc: Boolean? = when (overrideNetworkType) {
            null -> if (nrSecondary) true else null
            OVERRIDE_NR_NSA, OVERRIDE_NR_NSA_MMWAVE, OVERRIDE_NR_ADVANCED -> true
            else -> nrSecondary
        }
        val usingCa: Boolean? = when {
            bandwidths.size > 1 -> true
            overrideNetworkType == OVERRIDE_LTE_CA -> true
            secondaries.any { it.rat == RatType.LTE } -> true
            bandwidths.size == 1 -> false
            else -> null
        }
        val nrArfcn = (secondaries + listOfNotNull(primary))
            .firstOrNull { it.rat == RatType.NR && it.arfcn != null }?.arfcn
        return TelephonyAugmentation(
            nrFrequencyRange = nrArfcn?.let { nrFrequencyRange(it) },
            endcAvailable = endc,
            isUsingCa = usingCa,
            // Only assert CONNECTED when the modem actually lists the NR leg;
            // an NR_NSA icon alone just means "EN-DC capable" per carrier config.
            nrState = if (nrSecondary) "CONNECTED" else null,
            physicalChannels = channels,
            cellBandwidthsKhz = bandwidths,
            lastUpdateMs = nowMs,
            fromFramework = true,
            displayOverride = overrideNetworkType?.let { overrideLabel(it) },
        )
    }

    private fun buildChannels(
        primary: CarrierInput?,
        secondaries: List<CarrierInput>,
        bandwidths: List<Int>,
    ): List<PhysicalChannelConfig> {
        val out = ArrayList<PhysicalChannelConfig>()
        if (primary != null) {
            out += primary.toConfig(ConnectionStatus.PRIMARY, bandwidths.getOrNull(0))
        }
        for (sc in secondaries) {
            out += sc.toConfig(ConnectionStatus.SECONDARY, null)
        }
        // ServiceState knows more component carriers than CellInfo listed:
        // pad with bandwidth-only SCC rows so the count badge is right.
        // RAT is unknown for these; assume the primary's.
        val padRat = primary?.rat ?: secondaries.firstOrNull()?.rat ?: RatType.LTE
        for (i in out.size until bandwidths.size) {
            out += PhysicalChannelConfig(
                bandwidthKhz = bandwidths[i],
                connectionStatus = ConnectionStatus.SECONDARY,
                rat = padRat,
            )
        }
        return out
    }

    private fun CarrierInput.toConfig(status: ConnectionStatus, fallbackBw: Int?) = PhysicalChannelConfig(
        pci = pci,
        band = band,
        bandwidthKhz = bandwidthKhz ?: fallbackBw,
        downlinkChannel = arfcn,
        frequencyRange = if (rat == RatType.NR) arfcn?.let { nrFrequencyRangeCode(it) } else null,
        connectionStatus = status,
        rat = rat,
    )

    /** ServiceState.FREQUENCY_RANGE_* code (1..4) for an NR-ARFCN. */
    fun nrFrequencyRangeCode(nrArfcn: Int): Int? = when (nrFrequencyRange(nrArfcn)) {
        NrFrequencyRange.LOW -> 1
        NrFrequencyRange.MID -> 2
        NrFrequencyRange.HIGH -> 3
        NrFrequencyRange.MMWAVE -> 4
        NrFrequencyRange.UNKNOWN -> null
    }

    /**
     * LOW < 1 GHz ≤ MID < 3 GHz ≤ HIGH ≤ 6 GHz, FR2 = MMWAVE — the same
     * buckets as AOSP's ServiceState.FrequencyRange.
     */
    fun nrFrequencyRange(nrArfcn: Int): NrFrequencyRange {
        if (nrArfcn < 0 || nrArfcn > 3_279_167) return NrFrequencyRange.UNKNOWN
        if (nrArfcn >= NR_ARFCN_FR2_START) return NrFrequencyRange.MMWAVE
        val khz = NrArfcnLookup.arfcnToFrequencyKHz(nrArfcn)
        return when {
            khz <= 0 -> NrFrequencyRange.UNKNOWN
            khz < 1_000_000 -> NrFrequencyRange.LOW
            khz < 3_000_000 -> NrFrequencyRange.MID
            else -> NrFrequencyRange.HIGH
        }
    }

    fun overrideLabel(type: Int): String? = when (type) {
        OVERRIDE_NONE -> null
        OVERRIDE_LTE_CA -> "LTE_CA"
        OVERRIDE_LTE_ADVANCED_PRO -> "LTE_ADVANCED_PRO"
        OVERRIDE_NR_NSA -> "NR_NSA"
        OVERRIDE_NR_NSA_MMWAVE -> "NR_NSA_MMWAVE"
        OVERRIDE_NR_ADVANCED -> "NR_ADVANCED"
        else -> null
    }
}
