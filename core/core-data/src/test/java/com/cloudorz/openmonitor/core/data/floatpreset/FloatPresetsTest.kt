package com.cloudorz.openmonitor.core.data.floatpreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatPresetsTest {

    private val userPreset = FloatPreset(
        id = "user_1",
        name = "Mine",
        monitors = setOf(FloatPresets.TYPE_FPS, FloatPresets.TYPE_LOAD),
        alphaNormal = 0.5f,
        alphaPinned = 0.4f,
        miniAnchorBottom = true,
        miniYOffsetDp = 24,
        positions = mapOf(FloatPresets.TYPE_FPS to FloatWindowPosition(10, 20)),
    )

    @Test
    fun `built-ins are flagged and pick the expected monitors`() {
        val byId = FloatPresets.BUILT_INS.associateBy { it.id }
        assertTrue(FloatPresets.BUILT_INS.all { it.isBuiltIn })
        assertEquals(setOf(FloatPresets.TYPE_FPS), byId.getValue(FloatPresets.ID_GAMING).monitors)
        assertEquals(
            setOf(FloatPresets.TYPE_LOAD, FloatPresets.TYPE_TEMPERATURE),
            byId.getValue(FloatPresets.ID_BENCHMARK).monitors,
        )
        // Built-ins leave appearance untouched.
        assertNull(byId.getValue(FloatPresets.ID_GAMING).alphaNormal)
        assertFalse(userPreset.isBuiltIn)
    }

    @Test
    fun `user presets round-trip through the codec`() {
        val raw = FloatPresets.encodeUserPresets(listOf(userPreset))
        assertEquals(listOf(userPreset), FloatPresets.decodeUserPresets(raw))
    }

    @Test
    fun `decode tolerates garbage and missing input`() {
        assertTrue(FloatPresets.decodeUserPresets(null).isEmpty())
        assertTrue(FloatPresets.decodeUserPresets("").isEmpty())
        assertTrue(FloatPresets.decodeUserPresets("{not json").isEmpty())
        assertTrue(FloatPresets.decodeMappings("[1,2]").isEmpty())
    }

    @Test
    fun `decode drops impostor built-ins, empty presets and duplicate ids`() {
        val raw = FloatPresets.encodeUserPresets(
            listOf(
                userPreset,
                userPreset.copy(name = "dup"),
                userPreset.copy(id = FloatPresets.ID_GAMING),
                userPreset.copy(id = "user_2", monitors = setOf("NOT_A_MONITOR")),
            ),
        )
        val decoded = FloatPresets.decodeUserPresets(raw)
        assertEquals(listOf(userPreset), decoded)
    }

    @Test
    fun `sanitize clamps values and filters unknown keys`() {
        val s = FloatPresets.sanitize(
            userPreset.copy(
                monitors = setOf(FloatPresets.TYPE_MINI, "BOGUS"),
                alphaNormal = 5f,
                alphaPinned = 0f,
                miniYOffsetDp = 9_999,
                positions = mapOf(
                    FloatPresets.TYPE_MINI to FloatWindowPosition(1, 1),
                    FloatPresets.TYPE_LOAD to FloatWindowPosition(2, 2),
                ),
            ),
        )
        assertEquals(setOf(FloatPresets.TYPE_MINI), s.monitors)
        assertEquals(1f, s.alphaNormal!!, 0f)
        assertEquals(0.2f, s.alphaPinned!!, 0f)
        assertEquals(160, s.miniYOffsetDp)
        // The mini monitor isn't draggable, so it has no stored position.
        assertEquals(setOf(FloatPresets.TYPE_LOAD), s.positions.keys)
    }

    @Test
    fun `mappings round-trip and drop blank entries`() {
        val raw = FloatPresets.encodeMappings(mapOf("com.game" to "user_1", "" to "x", "com.b" to ""))
        assertEquals(mapOf("com.game" to "user_1"), FloatPresets.decodeMappings(raw))
    }

    @Test
    fun `new user ids never collide`() {
        assertEquals("user_5", FloatPresets.newUserPresetId(emptySet(), 5))
        assertEquals("user_7", FloatPresets.newUserPresetId(setOf("user_5", "user_6"), 5))
    }

    @Test
    fun `resolveForPackage ignores mappings to missing presets`() {
        val mappings = mapOf("com.a" to "user_1", "com.b" to "user_gone")
        val ids = setOf("user_1", FloatPresets.ID_GAMING)
        assertEquals("user_1", FloatPresets.resolveForPackage("com.a", mappings, ids))
        assertNull(FloatPresets.resolveForPackage("com.b", mappings, ids))
        assertNull(FloatPresets.resolveForPackage("com.c", mappings, ids))
    }

    @Test
    fun `single preset round-trips without built-in or id filtering`() {
        val baseline = userPreset.copy(id = "_auto_switch_baseline")
        assertEquals(baseline, FloatPresets.decodePreset(FloatPresets.encodePreset(baseline)))
    }

    @Test
    fun `single preset decode tolerates garbage and empty layouts`() {
        assertNull(FloatPresets.decodePreset(null))
        assertNull(FloatPresets.decodePreset("{not json"))
        assertNull(FloatPresets.decodePreset(FloatPresets.encodePreset(userPreset.copy(monitors = setOf("BOGUS")))))
    }
}
