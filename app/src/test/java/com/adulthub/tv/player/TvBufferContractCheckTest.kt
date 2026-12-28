package com.adulthub.tv.player

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.BufferProfile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Independent contract check on the TV advice consumer.
 *
 * Where [TvBufferAdviceBindingTest] proves the binding feature from the inside, this class walks
 * the six requirements the change has to hold up against, reading only what the backend says it
 * says: the dwell ships switched off, an answer of an unexpected type is refused field by field, a
 * server older than the binding is still served, a seek leaves the film alone, a film change and a
 * sign-out take their dwell with them, an answer fades on its own clock, and a heap too small for a
 * reserve prices it down instead of promising it.
 *
 * The clock moves by hand, so nothing here sleeps, and the endpoint is a `mockk` of [AdultHubApi],
 * so nothing here needs a device, an emulator or a server.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvBufferContractCheckTest {

    private var now = 0L
    private var session: SessionIdentity? = IDENTITY
    private var budget: Long? = null
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val api = mockk<AdultHubApi>()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private companion object {
        val IDENTITY = SessionIdentity(serverUrl = "https://hub.example", userId = "u1", generation = 1L)
        val OTHER = SessionIdentity(serverUrl = "https://hub.example", userId = "u2", generation = 2L)
        const val MIB = 1_048_576L
        const val EIGHT_MBPS = 8_000_000L
        const val FILM_A = "telegram:vid-a"
        const val FILM_B = "telegram:vid-b"
        const val SESSION_A = "tvsession000000000000a"

        /** The eleven fields backend 0.8.23 answered with, before any binding or dwell existed. */
        const val OLD_SERVER_ANSWER =
            """{"recommended_profile": "standard", "target_buffer_seconds": 24.0, "min_buffer_ms": 15000,
             "max_buffer_ms": 50000, "rebuffer_ms": 3000, "parallel_downloads": 3, "reason": "default",
             "memory_pressure": 0.1, "ewma_throughput_mbps": 6.4, "cancelled_post_seek_jobs": 0,
             "cancelled_post_seek_bytes": 0}"""
    }

    @Before
    fun setUp() {
        answers("""{"target_buffer_seconds": 45.0, "reason": "unstable_link", "advice_bound": true, "advice_item_id": "$FILM_A"}""")
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** The controller as `AppModule` wires it: no hysteresis argument, so no test-only flag. */
    private fun shippedController(): TvBufferController = TvBufferController(
        apiProvider = { api },
        sessionProvider = { session },
        scope = scope,
        byteBudgetProvider = { budget },
        clock = { now },
        ioDispatcher = dispatcher
    )

    /** The same controller with the dwell opted in, for the cases that are about the dwell. */
    private fun dwellingController(): TvBufferController = TvBufferController(
        apiProvider = { api },
        sessionProvider = { session },
        scope = scope,
        byteBudgetProvider = { budget },
        clock = { now },
        ioDispatcher = dispatcher,
        hysteresis = TvBufferHysteresis(clock = { now }, enabled = true)
    )

    private fun answers(adaptive: String) {
        val raw = if (adaptive.isEmpty()) "{}" else """{"adaptive_buffering": $adaptive}"""
        coEvery { api.getPlaybackCapabilities(any()) } returns json.decodeFromString(
            PlaybackCapabilitiesDto.serializer(),
            raw
        )
    }

    private fun at(millis: Long) {
        now = millis
    }

    private fun read(adaptive: String): BufferAdviceReading = PlaybackBufferAdviceReader.read(
        json.decodeFromString(PlaybackCapabilitiesDto.serializer(), """{"adaptive_buffering": $adaptive}""")
    )

    @Test
    fun `the shipped client leaves the dwell switched off`() = runTest {
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(45.0, source.snapshot()!!.committedSeconds, 0.001)

        // A shallower target moves the reserve at once: with the flag off there is no dwell to wait
        // out, which is the state the operator ships in.
        answers("""{"target_buffer_seconds": 20.0, "reason": "default", "advice_bound": true, "advice_item_id": "$FILM_A"}""")
        at(61_000L)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        val snapshot = source.snapshot()!!
        assertEquals(20.0, snapshot.committedSeconds, 0.001)
        assertFalse("the off default must not report a held reserve", snapshot.held)
        assertFalse(snapshot.reason!!.endsWith("+held"))
    }

    @Test
    fun `the dwell only holds once it is switched on`() {
        val off = TvBufferHysteresis(clock = { now })
        val on = TvBufferHysteresis(clock = { now }, enabled = true)
        val outcomes = listOf(off to TvReserveOutcome.MOVED, on to TvReserveOutcome.HELD)
        outcomes.forEach { (state, expected) ->
            state.commit("k", 45.0, "unstable_link")
            at(5_000L)
            val commitment = state.commit("k", 20.0, "default")
            assertEquals(expected, commitment.outcome)
            assertEquals(if (expected == TvReserveOutcome.HELD) 45.0 else 20.0, commitment.targetSeconds, 0.001)
        }
    }

    @Test
    fun `a quoted boolean is refused where the contract promises a literal`() {
        val quoted = read("""{"target_buffer_seconds": 45.0, "advice_bound": "false", "reserve_held": "true"}""")
            as BufferAdviceReading.Accepted
        // A quoted "false" is not the server saying the numbers are somebody else's film, and a
        // quoted "true" is not the server saying it held a reserve: both changed type.
        assertNull(quoted.advice.bound)
        assertFalse(quoted.advice.reserveHeld)

        val literal = read("""{"target_buffer_seconds": 45.0, "advice_bound": false, "reserve_held": true}""")
            as BufferAdviceReading.Accepted
        assertEquals(false, literal.advice.bound)
        assertTrue(literal.advice.reserveHeld)
    }

    @Test
    fun `an answer from a server older than the binding still builds a window`() = runTest {
        answers(OLD_SERVER_ANSWER)
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())

        val reading = read(OLD_SERVER_ANSWER) as BufferAdviceReading.Accepted
        assertNull("silence about the binding is not a refusal", reading.advice.bound)
        assertNull(reading.advice.serverItemId)
        val window = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        assertEquals(24_000, window.minBufferMs)
        assertTrue(window.telemetryId.startsWith("adv:"))
    }

    @Test
    fun `an answer with no reserve at all is refused without touching the profile`() = runTest {
        answers("""{"reason": "default", "recommended_profile": "standard"}""")
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.PAYLOAD_REJECTED, source.refreshNow())
        assertNull(source.windowFor(BufferProfile.LARGE, EIGHT_MBPS))
        assertNull(source.snapshot())
    }

    @Test
    fun `an endpoint that answers nothing at all is left alone for hours`() = runTest {
        answers("")
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.ADVICE_ABSENT, source.refreshNow())
        at(3_600_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `a seek inside the film asks nothing new and keeps the reserve`() = runTest {
        val source = dwellingController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }

        // A seek re-states the position and the rate of the same source; it never names a new film,
        // so the committed reserve is the state to keep and the endpoint has no reason to be asked.
        at(20_000L)
        source.noteSourceBitrate(EIGHT_MBPS)
        source.kick()
        source.notePlaybackScope(FILM_A, SESSION_A)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)
    }

    @Test
    fun `a film change fades the old reserve and starts a clean dwell`() = runTest {
        val source = dwellingController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertNotNull(source.snapshot())

        source.notePlaybackScope(FILM_B, null)
        assertNull("the film that left must not size the film that arrived", source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertNull(source.snapshot())

        // The new film asks its own question at once, under its own (still absent) session, and the
        // dwell of the film it replaced does not carry over.
        answers("""{"target_buffer_seconds": 12.0, "reason": "default", "advice_bound": true, "advice_item_id": "$FILM_B"}""")
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        val window = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        assertEquals(12_000, window.minBufferMs)
        assertFalse(window.held)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }
        coVerify(exactly = 1) { api.getPlaybackCapabilities(null) }
    }

    @Test
    fun `a session that arrives after the film rebinds the same commitment`() = runTest {
        val source = dwellingController()
        source.notePlaybackScope(FILM_A, null)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(null) }

        at(61_000L)
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }
        assertEquals(45.0, source.snapshot()!!.committedSeconds, 0.001)
    }

    @Test
    fun `an unbound answer is waited out in seconds and not in minutes`() = runTest {
        answers("""{"target_buffer_seconds": 45.0, "advice_scope": "global", "advice_bound": false, "advice_item_id": null}""")
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.ADVICE_UNBOUND, source.refreshNow())
        assertNull("unbound numbers describe somebody else's stream", source.snapshot())

        at(4_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
        at(5_000L)
        assertEquals(TvBufferRefresh.ADVICE_UNBOUND, source.refreshNow())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(SESSION_A) }
    }

    @Test
    fun `an answer older than the stale limit fades and forgets its dwell`() = runTest {
        val source = dwellingController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(45.0, source.snapshot()!!.committedSeconds, 0.001)

        at(601_000L)
        assertNull(source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }

        // A fresh answer for the same film starts from the sample, not from the dwell of a
        // commitment that faded away in the meantime.
        answers("""{"target_buffer_seconds": 20.0, "reason": "default", "advice_bound": true, "advice_item_id": "$FILM_A"}""")
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        val window = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        assertEquals(20_000, window.minBufferMs)
        assertFalse(window.held)
    }

    @Test
    fun `signing out takes the advice and its schedule with it`() = runTest {
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())

        source.clear()
        assertNull(source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))

        // The next sign-in asks for itself instead of inheriting the cooldown of the last one.
        session = OTHER
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
    }

    @Test
    fun `a heap too small for the reserve prices it down and says so`() = runTest {
        // 45 s at 8 Mbit/s is 45 MiB; the heap only offers twelve for playback material.
        budget = 12L * MIB
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.noteSourceBitrate(EIGHT_MBPS)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }

        val window = source.windowFor(BufferProfile.LARGE, EIGHT_MBPS)!!
        assertTrue(window.clampedToBudget)
        assertTrue("the clamp must actually bite", window.reserveSeconds < 45.0)
        assertTrue(window.reserveSeconds in 12.0..12.7)
        assertTrue(window.telemetryId.endsWith("+c"))
        assertTrue(window.isAcceptedByLoadControl())
        assertEquals(window.minBufferMs, window.normalized().minBufferMs)
    }

    @Test
    fun `an unknown bitrate never buys a deeper reserve than the profile`() = runTest {
        budget = 512L * MIB
        val source = shippedController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())

        // No rate means no measurable byte cost, so the policy keeps the exposure the viewer chose.
        val window = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(45_000, window.minBufferMs)
        assertTrue(window.maxBufferMs <= BufferProfile.STANDARD.maxBufferMs)
    }

    @Test
    fun `the byte budget keeps a floor, a ceiling and a smaller share on low ram`() {
        assertEquals(50L * MIB, tvBufferByteBudget(maxHeapBytes = 256L * MIB, usedHeapBytes = 56L * MIB, lowRamMode = false))
        assertEquals(20L * MIB, tvBufferByteBudget(maxHeapBytes = 256L * MIB, usedHeapBytes = 56L * MIB, lowRamMode = true))
        // A heap that is already full still gets one block rather than a starved player.
        assertEquals(524_288L, tvBufferByteBudget(maxHeapBytes = 16L * MIB, usedHeapBytes = 16L * MIB, lowRamMode = false))
        // Four GiB of headroom is not a licence to buffer a GiB of one film.
        assertEquals(128L * MIB, tvBufferByteBudget(maxHeapBytes = 4_096L * MIB, usedHeapBytes = 0L, lowRamMode = false))
        assertNull(tvBufferByteBudget(maxHeapBytes = 0L, usedHeapBytes = 0L, lowRamMode = false))
        assertNull(tvBufferByteBudget(maxHeapBytes = Long.MAX_VALUE, usedHeapBytes = 0L, lowRamMode = false))
    }
}
