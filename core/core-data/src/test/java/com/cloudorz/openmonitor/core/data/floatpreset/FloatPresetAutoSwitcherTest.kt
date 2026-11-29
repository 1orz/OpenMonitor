package com.cloudorz.openmonitor.core.data.floatpreset

import com.cloudorz.openmonitor.core.data.floatpreset.FloatPresetAutoSwitcher.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FloatPresetAutoSwitcherTest {

    private val mappings = mapOf(
        "com.game" to FloatPresets.ID_GAMING,
        "com.bench" to FloatPresets.ID_BENCHMARK,
        "com.other.game" to FloatPresets.ID_GAMING,
        "com.stale" to "user_deleted",
    )
    private val ids = FloatPresets.BUILT_INS.map { it.id }.toSet()

    private fun switcher() = FloatPresetAutoSwitcher(
        debounceMs = 2_000,
        ignoredPackages = setOf("com.android.systemui", "com.self"),
    )

    private fun FloatPresetAutoSwitcher.sample(pkg: String?, t: Long) =
        onForegroundSample(pkg, t, mappings, ids)

    @Test
    fun `applies mapped preset only after the debounce window`() {
        val s = switcher()
        assertEquals(Action.None, s.sample("com.game", 0))
        assertEquals(Action.None, s.sample("com.game", 1_999))
        assertEquals(Action.Apply(FloatPresets.ID_GAMING, captureBaseline = true), s.sample("com.game", 2_000))
        assertEquals(FloatPresets.ID_GAMING, s.activePresetId)
        // Settled: further samples of the same app are no-ops.
        assertEquals(Action.None, s.sample("com.game", 5_000))
    }

    @Test
    fun `brief hop to another app does not flap`() {
        val s = switcher()
        s.sample("com.game", 0)
        s.sample("com.game", 2_000)
        assertEquals(Action.None, s.sample("com.launcher", 3_000))
        assertEquals(Action.None, s.sample("com.launcher", 4_000))
        // Back before the launcher settled: nothing to do.
        assertEquals(Action.None, s.sample("com.game", 4_500))
        assertEquals(Action.None, s.sample("com.game", 9_000))
        assertEquals(FloatPresets.ID_GAMING, s.activePresetId)
    }

    @Test
    fun `leaving the mapped app reverts once`() {
        val s = switcher()
        s.sample("com.game", 0)
        s.sample("com.game", 2_000)
        s.sample("com.launcher", 3_000)
        assertEquals(Action.Revert, s.sample("com.launcher", 5_000))
        assertNull(s.activePresetId)
        assertEquals(Action.None, s.sample("com.launcher", 8_000))
    }

    @Test
    fun `switching between mapped apps keeps the baseline`() {
        val s = switcher()
        s.sample("com.game", 0)
        s.sample("com.game", 2_000)
        s.sample("com.bench", 3_000)
        assertEquals(Action.Apply(FloatPresets.ID_BENCHMARK, captureBaseline = false), s.sample("com.bench", 5_000))
        s.sample("com.game", 6_000)
        assertEquals(Action.Apply(FloatPresets.ID_GAMING, captureBaseline = false), s.sample("com.game", 8_000))
        // Another app mapped to the already-active preset: nothing to change.
        s.sample("com.other.game", 9_000)
        assertEquals(Action.None, s.sample("com.other.game", 11_000))
        assertEquals(FloatPresets.ID_GAMING, s.activePresetId)
    }

    @Test
    fun `ignored and blank samples neither commit nor reset the candidate`() {
        val s = switcher()
        s.sample("com.game", 0)
        assertEquals(Action.None, s.sample("com.android.systemui", 1_000))
        assertEquals(Action.None, s.sample(null, 1_500))
        assertEquals(Action.None, s.sample("", 1_600))
        assertEquals(Action.Apply(FloatPresets.ID_GAMING, true), s.sample("com.game", 2_000))
        // Opening our own app over the game must not revert.
        assertEquals(Action.None, s.sample("com.self", 3_000))
        assertEquals(Action.None, s.sample("com.self", 9_000))
        assertEquals(FloatPresets.ID_GAMING, s.activePresetId)
    }

    @Test
    fun `mapping to a deleted preset is treated as unmapped`() {
        val s = switcher()
        s.sample("com.stale", 0)
        assertEquals(Action.None, s.sample("com.stale", 2_000))
    }

    @Test
    fun `manual override suppresses the revert`() {
        val s = switcher()
        s.sample("com.game", 0)
        s.sample("com.game", 2_000)
        s.onManualOverride()
        assertNull(s.activePresetId)
        // Same app keeps the user's manual choice.
        assertEquals(Action.None, s.sample("com.game", 4_000))
        s.sample("com.launcher", 5_000)
        assertEquals(Action.None, s.sample("com.launcher", 7_000))
    }

    @Test
    fun `disabling reverts an active switch and restarts cleanly`() {
        val s = switcher()
        assertEquals(Action.None, s.onDisabled())
        s.sample("com.game", 0)
        s.sample("com.game", 2_000)
        assertEquals(Action.Revert, s.onDisabled())
        assertNull(s.activePresetId)
        // Re-enabled while still in the game: the mapping applies again after debounce.
        assertEquals(Action.None, s.sample("com.game", 10_000))
        assertEquals(Action.Apply(FloatPresets.ID_GAMING, true), s.sample("com.game", 12_000))
    }

    @Test
    fun `restored active preset is not re-applied and still reverts`() {
        // Service restarted while the mapped app is in front.
        val s = switcher()
        s.restoreActive(FloatPresets.ID_GAMING)
        s.sample("com.game", 0)
        assertEquals(Action.None, s.sample("com.game", 2_000))
        assertEquals(FloatPresets.ID_GAMING, s.activePresetId)
        s.sample("com.unmapped", 3_000)
        assertEquals(Action.Revert, s.sample("com.unmapped", 5_000))
        assertNull(s.activePresetId)
    }

    @Test
    fun `restored switch to another mapped app does not recapture the baseline`() {
        val s = switcher()
        s.restoreActive(FloatPresets.ID_GAMING)
        s.sample("com.bench", 0)
        assertEquals(Action.Apply(FloatPresets.ID_BENCHMARK, captureBaseline = false), s.sample("com.bench", 2_000))
    }

    @Test
    fun `restoring a blank id leaves the switcher inactive`() {
        val s = switcher()
        s.restoreActive("")
        assertNull(s.activePresetId)
        s.sample("com.game", 0)
        assertEquals(Action.Apply(FloatPresets.ID_GAMING, captureBaseline = true), s.sample("com.game", 2_000))
    }
}
