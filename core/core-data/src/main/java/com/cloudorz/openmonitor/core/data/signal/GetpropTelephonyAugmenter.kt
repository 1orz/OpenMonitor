package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.common.ShellExecutor
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.model.signal.BasebandAugmentation
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pulls modem-firmware version and IMS feature flags from `getprop`.
 *
 * One shell invocation pipes through `grep -E` for the keys we care
 * about; per-key `getprop` calls would amplify the executor latency four-
 * to six-fold under SHIZUKU/ROOT. Keys land as `[name]: [value]` lines.
 *
 * `persist.dbg.*` overrides are a tri-state on AOSP:
 * - "" / "0" / not set → treat as disabled
 * - "1"               → enabled
 * - other ints         → leave as null (vendor extension)
 */
@Singleton
class GetpropTelephonyAugmenter @Inject constructor(
    private val executor: ShellExecutor,
) {

    suspend fun augment(): BasebandAugmentation? {
        val text = try {
            val r = executor.execute(BULK_COMMAND)
            if (!r.isSuccess || r.stdout.isBlank()) return null
            r.stdout
        } catch (t: Throwable) {
            Log.d(TAG, "getprop bulk failed", t)
            return null
        }
        return parse(text)
    }

    /** Visible for testing. */
    internal fun parse(text: String): BasebandAugmentation {
        val map = parseKeyValues(text)
        return BasebandAugmentation(
            baseband = map[KEY_BASEBAND]?.takeUnless(String::isEmpty),
            rilImpl = map[KEY_RIL_IMPL]?.takeUnless(String::isEmpty),
            volteEnabled = mapOvr(map[KEY_VOLTE_OVR]),
            vtEnabled = mapOvr(map[KEY_VT_OVR]),
            wfcEnabled = mapOvr(map[KEY_WFC_OVR]),
            defaultNetworkPref = map[KEY_DEFAULT_NETWORK]?.takeUnless(String::isEmpty),
            lastUpdateMs = System.currentTimeMillis(),
        )
    }

    private fun parseKeyValues(text: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (line in text.lineSequence()) {
            val match = LINE_PATTERN.matchEntire(line.trim()) ?: continue
            val key = match.groupValues.getOrNull(1) ?: continue
            val value = match.groupValues.getOrNull(2).orEmpty()
            out[key] = value
        }
        return out
    }

    private fun mapOvr(value: String?): Boolean? {
        val trimmed = value?.trim() ?: return null
        return when (trimmed) {
            "", "0" -> false
            "1" -> true
            else -> null
        }
    }

    companion object {
        private const val TAG = "OM-GetpropTelephony"

        const val KEY_BASEBAND = "gsm.version.baseband"
        const val KEY_RIL_IMPL = "gsm.version.ril-impl"
        const val KEY_VOLTE_OVR = "persist.dbg.volte_avail_ovr"
        const val KEY_VT_OVR = "persist.dbg.vt_avail_ovr"
        const val KEY_WFC_OVR = "persist.dbg.wfc_avail_ovr"
        const val KEY_DEFAULT_NETWORK = "ro.telephony.default_network"

        // Each `getprop` line is "[key]: [value]" — square brackets are
        // literal output and not regex character classes.
        private val LINE_PATTERN = Regex("""\[([^\]]+)\]:\s*\[([^\]]*)\]""")

        // Single shell call. Even on hardened OEMs that block some keys,
        // grep just drops the missing ones.
        internal const val BULK_COMMAND =
            "getprop | grep -E '^\\[(gsm\\.version\\.baseband|gsm\\.version\\.ril-impl|" +
                "persist\\.dbg\\.volte_avail_ovr|persist\\.dbg\\.vt_avail_ovr|" +
                "persist\\.dbg\\.wfc_avail_ovr|ro\\.telephony\\.default_network)\\]'"
    }
}
