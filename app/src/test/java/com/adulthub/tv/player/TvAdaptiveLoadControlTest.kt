package com.adulthub.tv.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.upstream.Allocator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Whether a reserve that arrives mid-film can still reach the player that is running.
 *
 * `DefaultLoadControl` is built with its four durations and has no setter, so the only actuator left
 * is the answer to `shouldContinueLoading`. These cases assert that the wrapper using it is
 * additive: it can keep the loader working where the built profile would have stopped, and it can
 * never delay a first frame, shallow a working reserve, or ask for material deeper than the player
 * was built to hold. The two link shapes it exists for are both here — a slow line that needs more
 * air, and a variable one whose advice moves every minute.
 *
 * The built control is a mock rather than a real `DefaultLoadControl` because the property under
 * test is *whose answer* the player acts on; a real control would hide that behind its own
 * thresholds, and would need a prepared player to answer at all.
 */
@UnstableApi
class TvAdaptiveLoadControlTest {

    private val delegate = mockk<DefaultLoadControl>(relaxed = true)
    private val allocator = mockk<Allocator>()
    private val timeline = mockk<Timeline>()
    private val mediaPeriodId = mockk<MediaPeriodId>()

    private companion object {
        const val EIGHT_MBPS = 8_000_000L
        const val MEBIBYTE = 1_048_576L

        /** The viewer's own profile: 15 s of air inside a 50 s burst. */
        val STANDARD_WINDOW = TvBufferWindow(
            minBufferMs = 15_000,
            maxBufferMs = 50_000,
            playbackStartMs = 1_000,
            rebufferMs = 3_000,
            backBufferMs = 30_000,
            origin = TvBufferWindowOrigin.MANUAL,
            reserveSeconds = 15.0,
            profileId = "standard"
        )
    }

    @Before
    fun setUp() {
        every { delegate.getAllocator(any()) } returns allocator
        every { allocator.totalBytesAllocated } returns (20 * MEBIBYTE).toInt()
        stubBuilt(continues = false)
    }

    private fun stubBuilt(continues: Boolean) {
        every { delegate.shouldContinueLoading(any()) } returns continues
        every { delegate.shouldStartPlayback(any()) } returns continues
    }

    /** Advice for the same film: 30 s of air inside a 45 s burst, priced at 8 Mbps. */
    private fun advice(
        minBufferMs: Int = 30_000,
        maxBufferMs: Int = 45_000,
        liveAllowed: Boolean = true
    ) = STANDARD_WINDOW.copy(
        minBufferMs = minBufferMs,
        maxBufferMs = maxBufferMs,
        origin = TvBufferWindowOrigin.ADVICE,
        reserveSeconds = minBufferMs / 1000.0,
        profileId = "large",
        liveReserveAllowed = liveAllowed
    )

    private fun control(
        liveWindow: () -> TvBufferWindow?,
        bitrateBps: Long? = EIGHT_MBPS,
        liveEpoch: () -> Long = { 0L },
        clock: () -> Long = { 0L },
        pollIntervalMs: Long = 1_000L,
        onReserveRevised: (TvBufferWindow) -> Unit = {}
    ) = TvAdaptiveLoadControl(
        delegate = delegate,
        built = STANDARD_WINDOW,
        liveWindow = liveWindow,
        bitrateBps = { bitrateBps },
        liveEpoch = liveEpoch,
        clock = clock,
        pollIntervalMs = pollIntervalMs,
        onReserveRevised = onReserveRevised
    )

    /** The same control, priced at a rate that moves between reads. */
    private fun controlAt(
        liveWindow: () -> TvBufferWindow?,
        bitrateBps: () -> Long?,
        clock: () -> Long = { 0L },
        pollIntervalMs: Long = 0L
    ) = TvAdaptiveLoadControl(
        delegate = delegate,
        built = STANDARD_WINDOW,
        liveWindow = liveWindow,
        bitrateBps = bitrateBps,
        clock = clock,
        pollIntervalMs = pollIntervalMs
    )

    private fun parameters(bufferedMs: Long, speed: Float = 1f) = parametersUs(bufferedMs * 1_000L, speed)

    /**
     * The same parameters with the buffer in micros, for a value no millisecond form can hold. The
     * tail is positional `playbackPositionUs, bufferedDurationUs, playbackSpeed, playWhenReady,
     * rebuffering, targetLiveOffsetUs, lastRebufferRealtimeMs`: the parameters are Java's, so Kotlin
     * cannot name them here and ktlint will not carry the names inline either.
     */
    private fun parametersUs(bufferedUs: Long, speed: Float = 1f) = LoadControl.Parameters(
        PlayerId("test"),
        timeline,
        mediaPeriodId,
        0L,
        bufferedUs,
        speed,
        true,
        false,
        C.TIME_UNSET,
        C.TIME_UNSET
    )

    @Test
    fun `a slow link keeps the loader working up to the deeper reserve`() {
        val control = control(liveWindow = { advice() })

        // The built profile is satisfied at 20 s and stops; the film the server measured needs 30.
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
        assertFalse(control.shouldContinueLoading(parameters(31_000)))
    }

