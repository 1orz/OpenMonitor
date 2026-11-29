package com.cloudorz.openmonitor.core.data.timeline

import com.cloudorz.openmonitor.core.model.fps.SessionEventCategory
import com.cloudorz.openmonitor.core.model.fps.SessionTimelineEvent
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.CellularSnapshot
import com.cloudorz.openmonitor.core.model.signal.ServingState
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTimelineMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun daemon(raw: String): SessionTimelineEvent? =
        SessionTimelineMapper.fromDaemonEvent(json.parseToJsonElement(raw) as JsonObject)

    private fun daemonEvent(
        kind: String,
        summary: String = "",
        outcome: String = "in_progress",
        details: String = "{}",
        source: String = "diag",
    ) = daemon(
        """
        {"timestamp_ms": 1700000000000, "rat": "lte", "category": "rrc",
         "outcome": "$outcome", "kind": "$kind", "summary": "$summary",
         "details": $details, "source": "$source"}
        """.trimIndent(),
    )

    // ---- Daemon events -------------------------------------------------------

    @Test
    fun `nas reject is kept with wire kind and context detail`() {
        val ev = daemonEvent("lte_attach_reject", "EMM attach reject (#15)", outcome = "failure")!!
        assertEquals(1700000000000L, ev.timestamp)
        assertEquals(SessionEventCategory.CELLULAR, ev.category)
        assertEquals("lte_attach_reject", ev.kind)
        assertEquals("EMM attach reject (#15)", ev.label)
        assertEquals("rat=lte outcome=failure source=diag", ev.detail)
    }

    @Test
    fun `routine signalling is dropped`() {
        assertNull(daemonEvent("lte_rrc_measurement_report", "RRC measurementReport (UL-DCCH)"))
        assertNull(daemonEvent("nr_rrc_system_information", "NR RRC systemInformation (BCCH)"))
        assertNull(daemonEvent("lte_service_request", "EMM service request"))
        assertNull(daemonEvent("other_rrc", "RRC mibConfig (BCCH-BCH)"))
    }

    @Test
    fun `rrc setup and release on every idle cycle are dropped`() {
        assertNull(daemonEvent("lte_rrc_connection_setup", "RRC rrcConnectionSetup (DL_CCCH)"))
        assertNull(daemonEvent("lte_rrc_connection_release", "RRC rrcConnectionRelease (DL_DCCH)", outcome = "success"))
        assertNull(daemonEvent("nr_rrc_setup", "NR RRC rrcSetup (DL_CCCH)"))
        assertNull(daemonEvent("nr_rrc_release", "NR RRC rrcRelease (DL_DCCH)", outcome = "success"))
        assertNull(daemonEvent("lte_tracking_area_update_accept", "EMM Tracking area update accept", outcome = "success"))
        assertNull(daemonEvent("nr5g_pdu_session_establish_accept", "5GSM PDU session establishment accept", outcome = "success"))
        assertNull(daemonEvent("real_signal_drop", "RSRP -95 -> -110"))
    }

    @Test
    fun `routine kinds that fail are kept`() {
        assertEquals("nr_rrc_setup", daemonEvent("nr_rrc_setup", "NR RRC rrcSetup", outcome = "failure")?.kind)
        assertEquals("signal_drop", daemonEvent("real_signal_drop", "RSRP lost", outcome = "failure")?.kind)
    }

    @Test
    fun `noisy kind with failure outcome is kept`() {
        val ev = daemonEvent("lte_security_mode_command", "EMM security mode reject", outcome = "failure")
        assertEquals("lte_security_mode_command", ev?.kind)
    }

    /** One daemon `DecodedIe` as serialised on the wire. */
    private fun ie(name: String, value: String) =
        """{"iei": null, "name": "$name", "value": $value, "raw_hex": ""}"""

    private fun list(vararg entries: String) = """{"kind": "list", "entries": [${entries.joinToString(",")}]}"""

    private val unknown = """{"kind": "unknown"}"""

    /**
     * Hampi-walked LTE DL-DCCH reconfiguration (root → message → C1 →
     * RrcConnectionReconfiguration → … r8 IEs) with the given
     * `mobility_control_info` value.
     */
    private fun lteReconfigDetails(mobility: String): String {
        val r8 = ie(
            "RrcConnectionReconfiguration_r8",
            list(ie("meas_config", unknown), ie("mobility_control_info", mobility)),
        )
        val msg = ie(
            "RrcConnectionReconfiguration",
            list(ie("rrc_transaction_identifier", """{"kind": "u8", "value": 1}"""), ie("critical_extensions", list(ie("C1", list(r8))))),
        )
        val root = ie("LTE DL-DCCH-Message", list(ie("message", list(ie("C1", list(msg))))))
        return """{"channel": "DL_DCCH", "pdu_hex": "", "ies": [$root]}"""
    }

    @Test
    fun `reconfiguration is only kept when it is a handover`() {
        assertNull(daemonEvent("lte_rrc_connection_reconfiguration", "RRC rrcConnectionReconfiguration (DL_DCCH)"))
        val lte = daemonEvent(
            "lte_rrc_connection_reconfiguration",
            "RRC rrcConnectionReconfiguration (DL_DCCH)",
            details = lteReconfigDetails(list(ie("target_phys_cell_id", """{"kind": "u16", "value": 301}"""))),
        )
        assertEquals(SessionTimelineMapper.KIND_HANDOVER, lte?.kind)
    }

    @Test
    fun `absent mobility control info serialised as null is not a handover`() {
        assertNull(
            daemonEvent(
                "lte_rrc_connection_reconfiguration",
                "RRC rrcConnectionReconfiguration (DL_DCCH)",
                details = lteReconfigDetails(unknown),
            ),
        )
        // Raw JSON null value (not wrapped in an IeValue) must not count either.
        assertNull(
            daemonEvent(
                "lte_rrc_connection_reconfiguration",
                "RRC rrcConnectionReconfiguration (DL_DCCH)",
                details = "{\"ies\": [${ie("mobility_control_info", "null")}]}",
            ),
        )
    }

    @Test
    fun `daemon handover flag marks an nr reconfiguration as handover`() {
        // NR reconfigurationWithSync sits inside the masterCellGroup OCTET
        // STRING the IE tree leaves as bytes; the daemon decodes it and
        // sets details.handover.
        val cellGroup = ie("master_cell_group", list(ie("[0]", "{\"kind\": \"u8\", \"value\": 171}")))
        val nr = daemonEvent(
            "nr_rrc_reconfiguration",
            "NR RRC rrcReconfiguration (DL_DCCH)",
            details = "{\"channel\": \"DL_DCCH\", \"handover\": true, \"ies\": [$cellGroup]}",
        )
        assertEquals(SessionTimelineMapper.KIND_HANDOVER, nr?.kind)
        assertNull(
            daemonEvent(
                "nr_rrc_reconfiguration",
                "NR RRC rrcReconfiguration (DL_DCCH)",
                details = "{\"channel\": \"DL_DCCH\", \"ies\": [$cellGroup]}",
            ),
        )
    }

    @Test
    fun `present nr reconfiguration with sync ie is a handover`() {
        val spCell = ie(
            "sp_cell_config",
            list(ie("reconfiguration_with_sync", list(ie("new_ue_identity", "{\"kind\": \"u16\", \"value\": 4660}")))),
        )
        val nr = daemonEvent(
            "nr_rrc_reconfiguration",
            "NR RRC rrcReconfiguration (DL_DCCH)",
            details = "{\"ies\": [$spCell]}",
        )
        assertEquals(SessionTimelineMapper.KIND_HANDOVER, nr?.kind)
    }

    @Test
    fun `re-establishment is recognised from the other_rrc summary`() {
        val ev = daemonEvent("other_rrc", "RRC rrcConnectionReestablishmentRequest (UL-CCCH)")
        assertEquals(SessionTimelineMapper.KIND_RRC_REESTABLISHMENT, ev?.kind)
    }

    @Test
    fun `ims registration is recognised from the summary`() {
        val ev = daemonEvent("other_nas", "IMS SIP REGISTER 200 OK")
        assertEquals(SessionTimelineMapper.KIND_IMS_REGISTRATION, ev?.kind)
    }

    @Test
    fun `nas registration mentioning imsi is not ims`() {
        val ev = daemonEvent("nr5g_registration_request", "5GMM Registration request (IMSI)")
        assertEquals("nr5g_registration_request", ev?.kind)
        val reject = daemonEvent("lte_attach_reject", "EMM Attach reject (#2 IMSI unknown in HSS) registration", outcome = "failure")
        assertEquals("lte_attach_reject", reject?.kind)
    }

    @Test
    fun `qmi real_ kinds unknown to the app enum keep their meaning`() {
        assertEquals("band_change", daemonEvent("real_band_change", "Band 3 -> 7")?.kind)
        assertEquals("plmn_change", daemonEvent("real_plmn_change", "PLMN 46000 -> 46001")?.kind)
    }

    @Test
    fun `qmi rat and registration changes are left to the framework tracker`() {
        assertNull(daemonEvent("real_rat_change", "RAT LTE -> ENDC"))
        assertNull(daemonEvent("real_registration_state_change", "Registered -> Searching"))
    }

    @Test
    fun `fixture events are tagged as mock`() {
        val ev = daemonEvent("lte_attach_accept", "EMM attach accept", outcome = "success", source = "fixture")!!
        assertEquals("[M] EMM attach accept", ev.label)
        assertTrue(ev.detail.contains("source=fixture"))
    }

    @Test
    fun `malformed events are rejected without throwing`() {
        assertNull(daemon("""{"kind": "lte_attach_accept"}"""))
        assertNull(daemon("""{"timestamp_ms": 1, "summary": "x"}"""))
        // Non-primitive where a primitive is expected must not throw.
        assertNull(daemon("""{"timestamp_ms": {"x": 1}, "kind": "lte_attach_accept"}"""))
        val ev = daemon("""{"timestamp_ms": 5, "kind": "lte_attach_accept", "summary": ["a"]}""")
        assertEquals("lte_attach_accept", ev?.label)
    }

    // ---- Serving cell / RAT ------------------------------------------------

    private val lteCell = Cell(type = "LTE", eci = 1001, pci = 12, earfcn = 1850)

    private fun snapshot(
        slot: Slot,
        displayOverride: String? = null,
        vararg extraSlots: Slot,
    ) = CellularSnapshot(
        timestampMs = 1L,
        slots = listOf(slot) + extraSlots,
        activeSlotIndex = 0,
        augmentation = displayOverride?.let { TelephonyAugmentation(displayOverride = it) },
    )

    @Test
    fun `registered lte with nr override is labelled nsa`() {
        val state = SessionTimelineMapper.servingCellState(
            snapshot(Slot(isDataSlot = 1, datanet = "LTE", cell = lteCell, servingState = ServingState.REGISTERED), "NR_NSA"),
        )!!
        assertEquals("LTE+NR NSA", state.rat)
        assertEquals(SessionTimelineMapper.CellId("LTE", 1001L, 12, 1850), state.cell)
        assertEquals("LTE PCI 12 EARFCN 1850", state.cellLabel)
    }

    @Test
    fun `rat labels`() {
        assertEquals("NR SA", SessionTimelineMapper.ratLabel("NR", null))
        assertEquals("LTE", SessionTimelineMapper.ratLabel("LTE", "LTE_CA"))
        assertEquals("HSPA+", SessionTimelineMapper.ratLabel("HSPA+", null))
        assertNull(SessionTimelineMapper.ratLabel(null, "NR_NSA"))
        assertNull(SessionTimelineMapper.ratLabel("UNKNOWN", null))
    }

    @Test
    fun `data slot wins over the first slot`() {
        val voice = Slot(isDataSlot = 0, datanet = "LTE", cell = lteCell, servingState = ServingState.REGISTERED)
        val data = Slot(
            isDataSlot = 1,
            datanet = "NR",
            cell = Cell(type = "NR", nci = 77L, nrPci = 500, nrarfcn = 627264),
            servingState = ServingState.REGISTERED,
        )
        val state = SessionTimelineMapper.servingCellState(snapshot(voice, null, data))!!
        assertEquals("NR SA", state.rat)
        assertEquals("NR PCI 500 ARFCN 627264", state.cellLabel)
    }

    @Test
    fun `out of service maps to a rat label, unknown maps to null`() {
        val searching = SessionTimelineMapper.servingCellState(
            snapshot(Slot(isDataSlot = 1, servingState = ServingState.SEARCHING)),
        )!!
        assertEquals(SessionTimelineMapper.RAT_NO_SERVICE, searching.rat)
        assertNull(searching.cell)
        assertNull(SessionTimelineMapper.servingCellState(snapshot(Slot(servingState = ServingState.UNKNOWN))))
        assertNull(SessionTimelineMapper.servingCellState(CellularSnapshot()))
    }

    @Test
    fun `partial identities only differ on fields both sides know`() {
        val a = SessionTimelineMapper.CellId("LTE", null, 12, 1850)
        val b = SessionTimelineMapper.CellId("LTE", 1001L, 12, 1850)
        val c = SessionTimelineMapper.CellId("LTE", 1001L, 13, 1850)
        val d = SessionTimelineMapper.CellId("NR", 1001L, 12, 1850)
        assertTrue(SessionTimelineMapper.isSameCell(a, b))
        assertFalse(SessionTimelineMapper.isSameCell(b, c))
        assertFalse(SessionTimelineMapper.isSameCell(b, d))
        assertNull(SessionTimelineMapper.cellId(Cell(type = "LTE")))
        assertNull(SessionTimelineMapper.cellId(Cell(pci = 1)))
    }

    // ---- Tracker -------------------------------------------------------------

    private fun state(rat: String?, pci: Int?) = SessionTimelineMapper.ServingCellState(
        rat = rat,
        cell = pci?.let { SessionTimelineMapper.CellId("LTE", null, it, 1850) },
        cellLabel = pci?.let { "LTE PCI $it" }.orEmpty(),
    )

    @Test
    fun `tracker primes silently then reports rat and cell changes`() {
        val t = CellularTimelineTracker()
        assertTrue(t.onState(1, state("LTE", 1)).isEmpty())
        assertTrue(t.onState(2, state("LTE", 1)).isEmpty())
        assertTrue(t.onState(3, null).isEmpty())

        val handover = t.onState(4, state("LTE", 2)).single()
        assertEquals(SessionEventCategory.CELL_CHANGE, handover.category)
        assertEquals("LTE PCI 1 → LTE PCI 2", handover.label)
        assertEquals("pci=2 arfcn=1850", handover.detail)
        assertEquals(4L, handover.timestamp)

        val both = t.onState(5, state("LTE+NR NSA", 3))
        assertEquals(
            listOf(SessionEventCategory.RAT_CHANGE, SessionEventCategory.CELL_CHANGE),
            both.map { it.category },
        )
        assertEquals("LTE → LTE+NR NSA", both[0].label)
    }

    @Test
    fun `outage on the same cell is a rat change but not a cell change`() {
        val t = CellularTimelineTracker()
        t.onState(1, state("LTE", 1))
        val lost = t.onState(2, state(SessionTimelineMapper.RAT_NO_SERVICE, null)).single()
        assertEquals("LTE → No service", lost.label)
        val back = t.onState(3, state("LTE", 1)).single()
        assertEquals(SessionEventCategory.RAT_CHANGE, back.category)
        assertEquals("No service → LTE", back.label)
    }

    // ---- Thermal / charger / refresh rate ------------------------------------

    @Test
    fun `thermal transitions`() {
        assertNull(SessionTimelineMapper.thermalChange(1, null, 2))
        assertNull(SessionTimelineMapper.thermalChange(1, 2, 2))
        assertNull(SessionTimelineMapper.thermalChange(1, 2, null))
        val ev = SessionTimelineMapper.thermalChange(9, 1, 3)!!
        assertEquals(SessionEventCategory.THERMAL, ev.category)
        assertEquals("LIGHT → SEVERE", ev.label)
        assertEquals(9L, ev.timestamp)
    }

    @Test
    fun `charger transitions`() {
        assertNull(SessionTimelineMapper.chargerChange(1, null, 2))
        assertNull(SessionTimelineMapper.chargerChange(1, 0, 0))
        val plugged = SessionTimelineMapper.chargerChange(1, 0, 2)!!
        assertEquals(SessionTimelineMapper.KIND_CHARGER_CONNECTED, plugged.kind)
        assertEquals("Charger plugged (USB)", plugged.label)
        val unplugged = SessionTimelineMapper.chargerChange(2, 2, 0)!!
        assertEquals(SessionTimelineMapper.KIND_CHARGER_DISCONNECTED, unplugged.kind)
        val switched = SessionTimelineMapper.chargerChange(3, 1, 4)!!
        assertEquals("Charger plugged (Wireless)", switched.label)
        assertEquals("Charger plugged", SessionTimelineMapper.chargerChange(4, 0, 64)!!.label)
    }

    @Test
    fun `refresh rate transitions`() {
        assertNull(SessionTimelineMapper.refreshRateChange(1, null, 120))
        assertNull(SessionTimelineMapper.refreshRateChange(1, 120, 120))
        assertNull(SessionTimelineMapper.refreshRateChange(1, 0, 120))
        assertNull(SessionTimelineMapper.refreshRateChange(1, 120, 0))
        assertEquals("120 Hz → 60 Hz", SessionTimelineMapper.refreshRateChange(1, 120, 60)!!.label)
    }

    @Test
    fun `refresh rate debouncer primes on the first rate`() {
        val d = RefreshRateDebouncer(minHoldMs = 2_000)
        d.onSample(0, 120)
        assertNull(d.onSettled(10_000))
    }

    @Test
    fun `refresh rate that held is recorded at the time it first appeared`() {
        val d = RefreshRateDebouncer(minHoldMs = 2_000)
        d.onSample(0, 120)
        d.onSample(1_000, 60)
        assertNull(d.onSettled(2_500))
        val ev = d.onSettled(3_000)!!
        assertEquals(1_000L, ev.timestamp)
        assertEquals("120 Hz → 60 Hz", ev.label)
        // Committed: settling again emits nothing.
        assertNull(d.onSettled(10_000))
    }

    @Test
    fun `vrr bouncing between rates produces no markers`() {
        val d = RefreshRateDebouncer(minHoldMs = 2_000)
        d.onSample(0, 120)
        d.onSample(1_000, 60)
        d.onSample(2_000, 120)
        assertNull(d.onSettled(5_000))
        d.onSample(6_000, 60)
        d.onSample(7_000, 90)
        // 90 replaced 60 as the pending rate; its hold starts at 7 s.
        assertNull(d.onSettled(8_500))
        val ev = d.onSettled(9_000)!!
        assertEquals(7_000L, ev.timestamp)
        assertEquals("120 Hz → 90 Hz", ev.label)
    }

    @Test
    fun `invalid refresh rate samples are ignored`() {
        val d = RefreshRateDebouncer(minHoldMs = 2_000)
        d.onSample(0, 0)
        d.onSample(1_000, 120)
        d.onSample(2_000, 0)
        assertNull(d.onSettled(10_000))
    }

    // ---- Axis ----------------------------------------------------------------

    @Test
    fun `chart x interpolates between frame records`() {
        val ts = listOf(1_000L, 2_000L, 3_000L, 5_000L)
        assertEquals(0.0, SessionTimelineAxis.toChartX(ts, 1_000L)!!, 1e-9)
        assertEquals(1.0, SessionTimelineAxis.toChartX(ts, 2_000L)!!, 1e-9)
        assertEquals(1.5, SessionTimelineAxis.toChartX(ts, 2_500L)!!, 1e-9)
        assertEquals(2.25, SessionTimelineAxis.toChartX(ts, 3_500L)!!, 1e-9)
        assertEquals(3.0, SessionTimelineAxis.toChartX(ts, 5_000L)!!, 1e-9)
    }

    @Test
    fun `chart x snaps near edges and rejects far outliers`() {
        val ts = listOf(10_000L, 11_000L)
        assertEquals(0.0, SessionTimelineAxis.toChartX(ts, 8_000L)!!, 1e-9)
        assertEquals(1.0, SessionTimelineAxis.toChartX(ts, 13_000L)!!, 1e-9)
        assertNull(SessionTimelineAxis.toChartX(ts, 6_999L))
        assertNull(SessionTimelineAxis.toChartX(ts, 14_001L))
        assertNull(SessionTimelineAxis.toChartX(emptyList(), 10_000L))
        assertEquals(0.0, SessionTimelineAxis.toChartX(listOf(10_000L), 10_500L)!!, 1e-9)
    }

    @Test
    fun `chart x tolerates duplicate timestamps`() {
        val ts = listOf(1_000L, 2_000L, 2_000L, 3_000L)
        val x = SessionTimelineAxis.toChartX(ts, 2_000L)!!
        assertTrue(x in 1.0..2.0)
        assertNotNull(SessionTimelineAxis.toChartX(ts, 2_500L))
    }

    // ---- CSV -----------------------------------------------------------------

    @Test
    fun `csv section is appended with escaped fields`() {
        val events = listOf(
            SessionTimelineEvent(2_500L, SessionEventCategory.RAT_CHANGE, "rat_change", "LTE → NR SA"),
            SessionTimelineEvent(4_000L, SessionEventCategory.CELLULAR, "lte_attach_reject", "reject, \"cause\" 15", "rat=lte"),
        )
        val out = StringBuilder()
        SessionTimelineCsv.appendSection(out, events, sessionStartMs = 1_000L)
        val lines = out.toString().split('\n')
        assertEquals("", lines[0])
        assertEquals(SessionTimelineCsv.SECTION_TITLE, lines[1])
        assertEquals(SessionTimelineCsv.HEADER, lines[2])
        assertEquals("2500,1.5,RAT_CHANGE,rat_change,LTE → NR SA,", lines[3])
        assertEquals("4000,3.0,CELLULAR,lte_attach_reject,\"reject, \"\"cause\"\" 15\",rat=lte", lines[4])
    }

    @Test
    fun `csv section is omitted without events`() {
        val out = StringBuilder()
        SessionTimelineCsv.appendSection(out, emptyList(), 0L)
        assertEquals("", out.toString())
    }

    @Test
    fun `category storage round-trips and unknown names fall back`() {
        SessionEventCategory.entries.forEach {
            assertEquals(it, SessionEventCategory.fromStorage(it.storageName))
        }
        assertEquals(SessionEventCategory.CELLULAR, SessionEventCategory.fromStorage("FUTURE_THING"))
    }
}
