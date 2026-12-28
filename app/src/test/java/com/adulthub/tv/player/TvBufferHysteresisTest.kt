package com.adulthub.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reserve the app plays with is the committed one, not the last sample.
 *
 * Every case here runs on a clock the test moves by hand: the dead band, the confirmation and
 * the retire dwell are time rules, and a test that waited for them in real time would be a test
 * that fails on a loaded machine.
 */
class TvBufferHysteresisTest {

    private var now = 0L

    private fun hysteresis(
        enabled: Boolean = true,
        retireDwellMs: Long = 15_000L,
        maxKeys: Int = 4
    ) = TvBufferHysteresis(
        clock = { now },
        enabled = enabled,
        retireDwellMs = retireDwellMs,
        maxKeys = maxKeys
    )

    private fun at(millis: Long) {
        now = millis
    }

    @Test
    fun `the first sample becomes the commitment`() {
        val state = hysteresis()

        val commitment = state.commit("movie", 20.0, reason = "throughput")

        assertEquals(TvReserveOutcome.PRIMED, commitment.outcome)
        assertEquals(20.0, commitment.targetSeconds, 1e-9)
        assertEquals(20.0, state.peek("movie")!!, 1e-9)
        assertEquals(0, commitment.transitions)
    }

    @Test
    fun `a deepen inside the dead band is noise and past it is taken at once`() {
        val state = hysteresis()
        state.commit("movie", 20.0, reason = "throughput")

        at(1_000L)
        val inside = state.commit("movie", 21.5, reason = "throughput")
        at(2_000L)
        val outside = state.commit("movie", 22.5, reason = "throughput")

        // The band is max(2 s, 10 %), so 1.5 s is nothing and 2.5 s is a new target.
        assertEquals(TvReserveOutcome.HELD, inside.outcome)
        assertEquals(20.0, inside.targetSeconds, 1e-9)
        assertEquals(TvReserveOutcome.MOVED, outside.outcome)
        assertEquals(22.5, outside.targetSeconds, 1e-9)
    }

    @Test
    fun `a retire needs the same target twice and the dwell`() {
        val state = hysteresis()
        state.commit("movie", 45.0, reason = "throughput")

        at(1_000L)
        val first = state.commit("movie", 30.0, reason = "throughput")
        at(2_000L)
        val confirmedTooEarly = state.commit("movie", 30.0, reason = "throughput")
        at(16_000L)
        val afterDwell = state.commit("movie", 30.0, reason = "throughput")

        assertEquals(TvReserveOutcome.HELD, first.outcome)
        assertEquals(TvReserveOutcome.HELD, confirmedTooEarly.outcome)
        assertEquals(45.0, confirmedTooEarly.targetSeconds, 1e-9)
        assertEquals(TvReserveOutcome.MOVED, afterDwell.outcome)
        assertEquals(30.0, afterDwell.targetSeconds, 1e-9)
        assertEquals(1, afterDwell.transitions)
    }

    @Test
    fun `a different shallower target restarts the confirmation`() {
        val state = hysteresis()
        state.commit("movie", 45.0, reason = "throughput")

        at(20_000L)
        val first = state.commit("movie", 30.0, reason = "throughput")
        at(21_000L)
        val wobble = state.commit("movie", 28.0, reason = "throughput")
        at(22_000L)
        val confirmed = state.commit("movie", 28.0, reason = "throughput")

        assertEquals(TvReserveOutcome.HELD, first.outcome)
        assertEquals(TvReserveOutcome.HELD, wobble.outcome)
        assertEquals(TvReserveOutcome.MOVED, confirmed.outcome)
        assertEquals(28.0, confirmed.targetSeconds, 1e-9)
    }

    @Test
    fun `memory pressure retires without waiting for the dwell`() {
        val state = hysteresis()
        state.commit("movie", 45.0, reason = "throughput")

        at(1_000L)
        val forced = state.commit("movie", 12.0, reason = "memory_pressure", forced = true)

        assertEquals(TvReserveOutcome.MOVED, forced.outcome)
        assertEquals(12.0, forced.targetSeconds, 1e-9)
    }

    @Test
    fun `a ceiling is applied to the sample before it is filtered`() {
        val state = hysteresis()

        at(0L)
        val first = state.commit("movie", 45.0, reason = "throughput", ceilingSeconds = 25.165824)
        at(1_000L)
        val again = state.commit("movie", 45.0, reason = "throughput", ceilingSeconds = 25.165824)

        // The bound is rounded down to the budget, never up to the next tenth of a second.
        assertEquals(TvReserveOutcome.PRIMED, first.outcome)
        assertEquals(25.165824, first.targetSeconds, 1e-9)
        assertEquals(TvReserveOutcome.HELD, again.outcome)
        assertEquals(25.165824, state.peek("movie")!!, 1e-9)
    }

