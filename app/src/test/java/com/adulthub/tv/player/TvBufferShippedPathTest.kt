package com.adulthub.tv.player

import com.adulthub.tv.SourceContract
import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.BufferProfile
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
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
 * One film, played the way the shipped build plays it.
 *
 * [TvBufferControllerTest] drives the controller through the calls it exposes, [TvLiveReserveSessionTest]
 * drives it through events a live build reports, and [PlayerLiveReserveWiringTest] pins the gates. None of
 * them joins the two halves the release actually runs: the two `kick()` sites of `PlayerScreen`, the naming
 * and the rate note of `PlayerManager.prepareAndPlay`, and a backend that answers only for a stream it has
 * served bytes on (`resolver/telegram_stream.py`, `_advice_target`: `bound = scope == "session" and bool(key)`).
 * Joined, they say whether a viewer of one film is ever handed a reserve the server measured on that film,
 * and the answer while `TV_LIVE_BUFFER_RESERVE` is off is no: every shipped ask leaves before the first
 * `Range` of the film, so the answer is refused, and the one event that could not be refused — reaching
 * ready — is reported only under the live-reserve gate.
 *
 * The gap is recorded rather than closed, because closing it is the live experiment and not the advice: the
 * one production call that leaves after bytes are in flight is `PlayerManager`'s ready note, and it sits
 * behind `liveReserveAllowed`, while `readyAskKey()` refuses to book the ask for the same reason — so a build
 * without the reserve cannot reach the question at all, and `PlayerLiveReserveWiringTest` pins that it does
 * not. `DefaultLoadControl` freezes its durations when the player is built besides, so a bound answer about the
 * film on screen has no knob to turn until a box is seen holding a deeper reserve. Sizing the *next* player
 * from the advice this film earned is what the shipped path does, and these cases pin that it does so without
 * letting one film's numbers drift onto another.
 *
 * The clock moves by hand and the dispatcher is unconfined, so the five seconds an unbound answer is waited
 * out, the five minutes a dropped packet is, and the six hours a server with no advice at all is, are
 * asserted rather than slept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvBufferShippedPathTest {

    private var now = 0L
    private val session: SessionIdentity? = IDENTITY
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val api = mockk<AdultHubApi>()
    private val backend = ShippedBackend(json)

    private companion object {
        val IDENTITY = SessionIdentity(serverUrl = "https://hub.example", userId = "u1", generation = 1L)
        const val EIGHT_MBPS = 8_000_000L
        const val FILM_A = "telegram:vid-a"
        const val FILM_B = "telegram:vid-b"
        const val SESSION_A = "tvsession000000000000a"
        const val SESSION_B = "tvsession000000000000b"

        const val UNBOUND_COOLDOWN_MS = 5_000L
        const val FAILURE_BACKOFF_MS = 300_000L
        const val SILENT_ENDPOINT_RETRY_MS = 6L * 3_600_000L

        val SCREEN = arrayOf("app", "src", "main", "java", "com", "adulthub", "tv", "ui", "player", "PlayerScreen.kt")
        val MANAGER = arrayOf("app", "src", "main", "java", "com", "adulthub", "tv", "player", "PlayerManager.kt")

        /** The two screen effects that ask, spelled the way the shipped source spells them. */
        val ASK_SITES = arrayOf(
            "val playerManagerState by produceState<PlayerManager?>(null, context, settingsDataStore) {",
            "LaunchedEffect(itemId, readyState?.qualitySessionId) {"
        )
    }

    @Before
    fun setUp() {
        coEvery { api.getPlaybackCapabilities(any()) } coAnswers {
            val asked = firstArg<String?>()
            backend.asked += asked
            backend.answer(asked)
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newController(): TvBufferController = TvBufferController(
        apiProvider = { api },
        sessionProvider = { session },
        scope = scope,
        byteBudgetProvider = { null },
        clock = { now },
        ioDispatcher = dispatcher,
        // The dwell is the client half of the switch `PLAYBACK_BUFFER_HYSTERESIS_ENABLED` names, and it
        // changes no duration here; the reserve this file is about is the one the server states.
        hysteresis = TvBufferHysteresis(clock = { now })
    )

    private fun at(millis: Long) {
        now = millis
    }

    private fun requests(): Int = backend.asked.size

    /**
     * The whole of what the release does to open a film, in the order it does it.
     *
     * [descriptorMs] is how long the playback record takes to resolve: it names the moment the second
     * `PlayerScreen` effect fires with the session the Range requests will carry.
     */
    private suspend fun TestScope.openFilm(
        source: TvBufferController,
        itemId: String,
        sessionId: String,
        descriptorMs: Long
    ) {
        source.notePlaybackScope(itemId, null)
        source.kick()
        at(descriptorMs)
        source.notePlaybackScope(itemId, sessionId)
        source.kick()
        advanceUntilIdle()
        // PlayerManager.prepareAndPlay: the descriptor names the stream, then the rate is noted. The rate is
        // still unknown here — `activeQuality` is cleared above the request — so this ask prices nothing.
        source.noteStreamedScope(itemId, sessionId)
        source.noteSourceBitrate(null)
        advanceUntilIdle()
    }

    @Test
    fun `every shipped ask leaves before the film has a byte in flight`() {
        val screen = SourceContract.text(*SCREEN)
        val manager = SourceContract.text(*MANAGER)

        assertEquals(
            "the screen asks twice per film and never again",
            2,
            SourceContract.occurrences(screen, "bufferWindowSource.kick()")
        )
        // Neither site hands bytes to the player, so neither can be answered for this film: the first runs
        // before the player exists, the second fires on the record that only *names* the session.
        for (header in ASK_SITES) {
            val block = SourceContract.block(screen, header)
            val where = header.take(20)
            assertTrue("'$where...' asks", block.contains("bufferWindowSource.kick()"))
            assertFalse("'$where...' must not also start the stream", block.contains("prepareAndPlay("))
            assertFalse("'$where...' must not reach the player", block.contains("startPlayback("))
        }
        // The player's own ask is the last one, and it is still sent before the source is handed over.
        val prepared = SourceContract.block(manager, "fun prepareAndPlay(")
        val asked = prepared.indexOf("noteActiveBitrate()")
        val streaming = prepared.indexOf("startPlayback(")
        assertTrue("preparation asks", asked >= 0 && streaming >= 0)
        assertTrue("the ask of this playback precedes its first byte", asked < streaming)
        // Nothing on the screen reports readiness either, so no shipped path can be answered as bound.
        assertEquals(0, SourceContract.occurrences(screen, "noteStreamReady("))
    }

    @Test
    fun `a film watched start to finish keeps the profile the viewer chose`() = runTest {
        val source = newController()
        assertFalse("off is the shipped state", source.liveReserveAllowed)

        openFilm(source, FILM_A, SESSION_A, descriptorMs = 2_000L)
        // The second ask lands inside the wait the first one bought, so the film is asked about once and
        // answered for somebody else's stream.
        assertEquals(1, requests())
        assertEquals(listOf<String?>(null), backend.asked)

        // The film has bytes now, and could be asked about - which nothing in the release does.
        backend.serveBytes(FILM_A, SESSION_A, targetSeconds = 45.0)
        // Ten minutes of a film, and the only events the release emits for them: positions, and ready after
        // every rebuffer, which a build without the live reserve does not report.
        at(600_000L)
        assertNull("the bound numbers this film could have earned were never asked for", source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, null))
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertEquals("a whole film costs the capabilities endpoint nothing more", 1, requests())
    }

    @Test
    fun `a slow descriptor still buys no bound answer while the switch is off`() = runTest {
        val source = newController()
        openFilm(source, FILM_A, SESSION_A, descriptorMs = UNBOUND_COOLDOWN_MS + 1_000L)

        // Past the cooldown the session does get asked about, and the backend has no bytes on it yet: the
        // answer says out loud that it describes no film, and the film keeps its profile.
        assertEquals(listOf<String?>(null, SESSION_A), backend.asked)
        assertNull(source.snapshot())

        at(20_000L)
        backend.serveBytes(FILM_A, SESSION_A, targetSeconds = 45.0)
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertEquals(2, requests())
    }

    @Test
    fun `the reserve this film earns sizes the next player and never the running one`() = runTest {
        val source = newController()
        openFilm(source, FILM_A, SESSION_A, descriptorMs = 2_000L)

        at(UNBOUND_COOLDOWN_MS + 1_000L)
        backend.serveBytes(FILM_A, SESSION_A, targetSeconds = 45.0)
        // The one event a shipped build can emit after bytes are in flight: a quality switch the viewer
        // asked for, which is a different byte cost for the same reserve.
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()

        assertEquals(listOf<String?>(null, SESSION_A), backend.asked)
        assertEquals(FILM_A, source.snapshot()!!.itemId)
        assertEquals(true, source.snapshot()!!.bound)
        val window = source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!
        assertEquals(45_000, window.minBufferMs)
        // A reserve is all the advice may move: the first frame and the resume threshold stay the viewer's,
        // so neither a start nor a seek waits on an answer this film only just earned.
        assertEquals(1_000, window.playbackStartMs)
        assertEquals(3_000, window.rebufferMs)
        assertFalse("the running player cannot be revised without the live path", window.liveReserveAllowed)
    }

    @Test
    fun `the reserve of the film left does not follow the viewer into the next`() = runTest {
        val source = newController()
        openFilm(source, FILM_A, SESSION_A, descriptorMs = 2_000L)
        at(UNBOUND_COOLDOWN_MS + 1_000L)
        backend.serveBytes(FILM_A, SESSION_A, targetSeconds = 45.0)
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(45_000, source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS)!!.minBufferMs)

        // Auto-play: the same player pulls the next film under a new session. `PlayerManager.prepareAndPlay`
        // names that stream before it asks, so the film that was just retired cannot be claimed again.
        source.noteStreamedScope(FILM_B, SESSION_B)
        source.noteSourceBitrate(null)
        advanceUntilIdle()

        assertNull("A's 45 s describes A's bytes", source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        // And B is asked about under B's own session, never under the one A's bytes were served on.
        assertEquals(listOf<String?>(null, SESSION_A, SESSION_B), backend.asked)
    }

    @Test
    fun `an unreachable or unreadable answer leaves the profile and costs the film nothing`() = runTest {
        val source = newController()
        openFilm(source, FILM_A, SESSION_A, descriptorMs = 2_000L)
        backend.serveBytes(FILM_A, SESSION_A, targetSeconds = 45.0)

        // Past the five seconds an unbound answer is waited out, so the ask is due and the outcome is the
        // transport's. It leaves through the same `kick` the release calls, and the failure stays inside the
        // attempt: no exception reaches the thread that started the film.
        at(UNBOUND_COOLDOWN_MS + 1_000L)
        backend.failsWith = { IOException("no route to host") }
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals(2, requests())
        assertNull("a dropped packet is not a reason to hand out another film's reserve", source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))

        at(UNBOUND_COOLDOWN_MS + 60_000L)
        // A failure is waited out in minutes, not every tick: the same nudge now buys only the cooldown.
        assertEquals(TvBufferRefresh.SKIPPED_COOLDOWN, source.refreshNow())
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals("inside the backoff nothing new is sent", 2, requests())

        at(FAILURE_BACKOFF_MS + UNBOUND_COOLDOWN_MS + 1_000L)
        // A reserve that arrived as text is the server's own change of type, and the client reinterprets it
        // into nothing: refused, profile unchanged, backoff moved again.
        backend.failsWith = null
        backend.replies = """{"target_buffer_seconds": "forty-five", "reason": "throughput"}"""
        assertEquals(TvBufferRefresh.PAYLOAD_REJECTED, source.refreshNow())
        assertNull(source.snapshot())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertEquals(3, requests())

        at(2 * FAILURE_BACKOFF_MS + UNBOUND_COOLDOWN_MS + 1_000L)
        // An endpoint that answers with no advice object at all is the older server, and it is left alone
        // for hours rather than retried every few minutes for the length of a film.
        backend.replies = "{}"
        assertEquals(TvBufferRefresh.ADVICE_ABSENT, source.refreshNow())
        assertNull(source.windowFor(BufferProfile.STANDARD, EIGHT_MBPS))
        assertEquals(4, requests())

        at(2 * FAILURE_BACKOFF_MS + SILENT_ENDPOINT_RETRY_MS)
        source.noteSourceBitrate(EIGHT_MBPS)
        advanceUntilIdle()
        assertEquals("a server that said no is not asked again mid-film", 4, requests())
    }

    /**
     * The rule the backend this client talks to applies to a capabilities question.
     *
     * Numbers are handed out for a playback session only once a `Range` of that film has opened a window
     * under it; before that the answer is process-wide and flagged `advice_bound: false`, which the client
     * refuses. [failsWith] and [replies] let one test stand in for an offline box and for a server whose
     * advice object arrived in a shape nobody ships.
     */
    private class ShippedBackend(private val json: Json) {
        private companion object {
            /** What 0.8.40 says about a session it has served no bytes on yet. */
            const val GLOBAL_ANSWER =
                """{"target_buffer_seconds": 30.0, "reason": "global_throughput", "advice_scope": "global", "advice_bound": false}"""
        }

        private val served = HashMap<String, Pair<String, Double>>()

        /** Every session the client asked about, in the order it asked. */
        val asked = ArrayList<String?>()

        var failsWith: (() -> Throwable)? = null
        var replies: String? = null

        fun serveBytes(itemId: String, sessionId: String, targetSeconds: Double) {
            served[sessionId] = itemId to targetSeconds
        }

        fun answer(playbackSessionId: String?): PlaybackCapabilitiesDto {
            failsWith?.let { throw it() }
            return payload(replies ?: adviceFor(playbackSessionId))
        }

        /** The advice object this backend states for one session: the process-wide one, or the film's own. */
        private fun adviceFor(playbackSessionId: String?): String {
            val bound = playbackSessionId?.let { served[it] } ?: return GLOBAL_ANSWER
            val (itemId, seconds) = bound
            return """{"target_buffer_seconds": $seconds, "reason": "throughput", "advice_scope": "session",
                       "advice_bound": true, "advice_item_id": "$itemId"}"""
        }

        private fun payload(adaptive: String) = json.decodeFromString(
            PlaybackCapabilitiesDto.serializer(),
            """{"adaptive_buffering": $adaptive}"""
        )
    }
}
