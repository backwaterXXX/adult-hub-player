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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException

/**
 * The clock, the session and the failure paths of the advice fetch.
 *
 * Each case moves `now` by hand, so the minute that makes an answer stale, the five minutes that
 * hold a failed endpoint off the wire and the hours that stop asking a server without advice are
 * observed rather than waited for. The dispatcher is unconfined, so a queued fetch has run by the
 * time `kick()` returns — which is also what the app needs: the film starts without it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvBufferControllerTest {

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
        const val EIGHT_MBPS = 8_000_000L
        const val TWENTY_FOUR_MEBIBYTES = 24L * 1_048_576L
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

    private fun fails(error: Throwable) {
        coEvery { api.getPlaybackCapabilities(any()) } throws error
    }

    // retrofit 3 (the pinned version) builds HttpException from a retrofit response, not from an
    // okhttp one; `PhashContractTest.kt:432` is the in-repo precedent for this shape.
    private fun httpError(code: Int): HttpException = HttpException(
        retrofit2.Response.error<okhttp3.ResponseBody>(
            code,
            """{"error": "advice unavailable"}""".toResponseBody(null)
        )
    )

    private fun at(millis: Long) {
        now = millis
    }

    private fun account(index: Int): SessionIdentity =
        SessionIdentity(serverUrl = "https://hub.example", userId = "u$index", generation = index.toLong())

    @Test
    fun `no session means no request and no window`() = runTest {
        session = null
        val source = newController()

        source.kick()
        assertEquals(TvBufferRefresh.SKIPPED_NO_SESSION, source.refreshNow())
        coVerify(exactly = 0) { api.getPlaybackCapabilities(any()) }
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
    }

    @Test
    fun `reading a window never sends a request`() = runTest {
        val source = newController()

        // No advice was ever fetched here, so the viewer's profile comes back untouched.
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        coVerify(exactly = 0) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `the committed reserve is the refill watermark and nothing else`() = runTest {
        val source = newController()

        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())

        val window = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(45_000, window.minBufferMs)
        assertEquals(BufferProfile.STANDARD.maxBufferMs, window.maxBufferMs)
        // The first frame and the resume threshold stay the viewer's own, so a deeper reserve
        // cannot delay the start and cannot make a seek wait longer.
        assertEquals(1_000, window.playbackStartMs)
        assertEquals(3_000, window.rebufferMs)
        assertEquals("adv:large", window.telemetryId)
    }

    @Test
    fun `the answer is asked for again on its own clock`() = runTest {
        val source = newController()
        source.refreshNow()

        at(30_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())

        at(61_000L)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `a stale answer behind a failure backoff is refreshed on the next kick`() = runTest {
        val source = newController()
        source.refreshNow()

        at(61_000L)
        fails(IOException("connection reset"))
        assertEquals(TvBufferRefresh.NETWORK_FAILED, source.refreshNow())

        at(200_000L)
        answers("""{"target_buffer_seconds": 45.0}""")
        source.kick()

        // The backoff said five minutes; the surviving answer is older than a fresh one, so the
        // screen entry is allowed to ask again instead of holding a two-minute-old reserve.
        coVerify(exactly = 3) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `an answer inside its freshness is not asked for twice`() = runTest {
        val source = newController()
        source.refreshNow()

        at(20_000L)
        source.kick()
        source.kick()
        source.noteSourceBitrate(EIGHT_MBPS)

        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `past the stale limit the viewer's profile returns`() = runTest {
        val source = newController()
        source.refreshNow()

        at(601_000L)
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        assertNull(source.snapshot())
    }

    @Test
    fun `advice collected for another sign-in is dropped`() = runTest {
        val source = newController()
        source.refreshNow()

        session = OTHER

        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        // The new sign-in has to ask for its own advice rather than inherit the old reserve, and
        // it asks inside the ttl of the previous account: that cooldown is not its own.
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `the advice schedule of a forgotten sign-in starts over`() = runTest {
        val source = newController()
        // A handful of schedules is all the map keeps: a box signs in to a few accounts, and the
        // controller lives as long as the app. More accounts than the map holds have to arrive for
        // the oldest one to actually be forgotten - inside the bound the cooldown still applies.
        for (index in 1..10) {
            session = account(index)
            at((index - 1) * 1_000L)
            assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        }

        at(11_000L)
        session = account(1)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
    }

    @Test
    fun `a network failure keeps the window that is already working`() = runTest {
        val source = newController()
        source.refreshNow()

        fails(IOException("connection reset"))
        at(61_000L)
        assertEquals(TvBufferRefresh.NETWORK_FAILED, source.refreshNow())

        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)
        assertTrue(source.snapshot()!!.fresh)
    }

    @Test
    fun `a server without advice stops being asked for hours`() = runTest {
        val source = newController()
        answers("")

        assertEquals(TvBufferRefresh.ADVICE_ABSENT, source.refreshNow())
        assertNull(source.windowFor(BufferProfile.STANDARD, null))

        at(300_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }

        // The server grew an advice path in the meantime; the box finds out on the next ask.
        answers("""{"target_buffer_seconds": 45.0}""")
        at(7L * 3_600_000L)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(any()) }
    }

    @Test
    fun `an endpoint that does not exist is a missing capability and not a failure`() = runTest {
        val source = newController()
        fails(httpError(404))

        assertEquals(TvBufferRefresh.ENDPOINT_UNSUPPORTED, source.refreshNow())

        at(300_000L)
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
    }

    @Test
    fun `a rejected session loses its advice at once`() = runTest {
        val source = newController()
        source.refreshNow()

        fails(httpError(401))
        at(61_000L)
        assertEquals(TvBufferRefresh.UNAUTHORIZED, source.refreshNow())

        assertNull(source.windowFor(BufferProfile.STANDARD, null))
    }

    @Test
    fun `a slow answer is not joined by a second request`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers {
            gate.await()
            json.decodeFromString(
                PlaybackCapabilitiesDto.serializer(),
                """{"adaptive_buffering": {"target_buffer_seconds": 45.0}}"""
            )
        }
        val source = newController()

        source.kick()
        source.kick()
        source.kick()
        coVerify(exactly = 1) { api.getPlaybackCapabilities(any()) }

        gate.complete(Unit)
    }

    @Test
    fun `the byte budget prices the reserve the moment the rate is known`() = runTest {
        budget = TWENTY_FOUR_MEBIBYTES
        val source = newController()
        source.refreshNow()

        val unpriced = source.windowFor(BufferProfile.STANDARD, null)!!
        source.noteSourceBitrate(EIGHT_MBPS)
        val priced = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!

        assertEquals(45_000, unpriced.minBufferMs)
        assertEquals(25_165, priced.minBufferMs)
        assertTrue(priced.clampedToBudget)
        assertTrue(priced.reserveBytesAt(EIGHT_MBPS)!! <= TWENTY_FOUR_MEBIBYTES)
        assertTrue(priced.telemetryId.endsWith("+c"))
    }

    @Test
    fun `a shallower target is refused once before the dwell lets it through`() = runTest {
        val source = newController()
        source.refreshNow()

        at(61_000L)
        answers("""{"target_buffer_seconds": 30.0}""")
        source.refreshNow()
        // The player keeps the reserve it was already running with, and says so in telemetry.
        assertEquals("adv:large+h", source.windowFor(BufferProfile.STANDARD, null)!!.telemetryId)
        assertTrue(source.snapshot()!!.held)

        // The sample has to be seen again before the shallower target is believed.
        at(122_000L)
        source.refreshNow()
        val moved = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(30_000, moved.minBufferMs)
        assertFalse(moved.held)
        assertFalse(source.snapshot()!!.held)
    }

    @Test
    fun `memory pressure retires the deep reserve without waiting`() = runTest {
        val source = newController()
        source.refreshNow()

        at(61_000L)
        answers("""{"target_buffer_seconds": 12.0, "recommended_profile": "low_memory", "reason": "memory_pressure"}""")
        source.refreshNow()

        val window = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(12_000, window.minBufferMs)
        assertEquals("adv:low_memory", window.telemetryId)
    }

    @Test
    fun `a deeper target is taken on the first sample that states it`() = runTest {
        val source = newController()
        answers("""{"target_buffer_seconds": 8.0, "reason": "default"}""")
        source.refreshNow()
        assertEquals(8_000, source.windowFor(BufferProfile.STANDARD, null)!!.minBufferMs)

        at(61_000L)
        answers("""{"target_buffer_seconds": 45.0, "reason": "throughput"}""")
        source.refreshNow()

        val window = source.windowFor(BufferProfile.STANDARD, null)!!
        assertEquals(45_000, window.minBufferMs)
        assertTrue(source.snapshot()!!.transitions >= 1)
    }

    @Test
    fun `the snapshot reports what the player will be built with`() = runTest {
        val source = newController()
        source.refreshNow()

        val snapshot = source.snapshot()!!

        assertEquals(45.0, snapshot.committedSeconds, 1e-9)
        assertEquals(0L, snapshot.ageMs)
        assertTrue(snapshot.fresh)
        assertEquals(TvBufferRefresh.COMMITTED, snapshot.lastOutcome)
    }
}
