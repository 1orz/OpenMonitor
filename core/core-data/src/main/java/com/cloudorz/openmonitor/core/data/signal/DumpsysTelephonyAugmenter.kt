package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.common.ShellExecutor
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.model.signal.ConnectionStatus
import com.cloudorz.openmonitor.core.model.signal.NrFrequencyRange
import com.cloudorz.openmonitor.core.model.signal.PhysicalChannelConfig
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Parses `dumpsys telephony.registry` text into [TelephonyAugmentation].
 *
 * Each field is extracted independently with a try/null fall-through —
 * a regex miss on one OEM string format does not invalidate the others.
 * Format references: AOSP `frameworks/base/telephony/.../TelephonyRegistry.dump()`
 * and `ServiceState.toString()`.
 *
 * Expected stable anchors (verified against API 31–35 dumps):
 * - `mNrState=NONE|RESTRICTED|NOT_RESTRICTED|CONNECTED`
 * - `mNrFrequencyRange=N` where 1=LOW 2=MID 3=HIGH 4=MMWAVE
 * - `mIsEndcAvailable=true|false`
 * - `mIsUsingCarrierAggregation=true|false`
 * - `mPhysicalChannelConfigs=[{...}, {...}]` blocks each carrying
 *   `mPhysicalCellId`, `mBand`, `mCellBandwidthDownlinkKhz`,
 *   `mConnectionStatus`, `mNetworkType`/`mRat`.
 * - `mCellBandwidths=[N1,N2,...]` (kHz)
 *
 * The registry prints one `Phone Id=N` block per modem, each with its own
 * copy of the fields above, so the dump is split per phone first (see
 * [parseByPhone]); otherwise every field would come from Phone 0's block.
 */