    @Test
    fun `a shallower advice never leaves the player running short`() {
        stubBuilt(continues = true)
        val control = control(liveWindow = { advice(minBufferMs = 8_000) })

        // The built control wants to keep loading, and an advice that asks for less is a decision for
        // the next player: overruling this one would trade a stall for bytes nobody asked for.
        assertTrue(control.shouldContinueLoading(parameters(30_000)))
    }

    @Test
    fun `a reserve the source did not allow to move leaves the player alone`() {
        val control = control(liveWindow = { advice(liveAllowed = false) })

        assertFalse(control.shouldContinueLoading(parameters(20_000)))
        verify(exactly = 1) { delegate.shouldContinueLoading(any()) }
    }

    @Test
    fun `an unpriced reserve is not spent on a running player`() {
        val control = control(liveWindow = { advice() }, bitrateBps = null)

        // Without a rate the reserve has no byte cost, and a cost the client cannot compute is not a
        // budget it may exceed on a box whose heap is already spoken for.
        assertFalse(control.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `a live watermark never asks deeper than the player was built to hold`() {
        val control = control(liveWindow = { advice(minBufferMs = 80_000, maxBufferMs = 120_000) })

        // Cut to the built 50 s burst: the loader tops up to that and no further, because how much
        // material the player can serve was decided when it was built.
        assertTrue(control.shouldContinueLoading(parameters(40_000)))
        assertFalse(control.shouldContinueLoading(parameters(60_000)))
    }

    @Test
    fun `bytes the heap already holds stop the top-up`() {
        every { allocator.totalBytesAllocated } returns (46 * MEBIBYTE).toInt()
        val control = control(liveWindow = { advice() })

        // 45 s at 8 Mbps is the burst this reserve is priced at; past it the answer is the built one.
        assertFalse(control.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `a lying bitrate cannot reopen the heap guard through overflow`() {
        // The live path prices the burst at a server rate guarded only by `> 0`. 2^51 bps is beyond
        // any stream, but its 45 s burst overflows the byte cost into a positive ~1.1 PB that would
        // read as affordable; priced honestly (null) the same reserve is unaffordable and the loader
        // must stand down rather than fill toward an allocation the heap cannot serve.
        val honest = control(liveWindow = { advice() })
        assertTrue(honest.shouldContinueLoading(parameters(20_000)))

        val lying = control(liveWindow = { advice() }, bitrateBps = 1L shl 51)
        assertFalse(lying.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `at double speed the watermark is the playout time it must cover`() {
        val control = control(liveWindow = { advice() })

        // 30 s of media at 2x is 15 s of real air, which is all the built profile promised, so the
        // loader has to keep working until the doubled watermark is held.
        assertTrue(control.shouldContinueLoading(parameters(25_000, speed = 2f)))
        assertFalse(control.shouldContinueLoading(parameters(61_000, speed = 2f)))
    }

    @Test
    fun `a box with no advice gets the built control verbatim`() {
        val control = control(liveWindow = { null })

        stubBuilt(continues = false)
        assertFalse(control.shouldContinueLoading(parameters(5_000)))
        stubBuilt(continues = true)
        assertTrue(control.shouldContinueLoading(parameters(5_000)))
    }

    @Test
    fun `the live clause can only add loading`() {
        stubBuilt(continues = true)
        val control = control(liveWindow = { advice() })

        for (bufferedMs in listOf(0L, 10_000L, 20_000L, 40_000L, 90_000L)) {
            assertTrue("$bufferedMs", control.shouldContinueLoading(parameters(bufferedMs)))
        }
    }

    @Test
    fun `a link that flaps never drops the reserve below the profile the viewer chose`() {
        val samples = listOf(
            advice(minBufferMs = 30_000),
            advice(minBufferMs = 18_000),
            advice(minBufferMs = 32_000),
            advice(minBufferMs = 12_000),
            advice(minBufferMs = 30_000)
        )
        var index = 0
        val control = control(
            liveWindow = { samples[index++ % samples.size] },
            pollIntervalMs = 0L
        )

        // Each sample is judged on its own: the shallower ones fall back to the built answer, the
        // deeper ones still deepen, and nothing in between runs below the viewer's 15 s of air.
        val decisions = samples.map { control.shouldContinueLoading(parameters(20_000)) }
        assertEquals(listOf(true, false, true, false, true), decisions)
    }

    @Test
    fun `the reserve is re-read on a poll and not on every loader tick`() {
        var reads = 0
        var now = 0L
        val control = control(
            liveWindow = {
                reads += 1
                advice()
            },
            clock = { now }
        )

        // The loader asks many times a second, and each ask reads the heap: a poll is what keeps this
        // feature from costing frames.
        repeat(5) { assertTrue(control.shouldContinueLoading(parameters(20_000))) }
        assertEquals(1, reads)

        now = 1_000L
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
        assertEquals(2, reads)
    }

    @Test
    fun `a revision is reported once and a shallow answer never`() {
        val revised = mutableListOf<String>()
        val report = { window: TvBufferWindow -> revised += window.telemetryId }
        val control = control(liveWindow = { advice() }, onReserveRevised = report)

        repeat(3) { control.shouldContinueLoading(parameters(20_000)) }
        assertEquals(listOf("adv:large"), revised)

        val shallow = control(liveWindow = { advice(minBufferMs = 8_000) }, onReserveRevised = report)
        repeat(3) { shallow.shouldContinueLoading(parameters(20_000)) }
        assertEquals("a reserve the player was not told to hold is not a revision", listOf("adv:large"), revised)
    }

    @Test
    fun `a source that throws cannot stop the loader`() {
        val control = control(liveWindow = { error("no heap reading") })

        stubBuilt(continues = true)
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
        stubBuilt(continues = false)
        assertFalse(control.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `a player that has not prepared yet still loads as built`() {
        every { delegate.getAllocator(any()) } throws IllegalStateException("not prepared")
        val control = control(liveWindow = { advice() })

        stubBuilt(continues = true)
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `every other decision stays with the built control`() {
        val playerId = PlayerId("test")
        val parameters = parameters(20_000)
        stubBuilt(continues = true)
        every { delegate.shouldContinuePreloading(any(), any(), any(), any()) } returns true
        every { delegate.getBackBufferDurationUs(playerId) } returns 30_000L
        every { delegate.retainBackBufferFromKeyframe(playerId) } returns true
        val control = control(liveWindow = { advice() })

        // The first frame is not something advice may delay, and preloading is not something it may
        // widen: this player buffers one film, the one the viewer is watching.
        assertTrue(control.shouldStartPlayback(parameters))
        assertTrue(control.shouldContinuePreloading(playerId, timeline, mediaPeriodId, 5_000L))
        assertEquals(30_000L, control.getBackBufferDurationUs(playerId))
        assertTrue(control.retainBackBufferFromKeyframe(playerId))
        assertEquals(allocator, control.getAllocator(playerId))

        control.onPrepared(playerId)
        control.onStopped(playerId)
        control.onReleased(playerId)
        control.onTracksSelected(parameters, mockk(), emptyArray())
        verify(exactly = 1) { delegate.onPrepared(playerId) }
        verify(exactly = 1) { delegate.onStopped(playerId) }
        verify(exactly = 1) { delegate.onReleased(playerId) }
        verify(exactly = 1) { delegate.onTracksSelected(parameters, any(), any()) }
    }

    @Test
    fun `a seek or a restart retires the reserve that was read before it`() {
        var epoch = 0L
        var now = 0L
        var reads = 0
        val control = control(
            liveWindow = {
                reads += 1
                advice()
            },
            liveEpoch = { epoch },
            clock = { now }
        )

        // The reserve arrives while the player is sitting on 20 s of air and deepens the built 15 s.
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
        assertEquals(1, reads)

        // The viewer jumps ahead, then the film is prepared again after an error. Both threw away the
        // bytes this watermark was priced against, and right after one the buffer reads almost empty,
        // which is exactly when a stale watermark would ask hardest.
        epoch = 1L
        assertFalse(control.shouldContinueLoading(parameters(500)))
        epoch = 2L
        assertFalse(control.shouldContinueLoading(parameters(500)))
        // Retiring a window the stream no longer matches is not a re-read: this asks for nothing.
        assertEquals(1, reads)

        // The next scheduled read sees the stream as it is now, and the top-up resumes on that one.
        now = 1_000L
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
        assertEquals(2, reads)
    }

    @Test
    fun `a buffer the player cannot state is not a shortfall to fill`() {
        val control = control(liveWindow = { advice() })

        // C.TIME_UNSET is negative, and a negative buffer reads as "nothing held" to a comparison:
        // the watermark would then be unreachable by construction and the loader asked for material
        // without end. An unstated buffer is no evidence, and no evidence does not override a player
        // that is working.
        assertFalse(control.shouldContinueLoading(parametersUs(C.TIME_UNSET)))
        assertFalse(control.shouldContinueLoading(parameters(-1_000)))
        assertTrue(control.shouldContinueLoading(parameters(20_000)))
    }

    @Test
    fun `a variable bitrate prices the reserve at the rate being pulled`() {
        val rates = listOf(EIGHT_MBPS, 2_000_000L, EIGHT_MBPS)
        var index = 0
        val control = controlAt(liveWindow = { advice() }, bitrateBps = { rates[index++ % rates.size] })

        // The same 30 s of air costs a different number of bytes as the stream changes gear, and the
        // guard this wrapper obeys is a byte guard: at 8 Mbps the 45 s burst is 45 MB, so the 20 MB
        // held is not yet the reserve; at 2 Mbps the same burst is 11 MB, and 20 MB already covers it.
        val decisions = rates.map { control.shouldContinueLoading(parameters(20_000)) }
        assertEquals(listOf(true, false, true), decisions)
    }
}