    @Test
    fun `a ceiling that bites moves at once instead of dwelling on the old depth`() {
        val state = hysteresis()
        state.commit("movie", 45.0, reason = "throughput")

        at(1_000L)
        val shrunk = state.commit("movie", 60.0, reason = "throughput", ceilingSeconds = 20.0)

        // The sample asks for more than the bound can hold, so the bound decides, and the
        // direction it decides is a shrink the dwell would otherwise have refused.
        assertEquals(TvReserveOutcome.MOVED, shrunk.outcome)
        assertEquals(20.0, shrunk.targetSeconds, 1e-9)
    }

    @Test
    fun `a tenth of a second is the finest resolution the reserve moves at`() {
        val state = hysteresis()
        state.commit("movie", 20.0, reason = "throughput")

        at(1_000L)
        val sample = state.commit("movie", 20.06, reason = "throughput")

        assertEquals(TvReserveOutcome.HELD, sample.outcome)
        assertEquals(0, sample.transitions)
        assertEquals(1, state.holds)
    }

    @Test
    fun `switching the policy off replays every sample`() {
        val state = hysteresis(enabled = false)
        state.commit("movie", 20.0, reason = "throughput")

        at(100L)
        val deepened = state.commit("movie", 45.0, reason = "throughput")
        at(200L)
        val shrunk = state.commit("movie", 10.0, reason = "throughput")

        assertEquals(TvReserveOutcome.MOVED, deepened.outcome)
        assertEquals(45.0, deepened.targetSeconds, 1e-9)
        assertEquals(TvReserveOutcome.MOVED, shrunk.outcome)
        assertEquals(10.0, shrunk.targetSeconds, 1e-9)
        assertEquals(0, state.holds)
    }

    @Test
    fun `a target that is not a positive duration retires the commitment`() {
        val state = hysteresis()
        state.commit("movie", 20.0, reason = "throughput")

        val disabled = state.commit("movie", 0.0, reason = "idle")

        assertEquals(TvReserveOutcome.DISABLED, disabled.outcome)
        assertNull(state.peek("movie"))
    }

    @Test
    fun `the committed reserve is readable without moving it`() {
        val state = hysteresis()
        state.commit("movie", 30.0, reason = "throughput")

        at(60_000L)
        val peeked = state.peekCommitment("movie")
        assertEquals(30.0, peeked!!.targetSeconds, 1e-9)
        assertNull(state.peekCommitment("other"))

        at(61_000L)
        val held = state.commit("movie", 10.0, reason = "throughput")
        assertFalse(held.applied)
        assertTrue(held.held)
        assertEquals("throughput+held", held.telemetryReason)
        assertEquals(30.0, state.peek("movie")!!, 1e-9)
    }

    @Test
    fun `the key set stays bounded across films`() {
        val state = hysteresis(maxKeys = 2)
        state.commit("a", 20.0)
        state.commit("b", 30.0)

        state.commit("c", 40.0)

        assertNull(state.peek("a"))
        assertNotNull(state.peek("b"))
        assertEquals(40.0, state.peek("c")!!, 1e-9)
    }

    @Test
    fun `forgetting and clearing drop the transitions of the old film`() {
        val state = hysteresis()
        state.commit("movie", 20.0)
        at(20_000L)
        state.commit("movie", 30.0, reason = "throughput")
        state.commit("movie", 40.0, reason = "throughput")
        assertEquals(2, state.transitions)

        state.forget("movie")
        assertNull(state.peek("movie"))
        assertEquals(0, state.transitions)

        at(21_000L)
        state.commit("movie", 40.0)
        state.clear()
        assertNull(state.peek("movie"))
    }

    @Test
    fun `a new film starts from its own sample instead of the previous dwell`() {
        val state = hysteresis()
        state.commit("first", 45.0, reason = "throughput")
        at(1_000L)
        state.commit("first", 12.0, reason = "throughput")

        at(2_000L)
        val other = state.commit("second", 12.0, reason = "throughput")

        // The held reserve of the film that ended must not decide the one that starts.
        assertEquals(TvReserveOutcome.PRIMED, other.outcome)
        assertEquals(12.0, other.targetSeconds, 1e-9)
        assertEquals(45.0, state.peek("first")!!, 1e-9)
    }
}
