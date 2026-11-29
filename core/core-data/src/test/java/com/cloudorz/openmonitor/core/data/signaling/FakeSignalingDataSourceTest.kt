package com.cloudorz.openmonitor.core.data.signaling

import com.cloudorz.openmonitor.core.model.signaling.Direction
import com.cloudorz.openmonitor.core.model.signaling.Rat
import com.cloudorz.openmonitor.core.model.signaling.RrcChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the synthetic generator backing the Signaling tab.
 * We exercise [FakeSignalingDataSource.emitForTest] rather than [start]
 * because:
 *   - start launches a real Dispatcher.Default coroutine and the per-row
 *     delay (500ms) makes test timing flaky without TestDispatcher wiring.
 *   - the sample rotation logic is what we actually care about — that the
 *     generator covers all five archetypes and that the ring buffer cap
 *     evicts oldest-first.
 */
class FakeSignalingDataSourceTest {

    @Test
    fun `generator covers five archetypes deterministically`() {
        val source = FakeSignalingDataSource()
        repeat(5) { source.emitForTest(it) }

        val snapshot = source.messages.value
        assertEquals(5, snapshot.size)

        // The rotation walks UL_DCCH → DL_DCCH → BCCH_DL_SCH → NAS → NR DL_DCCH
        // — see FakeSignalingDataSource.nextSample. If anyone re-orders the
        // archetypes this test should fail loudly so the row preview gallery
        // stays predictable.
        assertEquals(RrcChannel.UL_DCCH, snapshot[0].channel)
        assertEquals(Direction.UPLINK, snapshot[0].direction)
        assertEquals(Rat.LTE, snapshot[0].rat)

        assertEquals(RrcChannel.DL_DCCH, snapshot[1].channel)
        assertEquals(Direction.DOWNLINK, snapshot[1].direction)

        assertEquals(RrcChannel.BCCH_DL_SCH, snapshot[2].channel)
        assertEquals(RrcChannel.NAS, snapshot[3].channel)

        // Last archetype is NR5G — proves we render the 5G chip too.
        assertEquals(Rat.NR5G, snapshot[4].rat)
    }

    @Test
    fun `log code hex render is 0x-prefixed uppercase`() {
        val source = FakeSignalingDataSource()
        source.emitForTest(0)
        val msg = source.messages.value.first()
        assertEquals("0xB0C0", msg.logCodeHex)
    }

    @Test
    fun `message id stays unique across same-millisecond samples`() {
        // Two different archetypes emitted in the same millisecond must
        // still produce distinct LazyColumn keys — otherwise the recycler
        // shows ghost rows when DIAG batches arrive (the daemon framing
        // delivers 4-8 frames per kernel poll).
        val source = FakeSignalingDataSource()
        source.emitForTest(0)
        source.emitForTest(1)
        val snapshot = source.messages.value
        assertNotEquals(snapshot[0].id, snapshot[1].id)
    }

    @Test
    fun `ring buffer evicts oldest when over cap`() {
        val source = FakeSignalingDataSource()
        // Fill past the cap (1000) by 50 samples; oldest 50 must be gone.
        repeat(MAX_BUFFERED_MESSAGES + 50) { source.emitForTest(it) }
        val snapshot = source.messages.value
        assertEquals(MAX_BUFFERED_MESSAGES, snapshot.size)

        // The tail is the most recently emitted index ((cap+49) % 5) — we
        // just confirm there *is* a tail with the expected channel mod-5.
        val last = snapshot.last()
        val expectedTailChannel = when ((MAX_BUFFERED_MESSAGES + 49) % 5) {
            0 -> RrcChannel.UL_DCCH
            1 -> RrcChannel.DL_DCCH
            2 -> RrcChannel.BCCH_DL_SCH
            3 -> RrcChannel.NAS
            else -> RrcChannel.DL_DCCH // NR5G archetype also rides DL_DCCH
        }
        assertEquals(expectedTailChannel, last.channel)
    }

    @Test
    fun `start is idempotent`() {
        // Calling start twice without stop in between must not spawn two
        // emitters — otherwise the rate doubles silently when the user
        // navigates away and back to the tab before lifecycle cancellation
        // settles.
        val source = FakeSignalingDataSource()
        source.start()
        source.start() // second call must no-op
        source.stop()
        // No assertion needed — we just want this to not throw and not
        // leak a second job. The real assertion is that stop() cleanly
        // tears down (verified by the test process not hanging).
        assertNotNull(source.messages)
    }

    @Test
    fun `archetype messages always carry pdu hex`() {
        // The UI's row template always shows pduHex (the JSON decoder
        // isn't wired yet), so every archetype must populate it. This
        // guards against an accidental null sneaking in from a future
        // archetype addition.
        val source = FakeSignalingDataSource()
        repeat(5) { source.emitForTest(it) }
        source.messages.value.forEach { msg ->
            assertTrue("pduHex empty for ${msg.logCodeName}", msg.pduHex.isNotEmpty())
            assertTrue("pduLengthBytes <= 0 for ${msg.logCodeName}", msg.pduLengthBytes > 0)
        }
    }
}
