package com.adulthub.tv.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.upstream.Allocator
import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.BufferProfile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
 * A prototype that can be switched on in the middle of a film, driven through the shipped classes.
 *
 * [PlayerLiveReserveWiringTest] pins where the player calls the source and [TvBufferAdviceBindingTest]
 * pins which film an answer belongs to, but neither shows what the release actually does on a box:
 * the ask leaves before the first byte of the film is served, the backend (0.8.25, resolver 79b049f5)
 * can only describe a stream it has served, so the answer is refused and the film is left on the
 * profile it was built with for the rest of the playback. These cases run the real [TvBufferController]
 * against a backend that applies that binding rule, and the real [TvAdaptiveLoadControl] against the
 * window the controller commits, so the chain *event, ask, bound answer, committed reserve, loader
 * that keeps pulling* is executed rather than argued.
 *
 * Nothing here polls, preloads, or asks about a film the player is not pulling: every request the
 * prototype makes is caused by an event the player emits anyway, and the budgets are asserted with
 * counted requests. The clock moves by hand and the dispatcher is unconfined, so the five seconds an
 * unbound answer brings on and the minute between asks are asserted, not slept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
class TvLiveReserveSessionTest {

    private var now = 0L
    private var epoch = 0L
    private var session: SessionIdentity? = IDENTITY
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val backend = StreamBoundBackend(json)
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val api = mockk<AdultHubApi>()
    private val delegate = mockk<DefaultLoadControl>(relaxed = true)
    private val allocator = mockk<Allocator>()
    private val timeline = mockk<Timeline>()
    private val mediaPeriodId = mockk<MediaPeriodId>()

    /** The window `PlayerManager` builds its `DefaultLoadControl` with: 15 s of air, 50 s bursts. */
    private val built = TvBufferWindow.manual(BufferProfile.STANDARD)

    private companion object {
        /** A `liveEpoch` that never moves, which is what a source with no seek tracking sees. */
        const val NO_EPOCH = Long.MIN_VALUE

        val IDENTITY = SessionIdentity(serverUrl = "https://hub.example", userId = "u1", generation = 1L)
        const val EIGHT_MBPS = 8_000_000L
        const val MEBIBYTE = 1_048_576L
        const val FILM_A = "telegram:vid-a"
        const val FILM_B = "telegram:vid-b"
        const val SESSION_A = "tvsession000000000000a"
        const val SESSION_B = "tvsession000000000000b"
    }

    @Before
    fun setUp() {
        answersBackend()
        every { delegate.getAllocator(any()) } returns allocator
        every { allocator.totalBytesAllocated } returns (20 * MEBIBYTE).toInt()
        every { delegate.shouldContinueLoading(any()) } returns false
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Every capabilities call goes to the mirrored backend, and is counted as the client sent it. */
    private fun answersBackend() {
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers {
            val asked = firstArg<String?>()
            backend.asked += asked
            backend.answer(asked)
        }
    }

    private fun newController(liveReserveEnabled: Boolean = false): TvBufferController = TvBufferController(
        apiProvider = { api },
        sessionProvider = { session },
        scope = scope,
        byteBudgetProvider = { null },
        clock = { now },
        ioDispatcher = dispatcher,
        hysteresis = TvBufferHysteresis(clock = { now }, enabled = true),
        liveReserveEnabled = liveReserveEnabled
    )

    /** The read `PlayerManager.liveBufferWindow()` performs while the loader decides. */
    private fun liveWindow(source: TvBufferController): TvBufferWindow? {
        val candidate = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)?.normalized() ?: return null
        return candidate.takeIf { it.origin == TvBufferWindowOrigin.ADVICE && it.isAcceptedByLoadControl() }
    }

    /** The control `PlayerManager` builds, with its live read pointed at [source]. */
    private fun reader(source: TvBufferController, followsSeek: Boolean = false) = TvAdaptiveLoadControl(
        delegate = delegate,
        built = built,
        liveWindow = { liveWindow(source) },
        bitrateBps = { EIGHT_MBPS },
        liveEpoch = { if (followsSeek) epoch else NO_EPOCH },
        clock = { now }
    )

    private fun at(millis: Long) {
        now = millis
    }

    private fun requests(): Int = backend.asked.size

    /** The parameters a prepared player hands the loader; the tail is positional in Media3. */
    private fun parameters(bufferedMs: Long, speed: Float = 1f) = LoadControl.Parameters(
        PlayerId("test"),
        timeline,
        mediaPeriodId,
        0L,
        bufferedMs * 1_000L,
        speed,
        true,
        false,
        C.TIME_UNSET,
        C.TIME_UNSET
    )

