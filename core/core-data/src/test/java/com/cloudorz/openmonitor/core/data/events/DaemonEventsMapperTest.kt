package com.cloudorz.openmonitor.core.data.events

import com.cloudorz.openmonitor.core.data.ipc.CellularEventFrame
import com.cloudorz.openmonitor.core.model.events.EventCategory
import com.cloudorz.openmonitor.core.model.events.EventKind
import com.cloudorz.openmonitor.core.model.events.EventOutcome
import com.cloudorz.openmonitor.core.model.events.EventRat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks in the JSON wire shape produced by daemon-rust
 * `DaemonFrame::CellularEvent{event}` so the mapper can't silently drift
 * when either side renames a variant. Each fixture mirrors what
 * `daemon-rust/src/events/event.rs` produces via serde (verified by the
 * `json_kind_round_trip` test on the Rust side).
 */
class DaemonEventsMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun frame(raw: String): CellularEventFrame =
        CellularEventFrame(json.parseToJsonElement(raw) as JsonObject)

    @Test
    fun `lte attach reject maps with failure outcome and cause detail`() {
        val raw = """
            {
              "timestamp_ms": 1700000000000,
              "rat": "lte",
              "category": "nas",
              "outcome": "failure",
              "kind": "lte_attach_reject",
              "summary": "Attach reject (#15 No suitable cells)",
              "details": { "cause": 15 }
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(1700000000000L, ev.timestampMs)
        assertEquals(EventRat.LTE, ev.rat)
        assertEquals(EventCategory.NAS, ev.category)
        assertEquals(EventOutcome.FAILURE, ev.outcome)
        assertEquals(EventKind.LTE_ATTACH_REJECT, ev.kind)
        assertEquals("Attach reject (#15 No suitable cells)", ev.summary)
        assertEquals(15, ev.details["cause"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `5g registration accept maps with success outcome`() {
        val raw = """
            {
              "timestamp_ms": 1700000001000,
              "rat": "nr5g",
              "category": "nas",
              "outcome": "success",
              "kind": "nr5g_registration_accept",
              "summary": "Registration accept",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(EventRat.NR5G, ev.rat)
        assertEquals(EventOutcome.SUCCESS, ev.outcome)
        assertEquals(EventKind.NR5G_REGISTRATION_ACCEPT, ev.kind)
    }

    @Test
    fun `rrc reconfiguration in progress is recognised`() {
        val raw = """
            {
              "timestamp_ms": 0,
              "rat": "nr5g",
              "category": "rrc",
              "outcome": "in_progress",
              "kind": "nr_rrc_reconfiguration",
              "summary": "RRC reconfiguration",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(EventCategory.RRC, ev.category)
        assertEquals(EventOutcome.IN_PROGRESS, ev.outcome)
        assertEquals(EventKind.NR_RRC_RECONFIGURATION, ev.kind)
    }

    @Test
    fun `unknown rat falls back to UNKNOWN`() {
        val raw = """
            {
              "timestamp_ms": 1,
              "rat": "unknown",
              "category": "rrc",
              "outcome": "in_progress",
              "kind": "lte_rrc_paging",
              "summary": "Paging",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(EventRat.UNKNOWN, ev.rat)
    }

    @Test
    fun `other_nas catch-all is preserved`() {
        val raw = """
            {
              "timestamp_ms": 2,
              "rat": "lte",
              "category": "nas",
              "outcome": "in_progress",
              "kind": "other_nas",
              "summary": "Some unhandled EMM message",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(EventKind.OTHER_NAS, ev.kind)
        assertEquals("Some unhandled EMM message", ev.summary)
    }

    @Test
    fun `future kind unknown to the app falls back to OTHER per category`() {
        // App build older than the daemon — a new `EventKind` variant
        // arrives that this client doesn't yet know about. The mapper
        // must not drop the row; it should fall back to OTHER_RRC for
        // rrc category, OTHER_NAS otherwise, so the summary still gets
        // shown.
        val rrcRaw = """
            {
              "timestamp_ms": 3,
              "rat": "lte",
              "category": "rrc",
              "outcome": "in_progress",
              "kind": "lte_rrc_brand_new_message",
              "summary": "Future RRC msg",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(rrcRaw))!!
        assertEquals(EventKind.OTHER_RRC, ev.kind)
        assertEquals("Future RRC msg", ev.summary)

        val nasRaw = """
            {
              "timestamp_ms": 4,
              "rat": "lte",
              "category": "nas",
              "outcome": "in_progress",
              "kind": "lte_brand_new_nas",
              "summary": "Future NAS msg",
              "details": {}
            }
        """.trimIndent()
        val ev2 = mapEvent(frame(nasRaw))!!
        assertEquals(EventKind.OTHER_NAS, ev2.kind)
    }

    @Test
    fun `missing required field returns null`() {
        // Missing `kind`.
        val raw = """
            {
              "timestamp_ms": 5,
              "rat": "lte",
              "category": "nas",
              "outcome": "failure",
              "summary": "incomplete",
              "details": {}
            }
        """.trimIndent()
        assertNull(mapEvent(frame(raw)))
    }

    @Test
    fun `missing details defaults to empty object`() {
        val raw = """
            {
              "timestamp_ms": 6,
              "rat": "lte",
              "category": "nas",
              "outcome": "success",
              "kind": "lte_attach_accept",
              "summary": "ok"
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertNotNull(ev.details)
        assertTrue(ev.details.isEmpty())
    }

    @Test
    fun `fixture source flags event as mock`() {
        val raw = """
            {
              "timestamp_ms": 7,
              "rat": "lte",
              "category": "nas",
              "outcome": "in_progress",
              "kind": "lte_attach_request",
              "summary": "x",
              "details": {},
              "source": "fixture"
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals("fixture", ev.source)
        assertEquals(true, ev.isMock)
    }

    @Test
    fun `qmi source is real not mock`() {
        val raw = """
            {
              "timestamp_ms": 8,
              "rat": "lte",
              "category": "cell",
              "outcome": "failure",
              "kind": "real_signal_drop",
              "summary": "drop",
              "details": {},
              "source": "qmi"
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals("qmi", ev.source)
        assertEquals(false, ev.isMock)
    }

    @Test
    fun `missing source field leaves model source null and treats as real`() {
        // Older daemon builds (pre-source) omit the field. Mapper must
        // not crash; row defaults to real (no "M" badge).
        val raw = """
            {
              "timestamp_ms": 9,
              "rat": "lte",
              "category": "nas",
              "outcome": "in_progress",
              "kind": "lte_attach_request",
              "summary": "x",
              "details": {}
            }
        """.trimIndent()
        val ev = mapEvent(frame(raw))!!
        assertEquals(null, ev.source)
        assertEquals(false, ev.isMock)
    }
}
