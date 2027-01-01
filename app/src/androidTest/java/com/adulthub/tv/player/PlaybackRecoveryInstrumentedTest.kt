package com.adulthub.tv.player

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bounded recovery, on the looper it actually runs on.
 *
 * The JVM lane drives the same state machine with a scheduler that hands out time on request, which is
 * the only way to see a race between an ask and a link. What a device adds is the other half of the
 * pairing: the coordinator is launched by a player onto the main looper, and an ask that never gets a
 * frame there is a film that never comes back, however sound its budget is on paper. These cases watch
 * the loop run for real - that a film which dies after a second of picture stops being re-asked, that a
 * film which never holds its picture keeps its budget spent, that the ask of a film the viewer left is
 * cancelled rather than delivered, and that a link which returns hands the playback back with its
 * position and its session, whether it came back before the run spent its attempts or while they were
 * still being made, and that the returns of a flapping link together with the presses of play still
 * cannot outspend the credits those two share.
 *
 * What this lane cannot cover is the player itself: no ExoPlayer, no media item and no seek is started
 * here, since a box in CI has neither a stream to fetch nor an account to fetch it with, and nothing here
 * touches the network - the resolver is a counting function and the link a value somebody hands in. The
 * wiring from the player to this coordinator is pinned on the shipped text by PlaybackRecoveryWiringTest.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackRecoveryInstrumentedTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** A link the test moves by hand, since a box cannot be unplugged from inside a test. */
    private class HandConnectivity(online: Boolean, epoch: Long = 0L) : PlaybackConnectivitySource {
        private val flow = MutableStateFlow(PlaybackConnectivitySource.State(online = online, networkEpoch = epoch))
        override val state: StateFlow<PlaybackConnectivitySource.State> = flow.asStateFlow()

        fun goOnline() {
            flow.value = PlaybackConnectivitySource.State(online = true, networkEpoch = flow.value.networkEpoch + 1L)
        }

        fun goOffline() {
            flow.value = flow.value.copy(online = false)
        }

        override fun release() = Unit
    }

    /** The recording halves of one coordinator: what was asked, what was started, what was reported. */
    private class Harness(resolve: suspend (String, Long) -> String?) {
        val startedTargets = CopyOnWriteArrayList<PlaybackRecoveryCoordinator.Target>()
        val askedPositions = CopyOnWriteArrayList<Long>()
        val refreshFailures = AtomicInteger()
        val retryStatuses = AtomicInteger()
        val connectivity = HandConnectivity(online = true)

        /** The resolver the coordinator is allowed to call, with the asks of it recorded. */
        val resolving: suspend (String, Long) -> String? = { itemId, positionMs ->
            askedPositions += positionMs
            resolve(itemId, positionMs)
        }

        val listener: PlaybackRecoveryCoordinator.Listener = object : PlaybackRecoveryCoordinator.Listener {
            override fun onRetryStatus(attempt: Int, maxAttempts: Int) {
                retryStatuses.incrementAndGet()
            }

            override fun onClearRetryStatus() = Unit

            override fun onStartPlayback(target: PlaybackRecoveryCoordinator.Target) {
                startedTargets += target
            }

            override fun onRefreshFailed(target: PlaybackRecoveryCoordinator.Target) {
                refreshFailures.incrementAndGet()
            }
        }
    }

    private fun newCoordinator(
        harness: Harness,
        retryDelayMs: Long = 0L
    ): PlaybackRecoveryCoordinator = PlaybackRecoveryCoordinator(
        scope = scope,
        connectivitySource = harness.connectivity,
        dispatcher = Dispatchers.Main,
        config = PlaybackRecoveryCoordinator.Config(
            enableNetworkRecovery = true,
            maxAutomaticRetries = 3,
            stablePlaybackMs = 30_000L,
            maxNetworkRecoveries = 3,
            // The settle window waits for a link and not for the looper; the JVM lane holds the shipped
            // figure, and this lane is about a step that gets a frame at all.
            networkSettleDelayMs = 0L
        ),
        retryDelayProvider = { retryDelayMs },
        resolveStreamUrl = harness.resolving,
        isPlaybackIntended = { true },
        listener = harness.listener
    )

    private fun targetAt(positionMs: Long, sid: String) = PlaybackRecoveryCoordinator.Target(
        itemId = "movie-1",
        streamUrl = "https://resolver.example/expired.mp4",
        title = "Scene",
        headers = mapOf("Authorization" to "Bearer token", "X-Playback-Session-Id" to sid),
        positionMs = positionMs
    )

    /** Watches a condition from the instrumentation thread, so the looper under test stays free. */
    private fun awaitUntil(label: String, timeoutMs: Long = 4_000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        fail(label)
    }

    private fun assertStable(label: String, quietMs: Long = 600L, count: () -> Int) {
        val first = count()
        val deadline = SystemClock.elapsedRealtime() + quietMs
        while (SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20L)
            assertEquals(label, first, count())
        }
    }

    /** Reads the coordinator's own verdict on the thread that owns it. */
    private fun waitingForNetwork(coordinator: PlaybackRecoveryCoordinator): Boolean {
        val holder = arrayOfNulls<Boolean>(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { holder[0] = coordinator.isWaitingForNetwork }
        return holder[0] == true
    }

    @Test
    fun aFilmThatDiesAfterASecondOfPictureStopsBeingReasked() {
        val harness = Harness { _, _ -> "https://resolver.example/again.mp4" }
        val coordinator = newCoordinator(harness)
        // Where a viewer parked 45 minutes into a high bitrate film.
        coordinator.onNewMedia(targetAt(positionMs = 2_700_000L, sid = "sid-45min"))

        var now = 0L
        var accepted = 0
        repeat(12) {
            if (coordinator.onPlaybackError(isTransient = true)) {
                accepted += 1
                // The ask runs, the film reaches ready, and holds for a dozen seconds of picture.
                awaitUntil("ask number $accepted was made") { harness.askedPositions.size >= accepted }
                awaitUntil("the film was handed back on attempt $accepted") { harness.startedTargets.size >= accepted }
            }
            coordinator.onStreamReady()
            // The report described a second of picture before the next death; a dozen is fed here
            // instead, which is more credit than the symptom gives the film and still short of the
            // thirty seconds a refund asks for.
            repeat(12) {
                now += 1_000L
                coordinator.trackPlayback(now, watching = true)
            }
        }
        assertStable("a dying stream cannot buy its asks back") { harness.askedPositions.size }

        assertEquals("only the three automatic asks may be spent", 3, accepted)
        assertEquals(3, harness.askedPositions.size)
        assertEquals(3, harness.startedTargets.size)
        assertEquals("the viewer saw three retries and no more", 3, harness.retryStatuses.get())
        for (asked in harness.askedPositions) {
            assertEquals("a retry asks for where the viewer stopped", 2_700_000L, asked)
        }
        for (started in harness.startedTargets) {
            assertEquals(2_700_000L, started.positionMs)
            assertEquals("sid-45min", started.headers["X-Playback-Session-Id"])
        }

        assertFalse(coordinator.onPlaybackError(isTransient = true))
        awaitUntil("what is left is the wait for a link") { waitingForNetwork(coordinator) }
        assertStable("the spent budget stays spent") { harness.askedPositions.size }
    }

    @Test
    fun theAskOfAFilmTheViewerLeftIsNeverDelivered() {
        val harness = Harness { _, _ ->
            delay(ANSWER_DELAY_MS)
            "https://resolver.example/too-late.mp4"
        }
        val coordinator = newCoordinator(harness)
        coordinator.onNewMedia(targetAt(positionMs = 40_000L, sid = "sid-old"))
        assertTrue(coordinator.onPlaybackError(isTransient = true))

        // The viewer picks another film while the address of the first one is still being asked for.
        awaitUntil("the ask of the old film is on its way") { harness.askedPositions.isNotEmpty() }
        coordinator.onNewMedia(targetAt(positionMs = 90_000L, sid = "sid-new"))
        assertFalse("a retired playback waits for nothing", waitingForNetwork(coordinator))

        SystemClock.sleep(ANSWER_DELAY_MS + 400L)
        assertTrue("a cancelled generation must not start the film it was asked for", harness.startedTargets.isEmpty())
        assertEquals("the ask of the old film was the only one it ever made", 1, harness.askedPositions.size)

        // The film that is wanted now gets its own bounded run, on its own session.
        assertTrue(coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the new film is handed back") { harness.startedTargets.isNotEmpty() }
        val started = harness.startedTargets.single()
        assertEquals(90_000L, started.positionMs)
        assertEquals("sid-new", started.headers["X-Playback-Session-Id"])
    }

    @Test
    fun aLinkThatReturnsHandsBackAPlaybackThatSpentItsAttempts() {
        var carriesInternet = false
        val harness = Harness { _, _ ->
            if (carriesInternet) "https://resolver.example/returned.mp4" else null
        }
        harness.connectivity.goOffline()
        val coordinator = newCoordinator(harness)
        coordinator.onNewMedia(targetAt(positionMs = 2_700_000L, sid = "sid-return"))

        // One failure spends the whole automatic run when every ask comes back empty.
        assertTrue(coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the three asks ran") { harness.askedPositions.size >= 3 }
        awaitUntil("the playback is waiting for its link") { waitingForNetwork(coordinator) }
        assertTrue(harness.startedTargets.isEmpty())
        assertEquals("an exhausted budget reports the failure", 1, harness.refreshFailures.get())

        carriesInternet = true
        harness.connectivity.goOnline()
        assertEquals("a handover is the return the wait was armed for", 1L, harness.connectivity.state.value.networkEpoch)
        awaitUntil("the return that already happened is still a return") { harness.startedTargets.isNotEmpty() }

        val recovered = harness.startedTargets.single()
        assertEquals("https://resolver.example/returned.mp4", recovered.streamUrl)
        assertEquals(2_700_000L, recovered.positionMs)
        assertEquals("sid-return", recovered.headers["X-Playback-Session-Id"])
        assertFalse(waitingForNetwork(coordinator))
    }

    /**
     * The cadence the box showed, on the thread the player reports it on.
     *
     * A rebuffer never reaches the coordinator as a failure: the manager stops the poll that was
     * crediting the picture, and a moment later it starts again. That is the one shape of the symptom
     * with no exception in it, so it is the shape a budget that only listens for failures can leak.
     */
    @Test
    fun aFilmThatNeverHoldsItsPictureKeepsItsBudgetSpent() {
        val harness = Harness { _, _ -> "https://resolver.example/again.mp4" }
        val coordinator = newCoordinator(harness)
        coordinator.onNewMedia(targetAt(positionMs = 2_700_000L, sid = "sid-45min"))

        // The three automatic asks, each of them answered.
        repeat(3) { attempt ->
            assertTrue("ask ${attempt + 1} was accepted", coordinator.onPlaybackError(isTransient = true))
            awaitUntil("ask ${attempt + 1} ran") { harness.askedPositions.size >= attempt + 1 }
            awaitUntil("the film was handed back on ask ${attempt + 1}") { harness.startedTargets.size >= attempt + 1 }
            coordinator.onStreamReady()
        }
        assertEquals(3, harness.askedPositions.size)

        // Forty seconds of picture in one second bursts, with the poll stopping between every two of
        // them - a minute of wall clock, and not one stretch the viewer would call stable.
        var now = 0L
        repeat(40) {
            repeat(2) {
                now += 1_000L
                coordinator.trackPlayback(now, watching = true)
            }
            now += 500L
            coordinator.stopTrackingPlayback()
        }

        assertFalse(
            "a minute of one second bursts refunded the attempts",
            coordinator.onPlaybackError(isTransient = true)
        )
        awaitUntil("what is left is the wait for a link") { waitingForNetwork(coordinator) }
        assertStable("and no second round of asks followed it", quietMs = 900L) { harness.askedPositions.size }
        assertEquals(3, harness.askedPositions.size)
    }

    /**
     * A link that came back in the middle of the run is the return the run is owed.
     *
     * The moment at ready between two deaths is the symptom rather than the end of it, so it cannot
     * retire the epoch the wait arms on - if it did, the viewer of a dying film would have to drop the
     * connection a second time before the recovery asked again.
     */
    @Test
    fun aLinkThatReturnedDuringTheAsksStillHandsTheSpentFilmBack() {
        var asks = 0
        val harness = Harness { _, _ ->
            asks += 1
            // The second ask lands on the link that came back, the third is the server still refusing
            // the film, and the fourth is the recovery this run is owed.
            if (asks == 2 || asks == 4) "https://resolver.example/ask-$asks.mp4" else null
        }
        harness.connectivity.goOffline()
        // An ask that is still waiting is the only way a test can move the link between two of them.
        val coordinator = newCoordinator(harness, retryDelayMs = SLOW_RETRY_DELAY_MS)
        coordinator.onNewMedia(targetAt(positionMs = 2_700_000L, sid = "sid-45min"))

        assertTrue(coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the first ask was made on the link that was down") { harness.askedPositions.isNotEmpty() }

        harness.connectivity.goOnline()
        awaitUntil("the ask made after the return handed the film back") { harness.startedTargets.size >= 1 }
        assertEquals("https://resolver.example/ask-2.mp4", harness.startedTargets.single().streamUrl)
        assertEquals(2, harness.askedPositions.size)

        // A moment at ready and a second of picture, which is not yet a stable playback.
        coordinator.onStreamReady()
        coordinator.trackPlayback(1_000L, watching = true)
        coordinator.trackPlayback(2_000L, watching = true)

        assertTrue("the run still has an attempt left to spend", coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the return that already happened is still a return") { harness.startedTargets.size >= 2 }
        assertStable("one bounded ask is the whole of the wait", quietMs = 1_200L) { harness.askedPositions.size }

        assertEquals("the ask the spent run made and the recovery are all of it", 4, harness.askedPositions.size)
        val recovered = harness.startedTargets.last()
        assertEquals("https://resolver.example/ask-4.mp4", recovered.streamUrl)
        assertEquals(2_700_000L, recovered.positionMs)
        assertEquals("sid-45min", recovered.headers["X-Playback-Session-Id"])
        assertFalse("a film that was handed back waits for nothing", waitingForNetwork(coordinator))
    }

    /**
     * The bound, read from the side of the remote: one flap of the link is one ask, and a play button is not.
     *
     * A link that comes and goes is the only way a film is handed back more than three times, and the
     * only part of the 45 minute report a viewer can describe without a trace. Both of the hands that
     * reach it - the return of the link and the press of play - draw on the same three credits, so the
     * pair of them cannot get past a sixth ask however long the evening lasts.
     */
    @Test
    fun aFlappingLinkAndARestlessViewerCannotReachASeventhAsk() {
        var carriesInternet = false
        val harness = Harness { _, _ ->
            if (carriesInternet) "https://resolver.example/flap.mp4" else null
        }
        harness.connectivity.goOffline()
        val coordinator = newCoordinator(harness)
        coordinator.onNewMedia(targetAt(positionMs = 2_700_000L, sid = "sid-flap"))

        assertTrue(coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the three automatic asks ran") { harness.askedPositions.size >= 3 }
        awaitUntil("the spent film waits for its link") { waitingForNetwork(coordinator) }
        assertEquals(3, harness.askedPositions.size)
        assertTrue(harness.startedTargets.isEmpty())

        carriesInternet = true
        harness.connectivity.goOnline()
        awaitUntil("the return was asked for") { harness.askedPositions.size >= 4 }
        assertEquals("one flap of the link is one ask", 4, harness.askedPositions.size)
        awaitUntil("the film came back on it") { harness.startedTargets.isNotEmpty() }
        assertFalse(waitingForNetwork(coordinator))

        // Three presses of play, on the very link the recovery already asked on. Two of them still have
        // a credit to spend, the third has nothing left and can only report the failure.
        for (press in 1..3) {
            coordinator.onPaused()
            assertTrue("the box takes the gesture", coordinator.onResumedWhenIdle())
            awaitUntil("gesture $press settled") { harness.askedPositions.size >= minOf(4 + press, 6) }
            assertEquals("gesture $press asked once", minOf(4 + press, 6), harness.askedPositions.size)
        }
        awaitUntil("the spent gesture reported the failure") { harness.refreshFailures.get() >= 2 }
        assertStable("a spent budget is a spent budget") { harness.askedPositions.size }

        for (asked in harness.askedPositions) {
            assertEquals("every ask carries the seek the viewer made", 2_700_000L, asked)
        }
        for (started in harness.startedTargets) {
            assertEquals(2_700_000L, started.positionMs)
            assertEquals("sid-flap", started.headers["X-Playback-Session-Id"])
        }

        // A link that drops and returns again is still not a budget, and neither is another hour of it.
        harness.connectivity.goOffline()
        harness.connectivity.goOnline()
        assertFalse(coordinator.onPlaybackError(isTransient = true))
        assertFalse("nothing is left to wait for", waitingForNetwork(coordinator))
        assertStable("the flap that followed was worth nothing", quietMs = 1_500L) { harness.askedPositions.size }

        // What does reopen it is the one thing the symptom never contained: picture that holds.
        var now = 0L
        repeat(31) {
            now += 1_000L
            coordinator.trackPlayback(now, watching = true)
        }
        assertTrue("half a minute of picture buys the run back", coordinator.onPlaybackError(isTransient = true))
        awaitUntil("the bought run asks") { harness.askedPositions.size >= 7 }
        assertEquals(7, harness.askedPositions.size)
    }

    private companion object {
        const val ANSWER_DELAY_MS = 700L

        /** Long enough that the instrument thread can move the link between two asks of one run. */
        const val SLOW_RETRY_DELAY_MS = 800L
    }
}
