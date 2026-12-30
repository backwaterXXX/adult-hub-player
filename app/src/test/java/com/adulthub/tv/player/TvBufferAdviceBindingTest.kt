package com.adulthub.tv.player

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.BufferProfile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Which film a reserve belongs to.
 *
 * The backend answers `GET /api/v1/playback/capabilities` for the playback session named in the
 * `X-Playback-Session-Id` header, and since 0.8.25 it says in the body whether the numbers it
 * returned describe that session's own film (`advice_bound`) and which one that was
 * (`advice_item_id`). These cases pin the client half of that contract in isolation: the ask
 * carries the session the player will stream under, an unbound answer builds nothing, a film
 * change retires the reserve measured on the film it leaves, and a backend that declares nothing
 * is still usable, because that is the version this client shipped against.
 *
 * The clock moves by hand and the dispatcher is unconfined, so the five seconds an unbound answer
 * is waited out and the minute that separates a refresh from a cooldown are asserted, not slept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvBufferAdviceBindingTest {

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
        const val EIGHT_MBPS = 8_000_000L
        const val TWENTY_FOUR_MEBIBYTES = 24L * 1_048_576L
        const val FILM_A = "telegram:vid-a"
        const val FILM_B = "telegram:vid-b"
        const val FILM_C = "telegram:vid-c"
        const val SESSION_A = "tvsession000000000000a"
        const val SESSION_B = "tvsession000000000000b"
        const val SESSION_C = "tvsession000000000000c"

        /** Answers the backend says describe the session it was asked about, at 45 s and at 30 s. */
        const val BOUND_45 = """{"target_buffer_seconds": 45.0, "advice_scope": "session",
             "advice_bound": true, "advice_item_id": "telegram:vid-a"}"""
        const val BOUND_30 = """{"target_buffer_seconds": 30.0, "advice_scope": "session",
             "advice_bound": true, "advice_item_id": "telegram:vid-b"}"""
        const val BOUND_30_C = """{"target_buffer_seconds": 30.0, "advice_scope": "session",
             "advice_bound": true, "advice_item_id": "telegram:vid-c"}"""
    }

    @Before
    fun setUp() {
        answers("""{"target_buffer_seconds": 45.0}""")
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newController(liveReserveEnabled: Boolean = false): TvBufferController = TvBufferController(
        apiProvider = { api },
        sessionProvider = { session },
        scope = scope,
        byteBudgetProvider = { budget },
        clock = { now },
        ioDispatcher = dispatcher,
        hysteresis = TvBufferHysteresis(clock = { now }, enabled = true),
        liveReserveEnabled = liveReserveEnabled
    )

    private fun answers(adaptive: String) {
        coEvery { api.getPlaybackCapabilities(any()) } returns payload(adaptive)
    }

    private fun payload(adaptive: String): PlaybackCapabilitiesDto {
        val raw = if (adaptive.isEmpty()) "{}" else """{"adaptive_buffering": $adaptive}"""
        return json.decodeFromString(PlaybackCapabilitiesDto.serializer(), raw)
    }

    private fun at(millis: Long) {
        now = millis
    }

    @Test
    fun `the ask names the session the player will stream under`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)

        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }
    }

    @Test
    fun `an unbound answer is refused and the same question asked again shortly`() = runTest {
        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "global", "advice_bound": false}"""
        )
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)

        // The server said in words that these numbers are not this film's, so they build nothing.
        assertEquals(TvBufferRefresh.ADVICE_UNBOUND, source.refreshNow())
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        assertNull(source.snapshot())

        at(4_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())

        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "session", "advice_bound": true,
             "advice_item_id": "tg:-1001:11:doc"}"""
        )
        at(5_000L)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertEquals(true, source.snapshot()!!.bound)
        assertEquals(FILM_A, source.snapshot()!!.itemId)
    }

    @Test
    fun `an answer from a backend that declares nothing is still applied`() = runTest {
        // 0.8.24 has no binding keys at all. Silence is not "not your film", and refusing the
        // advice this client shipped against would replace a working buffer with the default.
        answers("""{"target_buffer_seconds": 45.0, "reason": "throughput"}""")
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)

        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertNull(source.snapshot()!!.bound)
        assertEquals(FILM_A, source.snapshot()!!.itemId)
    }

    @Test
    fun `changing film retires the reserve that was measured on the film it left`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)

        source.notePlaybackScope(FILM_B, SESSION_B)
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        assertNull(source.snapshot())
        // The new film asks its own question instead of waiting out the ttl of the one it replaced.
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(any()) }
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_B) }
    }

    @Test
    fun `an answer gathered without a film cannot be claimed by one`() = runTest {
        val source = newController()
        source.refreshNow()
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)

        // The screen named its film after the commitment was read for nobody in particular.
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
    }

    @Test
    fun `the dwell belongs to the film and not to the device`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()

        at(61_000L)
        answers("""{"target_buffer_seconds": 30.0}""")
        source.refreshNow()
        assertTrue(source.snapshot()!!.held)

        // Another film starts with its own history: the reserve held for the last one is evidence
        // about a stream this player will never pull.
        at(62_000L)
        source.notePlaybackScope(FILM_B, SESSION_B)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        val window = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(30_000, window.minBufferMs)
        assertFalse(window.held)
        assertFalse(source.snapshot()!!.held)
    }

    @Test
    fun `a note that carries no session keeps the name of the same film`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.notePlaybackScope(FILM_A, null)

        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }
        assertEquals(FILM_A, source.snapshot()!!.itemId)
    }

    @Test
    fun `another film never asks under the session of the one it replaced`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()

        // A film whose descriptor has not resolved yet has no session of its own to name, and
        // inventing one would ask the backend about a stream nobody is pulling.
        source.notePlaybackScope(FILM_B, null)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(null) }
        assertEquals(FILM_B, source.snapshot()!!.itemId)
        assertNull(source.snapshot()!!.bound)
    }

    @Test
    fun `a bound reserve is still priced by the heap it lands on`() = runTest {
        budget = TWENTY_FOUR_MEBIBYTES
        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "session", "advice_bound": true,
             "advice_item_id": "tg:-1001:11:doc"}"""
        )
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()

        val priced = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        assertTrue(priced.clampedToBudget)
        assertTrue(priced.reserveBytesAt(EIGHT_MBPS)!! <= TWENTY_FOUR_MEBIBYTES)
        // Binding says whose film the numbers describe, not how much of them fit in memory.
        assertEquals(true, source.snapshot()!!.bound)
    }

    @Test
    fun `a seek leaves the bound reserve in place and asks nothing new`() = runTest {
        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "session", "advice_bound": true,
             "advice_item_id": "tg:-1001:11:doc"}"""
        )
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        val committed = source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs

        // Seeking reopens the transfer further into the same film under the same session; nothing
        // on the player re-names the scope, so the reserve the seek will resume into is untouched.
        at(10_000L)
        assertEquals(committed, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertEquals(FILM_A, source.snapshot()!!.itemId)
        assertEquals(true, source.snapshot()!!.bound)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `the film being streamed outranks the film the route still names`() = runTest {
        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "session", "advice_bound": true,
             "advice_item_id": "tg:-1001:11:doc"}"""
        )
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()

        // The screen navigated to A and the player is pulling B under the very session the answer was
        // measured on. The backend bound these numbers to that stream, so the route's name is the
        // stale half of the pair and the reserve belongs to the film being watched.
        source.noteStreamedScope(FILM_B, SESSION_A)
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertEquals(FILM_B, source.snapshot()!!.itemId)
    }

    @Test
    fun `a streamed film change retires the reserve the route would have kept`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)

        // Random-next moves to another film on the same player and the route keeps its old name, so
        // without the player's word nothing here would notice: A's measurement would size B's
        // buffer for the rest of the film. A new session is a new stream, and that reserve is retired.
        source.noteStreamedScope(FILM_B, SESSION_B)
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        assertNull(source.snapshot())
    }

    @Test
    fun `a route name that lags the player does not retire the streamed reserve`() = runTest {
        answers(
            """{"target_buffer_seconds": 45.0, "advice_scope": "session", "advice_bound": true,
             "advice_item_id": "tg:-1001:11:doc"}"""
        )
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        source.noteStreamedScope(FILM_B, SESSION_A)

        // The screen recomposes after the player and repeats the name it has been holding since the
        // film before. It cannot unname a stream the player is pulling bytes for.
        source.notePlaybackScope(FILM_A, SESSION_A)
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertEquals(FILM_B, source.snapshot()!!.itemId)
    }

    @Test
    fun `a streamed name with no session cannot claim a film the route left`() = runTest {
        val source = newController()
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()

        // A name the player carries but no header to prove it: the session is the only claim that an
        // answer measured on one stream belongs to another, so the reserve goes with the film it
        // cannot be shown to describe.
        source.noteStreamedScope(FILM_B, null)
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
    }

    @Test
    fun `a reserve may revise a running player only when the source says so`() = runTest {
        val inert = newController()
        inert.notePlaybackScope(FILM_A, SESSION_A)
        inert.refreshNow()
        val live = newController(liveReserveEnabled = true)
        live.notePlaybackScope(FILM_A, SESSION_A)
        live.refreshNow()

        val frozen = inert.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        val movable = live.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        // Off is the shipped state, and turning it on buys a permission and nothing else: the same
        // advice builds the same durations either way.
        assertFalse(frozen.liveReserveAllowed)
        assertTrue(movable.liveReserveAllowed)
        assertEquals(frozen.minBufferMs, movable.minBufferMs)
        assertEquals(frozen.maxBufferMs, movable.maxBufferMs)
        assertEquals(frozen.playbackStartMs, movable.playbackStartMs)
        assertEquals(frozen.rebufferMs, movable.rebufferMs)

        // The permission a player is built on is the source's, not the window's. Nothing is committed
        // for a film yet when the first player is built, so a window asked at that moment says no even
        // in a switched-on build, and a reader built only from it would never see the answer that
        // describes this film.
        val cold = newController(liveReserveEnabled = true)
        assertNull(cold.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertTrue(cold.liveReserveAllowed)
        assertFalse(inert.liveReserveAllowed)
        assertFalse("a client that gets no advice gets no reader", NoTvBufferAdvice.liveReserveAllowed)
    }

    @Test
    fun `an answer that lands after the film moved is dropped instead of committed`() = runTest {
        val held = CompletableDeferred<PlaybackCapabilitiesDto>()
        val source = newController()
        var outcome: TvBufferRefresh? = null
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers { held.await() }
        source.notePlaybackScope(FILM_A, SESSION_A)

        // The ask goes out for A and parks on the response: the server is slow, not broken, and the
        // viewer does not wait for it.
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { outcome = source.refreshNow() }
        assertEquals(TvBufferRefresh.SKIPPED_IN_FLIGHT, source.refreshNow())

        // Random-next moves the player in place to another film, under another session.
        source.noteStreamedScope(FILM_B, SESSION_B)
        held.complete(payload(BOUND_45))
        inflight.join()
        advanceUntilIdle()

        // A's numbers describe bytes nobody is pulling any more. Writing them as the commitment would
        // size B's buffer from the stream the viewer left, so the answer is dropped whole and the
        // fallback is the shipped one: the profile the viewer chose, not a stranger's reserve.
        assertEquals(TvBufferRefresh.SUPERSEDED, outcome)
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertNull(source.snapshot())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_A) }
    }

    @Test
    fun `a superseded answer costs the new film neither a reserve nor a cooldown`() = runTest {
        val held = CompletableDeferred<PlaybackCapabilitiesDto>()
        val source = newController()
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers { held.await() }
        source.notePlaybackScope(FILM_A, SESSION_A)
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { source.refreshNow() }
        source.noteStreamedScope(FILM_B, SESSION_B)
        held.complete(payload(BOUND_45))
        inflight.join()
        advanceUntilIdle()

        // Discarding an answer may not also retire the question: the film that is playing asks its
        // own the moment the in-flight one is out of the way, and it asks under its own session.
        answers(BOUND_30)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_B) }
        assertEquals(30_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)
        assertEquals(FILM_B, source.snapshot()!!.itemId)
    }

    @Test
    fun `a restart under a new session leaves the answer of the one it replaced`() = runTest {
        val held = CompletableDeferred<PlaybackCapabilitiesDto>()
        val source = newController()
        var outcome: TvBufferRefresh? = null
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers { held.await() }
        source.notePlaybackScope(FILM_A, SESSION_A)
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { outcome = source.refreshNow() }

        // The same film, prepared again after an error: the item never changed, but the descriptor
        // did, and every byte of the retry arrives under a session the ask never named.
        source.noteStreamedScope(FILM_A, SESSION_B)
        held.complete(payload(BOUND_45))
        inflight.join()
        advanceUntilIdle()

        // The old session is closed, so whatever it measured is evidence about a transfer that has
        // ended. The reserve returns to the viewer's profile rather than to a dead stream's number.
        assertEquals(TvBufferRefresh.SUPERSEDED, outcome)
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertNull(source.snapshot())
    }

    @Test
    fun `an answer older than two moves leaves the film being pulled the only one committed`() = runTest {
        val held = CompletableDeferred<PlaybackCapabilitiesDto>()
        val source = newController()
        var outcome: TvBufferRefresh? = null
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers { held.await() }
        source.notePlaybackScope(FILM_A, SESSION_A)
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { outcome = source.refreshNow() }

        // The viewer skips on twice while the ask is in flight, and each film plays under its own
        // session: the answer that comes back is the oldest of the three and describes none of them.
        source.noteStreamedScope(FILM_B, SESSION_B)
        source.noteStreamedScope(FILM_C, SESSION_C)
        held.complete(payload(BOUND_45))
        inflight.join()
        advanceUntilIdle()

        // Nothing older than the live stream is ever written, so however many moves overtook the
        // answer, at most one commitment can exist at the end of it and it names the film playing.
        assertEquals(TvBufferRefresh.SUPERSEDED, outcome)
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertNull(source.snapshot())

        answers(BOUND_30_C)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(FILM_C, source.snapshot()!!.itemId)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_C) }
    }

    @Test
    fun `the timeout of a retired stream is not owed by the film that replaced it`() = runTest {
        val held = CompletableDeferred<PlaybackCapabilitiesDto>()
        val source = newController()
        var outcome: TvBufferRefresh? = null
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers { held.await() }
        source.notePlaybackScope(FILM_A, SESSION_A)
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { outcome = source.refreshNow() }

        // Seeked on, restarted under a new session, and then the transport gives up on the stream
        // nobody is pulling any more.
        source.noteStreamedScope(FILM_B, SESSION_B)
        held.completeExceptionally(IOException("the retired stream timed out"))
        inflight.join()
        advanceUntilIdle()

        // A failed ask is still an ask that belonged to another film, so its backoff is spent on
        // that film's schedule: the film being watched is not made to wait for a transport error it
        // did not cause, and its very next question is answered rather than cooled down.
        assertEquals(TvBufferRefresh.NETWORK_FAILED, outcome)
        answers(BOUND_30)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_B) }
        assertEquals(30_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)
        assertEquals(FILM_B, source.snapshot()!!.itemId)
    }
}