@Singleton
class DumpsysTelephonyAugmenter @Inject constructor(
    private val executor: ShellExecutor,
) {

    /** Per-phone results keyed by phone id (== SIM slot index), or null on failure. */
    suspend fun augment(): Map<Int, TelephonyAugmentation>? {
        val text = try {
            val r = executor.execute("dumpsys telephony.registry")
            if (!r.isSuccess || r.stdout.isBlank()) return null
            r.stdout
        } catch (t: Throwable) {
            Log.d(TAG, "dumpsys telephony.registry failed", t)
            return null
        }
        return parseByPhone(text)
    }

    /**
     * Split the dump on its `Phone Id=N` headers and [parse] each section on
     * its own. A dump without headers (single-SIM / OEM format) maps entirely
     * to phone 0. Visible for testing.
     */
    internal fun parseByPhone(text: String): Map<Int, TelephonyAugmentation> {
        val heads = REGEX_PHONE_ID.findAll(text).toList()
        if (heads.isEmpty()) return mapOf(0 to parse(text))
        return heads.mapIndexedNotNull { i, m ->
            val phoneId = m.groupValues[1].toIntOrNull() ?: return@mapIndexedNotNull null
            val end = heads.getOrNull(i + 1)?.range?.first ?: text.length
            phoneId to parse(text.substring(m.range.last + 1, end))
        }.toMap()
    }

    /** Visible for testing. */
    internal fun parse(text: String): TelephonyAugmentation {
        val nrState = runCatching {
            REGEX_NR_STATE.find(text)?.groupValues?.getOrNull(1)
        }.getOrNull()

        val nrFrequencyRange = runCatching {
            val raw = REGEX_NR_FREQ_RANGE.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            raw?.let { NrFrequencyRange.fromInt(it) }
        }.getOrNull()

        val endcAvailable = runCatching {
            REGEX_ENDC.find(text)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()
        }.getOrNull()

        val isUsingCa = runCatching {
            REGEX_CA.find(text)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()
        }.getOrNull()

        val physicalChannels = runCatching { parsePhysicalChannelConfigs(text) }.getOrNull().orEmpty()

        val cellBandwidthsKhz = runCatching { parseCellBandwidths(text) }.getOrNull().orEmpty()

        return TelephonyAugmentation(
            nrFrequencyRange = nrFrequencyRange,
            endcAvailable = endcAvailable,
            isUsingCa = isUsingCa,
            nrState = nrState,
            physicalChannels = physicalChannels,
            cellBandwidthsKhz = cellBandwidthsKhz,
            lastUpdateMs = System.currentTimeMillis(),
        )
    }

    private fun parsePhysicalChannelConfigs(text: String): List<PhysicalChannelConfig> {
        // Extract everything inside `mPhysicalChannelConfigs=...` up to the
        // next field anchor. Some firmwares wrap the list in `{}`, others in
        // `[]`; the inner blocks reliably begin with "PhysicalChannelConfig"
        // or "{" and contain `mConnectionStatus=...`.
        val match = REGEX_PCC_BLOCK.find(text) ?: return emptyList()
        val body = match.groupValues.getOrNull(1)?.trim().orEmpty()
        if (body.isEmpty()) return emptyList()

        return REGEX_PCC_ENTRY.findAll(body).map { m ->
            val entry = m.value
            val pci = REGEX_PCC_PCI.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val band = REGEX_PCC_BAND.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val bw = REGEX_PCC_BANDWIDTH.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val ulBw = REGEX_PCC_UL_BANDWIDTH.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val dlChan = REGEX_PCC_DL_CHAN.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val ulChan = REGEX_PCC_UL_CHAN.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val freqRange = parseFrequencyRange(REGEX_PCC_FREQ_RANGE.find(entry)?.groupValues?.getOrNull(1))
            val statusRaw = REGEX_PCC_STATUS.find(entry)?.groupValues?.getOrNull(1)
            val ratRaw = REGEX_PCC_RAT.find(entry)?.groupValues?.getOrNull(1)
            PhysicalChannelConfig(
                pci = pci,
                band = band,
                bandwidthKhz = bw,
                uplinkBandwidthKhz = ulBw,
                downlinkChannel = dlChan,
                uplinkChannel = ulChan,
                frequencyRange = freqRange,
                connectionStatus = ConnectionStatus.fromString(statusRaw),
                rat = mapRat(ratRaw),
            )
        }
            // Some OEM stacks (e.g. OxygenOS 15 on the 8 Elite) always dump a
            // single all-zero PhysicalChannelConfig placeholder even on an
            // active NR SA carrier. Rendering it produces a bogus "Single
            // Carrier / band n0 / ARFCN 0" card, so drop entries that carry no
            // channel identity at all — the display layer then synthesises the
            // primary carrier from the serving cell instead.
            .filterNot { it.isPlaceholder() }
            .toList()
    }

    /** True when a parsed config carries no usable channel identity — the
     *  degenerate all-zero row some stacks emit as a placeholder. */
    private fun PhysicalChannelConfig.isPlaceholder(): Boolean =
        (band == null || band == 0) &&
            (downlinkChannel == null || downlinkChannel == 0) &&
            (uplinkChannel == null || uplinkChannel == 0) &&
            (bandwidthKhz == null || bandwidthKhz == 0)

    /**
     * Parse a `mFrequencyRange=` value. Newer AOSP prints the enum name
     * (`LOW`/`MID`/`HIGH`/`MMWAVE`/`UNKNOWN`) via
     * `ServiceState.frequencyRangeToString()`; older builds print the raw int.
     * Returns the 1..4 code [PhysicalChannelConfig.frequencyRange] expects, or
     * null when unknown / absent.
     */
    private fun parseFrequencyRange(raw: String?): Int? {
        val v = raw?.trim() ?: return null
        v.toIntOrNull()?.let { return it.takeIf { code -> code in 1..4 } }
        return when (v.uppercase()) {
            "LOW" -> 1
            "MID" -> 2
            "HIGH" -> 3
            "MMWAVE" -> 4
            else -> null
        }
    }

    private fun parseCellBandwidths(text: String): List<Int> {
        val match = REGEX_CELL_BANDWIDTHS.find(text) ?: return emptyList()
        val raw = match.groupValues.getOrNull(1)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(',', ' ')
            .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toIntOrNull() }
    }

    private fun mapRat(raw: String?): RatType {
        val v = raw?.uppercase() ?: return RatType.UNKNOWN
        return when {
            v.contains("NR") -> RatType.NR
            v.contains("LTE") -> RatType.LTE
            v.contains("WCDMA") || v.contains("UMTS") || v.contains("HSPA") -> RatType.WCDMA
            v.contains("TD_SCDMA") || v.contains("TDSCDMA") -> RatType.TDSCDMA
            v.contains("GSM") || v.contains("GPRS") || v.contains("EDGE") -> RatType.GSM
            v.contains("CDMA") -> RatType.CDMA
            v.contains("EVDO") -> RatType.EVDO
            else -> RatType.UNKNOWN
        }
    }

    companion object {
        private const val TAG = "OM-DumpsysTelephony"

        private val REGEX_PHONE_ID = Regex("""(?m)^\s*Phone Id=(\d+)""")

        private val REGEX_NR_STATE = Regex("""mNrState=(\w+)""")
        private val REGEX_NR_FREQ_RANGE = Regex("""mNrFrequencyRange=(\d+)""")
        private val REGEX_ENDC = Regex("""mIsEndcAvailable=(true|false)""")
        // AOSP `ServiceState.toString()` prints `isUsingCarrierAggregation=`
        // (no `m` prefix); some vendor dumps use `mIsUsingCarrierAggregation=`.
        // Match either so the flag isn't silently dropped.
        private val REGEX_CA = Regex("""[Ii]sUsingCarrierAggregation=(true|false)""")

        // Capture from `mPhysicalChannelConfigs=` up to the next `m<Word>=`
        // sentinel that begins on its own (whitespace-padded) line, without
        // crossing into the next top-level field.
        private val REGEX_PCC_BLOCK = Regex(
            """mPhysicalChannelConfigs=([\s\S]*?)(?=\n\s*m[A-Z]\w*=|\n\s*\}|$)""",
        )
        // Each entry begins with `{` and ends at the matching closing brace.
        // Tolerant: also accepts AOSP's "[PhysicalChannelConfig: ...]" form.
        private val REGEX_PCC_ENTRY = Regex(
            """\{[^{}]*\}|\[PhysicalChannelConfig:[^]]*\]""",
        )
        private val REGEX_PCC_PCI = Regex("""mPhysicalCellId=(-?\d+)""")
        private val REGEX_PCC_BAND = Regex("""mBand=(-?\d+)""")
        private val REGEX_PCC_BANDWIDTH = Regex("""mCellBandwidthDownlinkKhz=(-?\d+)""")
        private val REGEX_PCC_UL_BANDWIDTH = Regex("""mCellBandwidthUplinkKhz=(-?\d+)""")
        private val REGEX_PCC_DL_CHAN = Regex("""mDownlinkChannelNumber=(-?\d+)""")
        private val REGEX_PCC_UL_CHAN = Regex("""mUplinkChannelNumber=(-?\d+)""")
        // Value is either an int (older builds) or the enum name
        // (LOW/MID/HIGH/MMWAVE/UNKNOWN) on newer AOSP — capture the token and
        // normalise in [parseFrequencyRange].
        private val REGEX_PCC_FREQ_RANGE = Regex("""mFrequencyRange=(-?\w+)""")
        private val REGEX_PCC_STATUS = Regex("""mConnectionStatus=(\w+)""")
        private val REGEX_PCC_RAT = Regex("""m(?:NetworkType|Rat)=(\w+)""")

        private val REGEX_CELL_BANDWIDTHS = Regex("""mCellBandwidths=\[([^\]]*)\]""")
    }
}
