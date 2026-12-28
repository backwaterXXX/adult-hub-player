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
        const val SESSION_A = "tvsession000000000000a"
        const val SESSION_B = "tvsession000000000000b"
    }

    @Before
    fun setUp() {
        answers("""{"target_buffer_seconds": 45.0}""")
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newController(): TvBufferController = TvBufferController(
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
}
