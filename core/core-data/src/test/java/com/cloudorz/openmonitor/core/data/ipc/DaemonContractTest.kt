package com.cloudorz.openmonitor.core.data.ipc

import com.cloudorz.openmonitor.daemon.DaemonSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App side of the daemon wire contract. The fixtures under
 * `src/test/resources/contract/` are produced and pinned by
 * `daemon-rust/src/ipc/contract_tests.rs`; here they are decoded with the
 * app's own serializers and [DaemonWireJson] made strict, so a field the
 * daemon sends that the app doesn't know (or a renamed / retyped one) fails
 * instead of being silently dropped. Re-encoding with defaults then checks
 * the other direction: every field the app models is actually on the wire.
 */
class DaemonContractTest {

    private val strict = Json(DaemonWireJson) { ignoreUnknownKeys = false }
    private val encoder = Json(strict) { encodeDefaults = true }

    @Test
    fun `full snapshot decodes strictly and round-trips every field`() {
        val frame = fixture("snapshot_full.json")
        assertEquals("snapshot", frame.type())
        val body = frame.withoutType()

        val snap = strict.decodeFromJsonElement(DaemonSnapshot.serializer(), body)
        assertEquals(body, encoder.encodeToJsonElement(DaemonSnapshot.serializer(), snap))

        // Production path: the frame as received, `type` and all.
        val live = DaemonWireJson.decodeFromJsonElement(DaemonSnapshot.serializer(), frame)
        assertEquals(59.94f, live.fpsValue, 0.001f)
        assertEquals(45.2f, live.cpuTempC, 0.001f)
        assertEquals(-1_234_000L, live.batt.currentRaw)
        assertEquals(999, live.focus.userId)
        assertEquals(listOf(1667, 1666, 3333, 1668), live.fps.frameTimesX100)
        assertEquals(-1, live.cpu.load[8])
    }

    @Test
    fun `default snapshot decodes strictly`() {
        val body = fixture("snapshot_default.json").withoutType()
        val snap = strict.decodeFromJsonElement(DaemonSnapshot.serializer(), body)

        val reencoded = encoder.encodeToJsonElement(DaemonSnapshot.serializer(), snap)
        val appOnly = mutableListOf<String>()
        assertWireSubset(body, reencoded, "", appOnly)
        // The daemon omits an empty frame-time list; nothing else may be missing.
        assertEquals(listOf("fps.frame_times_x100"), appOnly)

        assertTrue(snap.cpuTempC.isNaN())
        assertEquals(Long.MIN_VALUE, snap.batt.currentRaw)
        assertTrue(snap.fps.frameTimesX100.isEmpty())
    }

    @Test
    fun `auth frames`() {
        val ok = fixture("auth_ok.json")
        val decoded = roundTripFrame(ok) as DaemonFrame.AuthOk
        assertEquals(DaemonClient.PROTOCOL_VERSION, decoded.version)
        assertEquals(1_700_000_000_000L, decoded.startTimeMs)
        // DaemonClient decodes the concrete type straight off the wire.
        assertEquals(decoded, DaemonWireJson.decodeFromJsonElement(DaemonFrame.AuthOk.serializer(), ok))

        for (name in listOf("auth_fail_rejected.json", "auth_fail_protocol.json")) {
            val fail = fixture(name)
            val frame = roundTripFrame(fail) as DaemonFrame.AuthFail
            assertEquals(frame, DaemonWireJson.decodeFromJsonElement(DaemonFrame.AuthFail.serializer(), fail))
        }
        val rejected = roundTripFrame(fixture("auth_fail_rejected.json")) as DaemonFrame.AuthFail
        assertEquals("rejected", rejected.code)
        val protocol = roundTripFrame(fixture("auth_fail_protocol.json")) as DaemonFrame.AuthFail
        assertEquals("protocol", protocol.code)
    }

    @Test
    fun `pong and error frames`() {
        assertEquals(DaemonFrame.Pong, roundTripFrame(fixture("pong.json")))
        val error = roundTripFrame(fixture("error.json")) as DaemonFrame.Error
        assertEquals(400, error.code)
    }

    /** `response` frames are picked apart by hand in DaemonClient.handleFrame. */
    @Test
    fun `response frames carry the keys handleFrame reads`() {
        val ok = fixture("response_ok.json")
        assertEquals(setOf("type", "id", "ok", "data"), ok.keys)
        assertEquals(17L, ok["id"]?.jsonPrimitive?.content?.toLongOrNull())
        assertEquals("true", ok["ok"]?.jsonPrimitive?.content)
        assertEquals(
            true,
            ok["data"]?.jsonObject?.get("enabled")?.jsonPrimitive?.content?.toBooleanStrictOrNull(),
        )

        val err = fixture("response_err.json")
        assertEquals(setOf("type", "id", "ok", "err"), err.keys)
        assertEquals(18L, err["id"]?.jsonPrimitive?.content?.toLongOrNull())
        assertEquals("false", err["ok"]?.jsonPrimitive?.content)
        assertEquals("pid not found", err["err"]?.jsonPrimitive?.content)
        assertNull(err["data"])
    }

    @Test
    fun `refresh rate state replies`() {
        val locked = roundTrip(fixture("refresh_rate_state_locked.json"))
        assertEquals(120, locked.lockedHz)
        assertEquals(true, locked.ltpo)
        assertEquals(listOf(60, 90, 120), locked.rates)

        val generic = roundTrip(fixture("refresh_rate_state_generic.json"))
        assertNull(generic.lockedHz)
        assertNull(generic.ltpo)
        assertEquals(-1, generic.currentHzX100)
    }

    // -- helpers --------------------------------------------------------------

    private fun fixture(name: String): JsonObject {
        val stream = javaClass.classLoader?.getResourceAsStream("contract/$name")
            ?: error("missing fixture contract/$name")
        return stream.bufferedReader().use { DaemonWireJson.parseToJsonElement(it.readText()) }.jsonObject
    }

    /** Strict polymorphic decode on `type`, then re-encode must reproduce the fixture. */
    private fun roundTripFrame(element: JsonObject): DaemonFrame {
        val frame = strict.decodeFromJsonElement(DaemonFrame.serializer(), element)
        assertEquals(element, encoder.encodeToJsonElement(DaemonFrame.serializer(), frame))
        return frame
    }

    private fun roundTrip(element: JsonObject): RefreshRateState {
        val state = strict.decodeFromJsonElement(RefreshRateState.serializer(), element)
        assertEquals(element, encoder.encodeToJsonElement(RefreshRateState.serializer(), state))
        return state
    }

    private fun JsonObject.type(): String? = this["type"]?.jsonPrimitive?.content

    private fun JsonObject.withoutType(): JsonObject = JsonObject(this - "type")

    /**
     * Every wire value must come back unchanged; keys only the app emits are
     * collected into [appOnly] as dotted paths.
     */
    private fun assertWireSubset(
        wire: JsonElement,
        app: JsonElement,
        path: String,
        appOnly: MutableList<String>,
    ) {
        if (wire is JsonObject && app is JsonObject) {
            for ((key, value) in wire) {
                val child = app[key] ?: error("app dropped wire field ${path + key}")
                assertWireSubset(value, child, "$path$key.", appOnly)
            }
            app.keys.filterNot { it in wire }.forEach { appOnly += path + it }
        } else {
            assertEquals("value at ${path.removeSuffix(".")}", wire, app)
        }
    }
}
