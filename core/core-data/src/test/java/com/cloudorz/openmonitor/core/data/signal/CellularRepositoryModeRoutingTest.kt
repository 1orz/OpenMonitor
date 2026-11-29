package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.model.PrivilegeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The full mode-routing E2E (start/stop, augmenter dispatch, snapshot
 * emission) requires an Android instrumentation runner because
 * [CellularRepository] touches `TelephonyManager`/`SubscriptionManager`
 * directly. What we can verify on the host JVM is the static capability
 * mapping that the data layer surfaces to the UI — that's exposed via the
 * companion-object [CellularRepository.capabilityFor] helper.
 */
class CellularRepositoryModeRoutingTest {

    @Test
    fun `BASIC mode reports framework-only capability`() {
        val cap = CellularRepository.capabilityFor(PrivilegeMode.BASIC, sdk = 35)
        assertTrue(cap.canReadServingCells)
        assertTrue(cap.canReadNeighbors)
        assertTrue(cap.canReadBasebandVersion)
        assertFalse(cap.canReadNrFrequencyRange)
        // CA summary + EN-DC come from public framework APIs, flagged as such.
        assertTrue(cap.canReadCarrierAggregationMatrix)
        assertTrue(cap.caFromFramework)
        assertTrue(cap.canReadEndcStatus)
        assertTrue(cap.canReadDisplayInfo)
        assertFalse(cap.canReadFullServiceState)
        assertFalse(cap.canReadImeiPerSlot)
        assertFalse(cap.canReadVolteStatus)
        assertFalse(cap.canSetPreferredNetworkType)
    }

    @Test
    fun `BASIC capability matrix across SDK levels`() {
        // API 29: bandwidth list / SECONDARY_SERVING only, no DisplayInfo.
        val q = CellularRepository.capabilityFor(PrivilegeMode.BASIC, sdk = 29)
        assertTrue(q.canReadCarrierAggregationMatrix)
        assertTrue(q.caFromFramework)
        assertFalse(q.canReadEndcStatus)
        assertFalse(q.canReadDisplayInfo)
        // API 30+: TelephonyDisplayInfo drives the EN-DC indicator.
        for (sdk in listOf(30, 31, 34, 36)) {
            val cap = CellularRepository.capabilityFor(PrivilegeMode.BASIC, sdk)
            assertTrue("sdk=$sdk", cap.canReadEndcStatus)
            assertTrue("sdk=$sdk", cap.canReadDisplayInfo)
            assertTrue("sdk=$sdk", cap.caFromFramework)
        }
    }

    @Test
    fun `ADB mode unlocks dumpsys-class fields but not full ServiceState`() {
        val cap = CellularRepository.capabilityFor(PrivilegeMode.ADB, sdk = 35)
        assertTrue(cap.canReadNrFrequencyRange)
        assertTrue(cap.canReadCarrierAggregationMatrix)
        assertTrue(cap.canReadEndcStatus)
        assertTrue(cap.canReadVolteStatus)
        assertFalse(cap.canReadFullServiceState)
        assertFalse(cap.canReadImeiPerSlot)
        assertFalse(cap.canSetPreferredNetworkType)
    }

    @Test
    fun `SHIZUKU mode adds full ServiceState and per-slot IMEI`() {
        val cap = CellularRepository.capabilityFor(PrivilegeMode.SHIZUKU, sdk = 35)
        assertTrue(cap.canReadFullServiceState)
        assertTrue(cap.canReadImeiPerSlot)
        assertTrue(cap.canReadNrFrequencyRange)
        assertTrue(cap.canReadCarrierAggregationMatrix)
        assertTrue(cap.canReadVolteStatus)
        assertFalse(cap.canSetPreferredNetworkType)
    }

    @Test
    fun `ROOT mode unlocks set-preferred-network-type`() {
        val cap = CellularRepository.capabilityFor(PrivilegeMode.ROOT, sdk = 35)
        assertTrue(cap.canReadFullServiceState)
        assertTrue(cap.canReadImeiPerSlot)
        assertTrue(cap.canSetPreferredNetworkType)
        assertTrue(cap.canReadVolteStatus)
    }

    @Test
    fun `pre-R SDK gates NR frequency range and CA matrix even under ADB`() {
        // API 29 (Q) — pre-R fields stay locked even when the privilege
        // tier permits the binder call, because the dumpsys layout pre-R
        // doesn't carry them.
        val cap = CellularRepository.capabilityFor(PrivilegeMode.ADB, sdk = 29)
        assertFalse(cap.canReadNrFrequencyRange)
        // The dumpsys matrix is R+, but the framework summary still covers Q.
        assertTrue(cap.canReadCarrierAggregationMatrix)
        assertTrue(cap.caFromFramework)
        assertFalse(cap.canReadEndcStatus)
        assertTrue(cap.canReadVolteStatus)
        // From R the dumpsys matrix takes over.
        assertFalse(CellularRepository.capabilityFor(PrivilegeMode.ADB, sdk = 30).caFromFramework)
    }

    @Test
    fun `pre-Q gates VoLTE status even under SHIZUKU`() {
        val cap = CellularRepository.capabilityFor(PrivilegeMode.SHIZUKU, sdk = 28)
        assertFalse(cap.canReadVolteStatus)
        // ROOT however always reports VoLTE — vendor getprops are uniformly
        // accessible.
        val rootCap = CellularRepository.capabilityFor(PrivilegeMode.ROOT, sdk = 28)
        assertTrue(rootCap.canReadVolteStatus)
    }

    @Test
    fun `mode order intuition - upgrades only unlock fields, never lock them`() {
        // Sanity: any field the basic mode sees is also visible at higher
        // tiers, so the upgrade is monotonic on the bit fields we mark.
        val sdk = 35
        val basic = CellularRepository.capabilityFor(PrivilegeMode.BASIC, sdk)
        val adb = CellularRepository.capabilityFor(PrivilegeMode.ADB, sdk)
        val shizuku = CellularRepository.capabilityFor(PrivilegeMode.SHIZUKU, sdk)
        val root = CellularRepository.capabilityFor(PrivilegeMode.ROOT, sdk)

        assertTrue(basic.canReadServingCells && adb.canReadServingCells)
        assertTrue(adb.canReadNrFrequencyRange == shizuku.canReadNrFrequencyRange)
        assertTrue(shizuku.canReadFullServiceState && root.canReadFullServiceState)
        assertTrue(root.canSetPreferredNetworkType)
        assertEquals(basic.canReadServingCells, root.canReadServingCells)
    }
}