    @Test
    fun `a build without the live reserve asks exactly what the release asks`() = runTest {
        val source = newController()
        assertFalse("off is the shipped state", source.liveReserveAllowed)
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()

        // The one question the release sends leaves before the first byte of this film is served, so
        // the backend can only describe somebody else's stream.
        assertEquals(1, requests())
        assertNull(source.snapshot())

        backend.serveBytes(FILM_A, SESSION_A)
        at(6_000L)
        // Reaching ready repeats on every rebuffer, and a build without the reserve must not turn any
        // of it into traffic: nothing new is sent at this site while the switch is off.
        source.noteStreamReady(EIGHT_MBPS)
        source.noteStreamReady(EIGHT_MBPS)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(1, requests())

        // What the release does send is still answered, once its own cooldown has run, and it is the
        // only ask this film gets: no event below added a third.
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(2, requests())
        coVerify(exactly = 2) { api.getPlaybackCapabilities(SESSION_A) }
    }

    @Test
    fun `the ask that has bytes behind it is not held back by the cooldown the other one caused`() = runTest {
        val source = newController(liveReserveEnabled = true)
        source.notePlaybackScope(FILM_A, SESSION_A)

        assertEquals(TvBufferRefresh.ADVICE_UNBOUND, source.refreshNow())
        assertEquals(1, requests())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))

        at(4_000L)
        // Inside the five seconds, a question that was not booked is refused rather than sent.
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
        assertEquals(1, requests())

        // The film is now the stream the backend served bytes on, and a healthy box reaches ready
        // inside the wait its own unanswerable question brought on.
        backend.serveBytes(FILM_A, SESSION_A)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()

        assertEquals(listOf(SESSION_A, SESSION_A), backend.asked)
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)
        assertEquals(FILM_A, source.snapshot()!!.itemId)
        assertEquals(true, source.snapshot()!!.bound)
    }

    @Test
    fun `a box that reaches ready again asks once and not once per stall`() = runTest {
        val source = newController(liveReserveEnabled = true)
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        backend.serveBytes(FILM_A, SESSION_A)

        at(1_000L)
        // A decoder that reports ready three times in a row — first frame, resume, then a stall
        // cleared — buys one ask, not three.
        source.noteStreamReady(EIGHT_MBPS)
        source.noteStreamReady(EIGHT_MBPS)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(2, requests())
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)

        // Later stalls repeat the event on a film that already holds advice, and spend nothing at all.
        at(20_000L)
        source.noteStreamReady(EIGHT_MBPS)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(2, requests())

        // Returning from rebuffering is a lookup, not a round trip, and the reserve it returns to is
        // still the one the loader acts on.
        val reader = reader(source)
        assertTrue(reader.shouldContinueLoading(parameters(20_000L)))
        at(30_000L)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(2, requests())
        assertTrue(reader.shouldContinueLoading(parameters(20_000L)))
    }

    @Test
    fun `advice that arrives mid-film deepens the player that is already running`() = runTest {
        val source = newController(liveReserveEnabled = true)
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()

        val reader = reader(source)
        // Before a bound answer exists the loader gets the built answer: the built profile stops
        // asking at 15 s of air and nothing in this file adds to it.
        assertEquals(15_000, built.minBufferMs)
        assertNull(liveWindow(source))
        assertFalse(reader.shouldContinueLoading(parameters(20_000L)))

        backend.serveBytes(FILM_A, SESSION_A)
        at(1_000L)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        at(2_000L)

        // The same player, never rebuilt: the reserve the server named now keeps the loader pulling
        // toward 45 s, inside the 50 s burst the control was built with.
        val committed = liveWindow(source)!!
        assertEquals(45_000, committed.minBufferMs)
        assertTrue(committed.maxBufferMs <= built.maxBufferMs)
        assertTrue(reader.shouldContinueLoading(parameters(20_000L)))
        assertTrue(reader.shouldContinueLoading(parameters(44_000L)))
        // Once the watermark is held the live clause stops, so a deeper reserve does not mean loading
        // without end, and the burst bound of the build is never crossed.
        assertFalse(reader.shouldContinueLoading(parameters(46_000L)))
        assertEquals(2, requests())
    }

    @Test
    fun `a seek drops the watermark priced before it and spends no request doing it`() = runTest {
        val source = newController(liveReserveEnabled = true)
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        backend.serveBytes(FILM_A, SESSION_A)
        at(1_000L)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()

        val reader = reader(source, followsSeek = true)
        at(2_000L)
        assertTrue(reader.shouldContinueLoading(parameters(20_000L)))

        // The viewer skips ahead: the transfer is reopened further into the same film, so a watermark
        // read against the bytes before the move describes a buffer that no longer exists.
        epoch += 1
        assertFalse(reader.shouldContinueLoading(parameters(200L)))
        assertEquals(2, requests())

        // The advice itself is untouched — it was measured on this session — so the next poll reads
        // the same reserve back, with no round trip and no re-ask.
        at(3_000L)
        assertTrue(reader.shouldContinueLoading(parameters(20_000L)))
        assertEquals(2, requests())
        assertEquals(FILM_A, source.snapshot()!!.itemId)
    }

    @Test
    fun `a reserve the server takes back leaves the running player on its own profile`() = runTest {
        val source = newController(liveReserveEnabled = true)
        source.notePlaybackScope(FILM_A, SESSION_A)
        source.refreshNow()
        backend.serveBytes(FILM_A, SESSION_A)
        at(1_000L)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(45_000, liveWindow(source)!!.minBufferMs)

        // The server's own memory pressure moves the target down. The withdrawal rides the film's next
        // ask on the schedule rather than a new event, and a forced sample is taken at once instead
        // of being dwelled on.
        backend.squeeze(SESSION_A, 5.0)
        at(61_000L)
        assertEquals(TvBufferRefresh.COMMITTED, source.refreshNow())
        assertEquals(3, requests())
        assertEquals(5_000, liveWindow(source)!!.minBufferMs)

        // A shallower advice is a decision for the next player, so the running one falls back to the
        // profile the viewer chose rather than being driven by a reserve it never asked to hold.
        assertFalse(reader(source).shouldContinueLoading(parameters(20_000L)))
        assertEquals(3, requests())
    }

    @Test
    fun `an answer for the film the viewer left never becomes the reserve of the new one`() = runTest {
        val gate = CompletableDeferred<PlaybackCapabilitiesDto>()
        var parked = false
        coEvery { api.getPlaybackCapabilities(SESSION_A) } coAnswers {
            val asked = firstArg<String?>()
            backend.asked += asked
            if (parked) {
                backend.answer(asked)
            } else {
                parked = true
                gate.await()
            }
        }
        val source = newController(liveReserveEnabled = true)
        backend.serveBytes(FILM_A, SESSION_A)
        source.notePlaybackScope(FILM_A, SESSION_A)
        val inflight = launch(start = CoroutineStart.UNDISPATCHED) { source.refreshNow() }
        assertEquals(1, requests())

        // Random-next moves the player in place to another film under another session while that ask
        // is still on the wire, and the viewer reaches ready on the new film.
        source.notePlaybackScope(FILM_B, SESSION_B)
        backend.serveBytes(FILM_B, SESSION_B, targetSeconds = 40.0)
        at(1_000L)
        source.noteStreamReady(EIGHT_MBPS)
        advanceUntilIdle()
        // The ask for B is booked but not answered: one request is in flight, and a second would be
        // the polling this prototype is not allowed to become.
        assertEquals(1, requests())

        gate.complete(backend.answer(SESSION_A))
        inflight.join()
        advanceUntilIdle()

        // A's numbers describe bytes nobody is pulling any more, so they build nothing — and B, whose
        // own bytes did buy the question, is answered on its own session the moment the guard frees.
        assertEquals(listOf(SESSION_A, SESSION_B), backend.asked)
        assertEquals(FILM_B, source.snapshot()!!.itemId)
        assertEquals(40_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)
        coVerify(exactly = 1) { api.getPlaybackCapabilities(SESSION_B) }
    }

    /**
     * The binding rule of the backend this client talks to.
     *
     * `_advice_target` hands out a session's own numbers only for a playback session it has already
     * served bytes on — the first `Range` of a film is what records the pair, not the request that
     * opened it — and otherwise returns global numbers flagged `advice_scope: "global"` with
     * `advice_bound: false`.
     */
    private class StreamBoundBackend(private val json: Json) {
        private val served = HashMap<String, Pair<String, Double>>()
        private val squeezed = HashSet<String?>()

        /** Every session the client asked about, in the order it asked. */
        val asked = ArrayList<String?>()

        fun serveBytes(itemId: String, sessionId: String, targetSeconds: Double = 45.0) {
            served[sessionId] = itemId to targetSeconds
        }

        /** The server's own memory pressure: the same session, a shallower target, flagged. */
        fun squeeze(sessionId: String, targetSeconds: Double) {
            served[sessionId] = served.getValue(sessionId).first to targetSeconds
            squeezed += sessionId
        }

        fun answer(playbackSessionId: String?): PlaybackCapabilitiesDto {
            val bound = playbackSessionId?.let { served[it] }
            // A session this client squeezed is answered with a shallower target and the server's own
            // pressure, on the same film, still bound to its session.
            val squeezedSession = playbackSessionId in squeezed
            val body = if (bound == null) {
                """{"target_buffer_seconds": 30.0, "reason": "global_throughput", "advice_scope": "global", "advice_bound": false}"""
            } else {
                val pressure = if (squeezedSession) "\"memory_pressure\": 1.0, " else ""
                val reason = if (squeezedSession) "memory_pressure" else "throughput"
                """{"target_buffer_seconds": ${bound.second}, "reason": "$reason", $pressure"advice_scope": "session", "advice_bound": true, "advice_item_id": "${bound.first}"}"""
            }
            return json.decodeFromString(PlaybackCapabilitiesDto.serializer(), """{"adaptive_buffering": $body}""")
        }
    }
}
