package com.adulthub.tv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the recovery owes a viewer who keeps asking.
 *
 * The retries of a playback and the waits for a link are a budget, and a budget is only real if the
 * hand on the remote cannot outspend it. These cases hold the coordinator to that: a play gesture
 * buys one ask and nothing more, the ask carries where the viewer actually stopped and the session it
 * belongs to, a swap of the source retires the wait it was made for, a film that dies after a second
 * of picture cannot spend the budget of a whole evening, and a film the viewer left stays left even
 * when the link returns inside the window the recovery was already sitting in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRecoveryBudgetTest {

    @Test
    fun `a viewer who keeps pressing play cannot outspend the budget of the playback`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ -> null }
            coordinator.onNewMedia(target(positionMs = 42_000L))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)

            // The three network credits are the whole of what gestures can buy, and each of them fails.
            repeat(3) {
                coordinator.onPaused()
                assertTrue("a pause with an armed wait owes the viewer one ask", coordinator.onResumedWhenIdle())
                runCurrent()
            }
            assertEquals(6, events.resolveCalls.size)
            assertEquals(4, events.refreshFailures.size)

            repeat(4) {
                coordinator.onPaused()
                coordinator.onResumedWhenIdle()
                runCurrent()
            }
            assertEquals("a repeated gesture is not a way back to the resolver", 6, events.resolveCalls.size)
            assertEquals("the failure is what a spent budget reports", 8, events.refreshFailures.size)
            assertTrue(events.startedTargets.isEmpty())
            advanceTimeBy(600_000L)
            runCurrent()
            assertEquals(6, events.resolveCalls.size)
        }
    }

    @Test
    fun `the gesture that brings a film back asks for where the viewer stopped and keeps the session`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/gesture.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 40_000L, sid = "sid-gesture"))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            // The seek the viewer made while the film was paused is the position the ask must carry.
            coordinator.updatePosition(333_000L)
            coordinator.onPaused()
            allowRefresh = true

            assertTrue(coordinator.onResumedWhenIdle())
            runCurrent()
            val resumed = events.startedTargets.single().second
            assertEquals("https://resolver.example/gesture.mp4", resumed.streamUrl)
            assertEquals(333_000L, resumed.positionMs)
            assertEquals("sid-gesture", resumed.headers["X-Playback-Session-Id"])
            assertEquals(4, events.resolveCalls.size)
            assertEquals(333_000L, events.resolveCalls.last().third)
        }
    }

    @Test
    fun `a quality swap retires the wait for the network and the recovery asks for the swapped address`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/after-swap.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 20_000L, sid = "sid-swap"))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertTrue(coordinator.isWaitingForNetwork)

            // The viewer swaps the source, so the wait for the old one is over before it paid anything.
            coordinator.onQualitySwitchStarted()
            assertFalse(coordinator.isWaitingForNetwork)
            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals("the swap owns the next ask, not the network", 3, events.resolveCalls.size)
            assertTrue(events.startedTargets.isEmpty())

            // The swapped address is the one a later recovery falls back to and reports.
            coordinator.onQualityStreamUpdated("https://resolver.example/720p.mp4")
            assertFalse("the retries of this film are spent, so only the wait is left", coordinator.onPlaybackError(isTransient = true))
            assertTrue(coordinator.isWaitingForNetwork)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(4, events.resolveCalls.size)
            val started = events.startedTargets.single().second
            assertEquals("https://resolver.example/after-swap.mp4", started.streamUrl)
            assertEquals(20_000L, started.positionMs)
            assertEquals("sid-swap", started.headers["X-Playback-Session-Id"])
        }
    }

    @Test
    fun `a stop in the settle window never starts the film the viewer left`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/next.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 15_000L))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            connectivity.goOnline()
            advanceTimeBy(500L)
            runCurrent()
            coordinator.onStopOrRelease()
            assertFalse(coordinator.isWaitingForNetwork)
            advanceTimeBy(600_000L)
            runCurrent()
            assertTrue("a retired playback must not start a film", events.startedTargets.isEmpty())
            assertEquals(3, events.resolveCalls.size)

            // What the retired film never spent is there for the film that follows it.
            coordinator.onNewMedia(target(positionMs = 8_000L, sid = "sid-next"))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(6, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)
            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            val started = events.startedTargets.single().second
            assertEquals("https://resolver.example/next.mp4", started.streamUrl)
            assertEquals(8_000L, started.positionMs)
            assertEquals("sid-next", started.headers["X-Playback-Session-Id"])
        }
    }

    /**
     * The loop the television fell into on a high bitrate film seeked to 45 minutes.
     *
     * The stream does not throw a fatal error there: it delivers a second of picture, runs dry, and
     * throws again. Every one of those bursts is playing time the old budget counted towards its own
     * refund, so the three automatic asks were handed back before the fourth failure arrived, and the
     * resolver was asked once per burst for as long as the film kept dying. The bound has to hold
     * against a stream that dies in instalments, and what the asks do carry - the position and the
     * session - has to survive them.
     */
    @Test
    fun `a film that dies after a second of picture stops asking once its attempts are spent`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = true)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                "https://resolver.example/again.mp4"
            }
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-45min"))

            var now = 0L
            var accepted = 0
            repeat(12) {
                if (coordinator.onPlaybackError(isTransient = true)) accepted += 1
                advanceTimeBy(5_000L)
                runCurrent()
                // The ask succeeded, so the film reaches ready and runs for a dozen seconds of picture.
                coordinator.onStreamReady()
                repeat(12) {
                    now += 1_000L
                    coordinator.trackPlayback(now, watching = true)
                }
            }

            assertEquals("only the three automatic asks may be spent", 3, accepted)
            assertEquals(3, events.resolveCalls.size)
            assertEquals(
                "every ask carried where the viewer was and the session it belonged to",
                3,
                events.startedTargets.count {
                    it.second.positionMs == 2_700_000L &&
                        it.second.headers["X-Playback-Session-Id"] == "sid-45min"
                }
            )

            // A further failure with nothing spent is only the wait for a link that never left.
            assertFalse(coordinator.onPlaybackError(isTransient = true))
            assertTrue(coordinator.isWaitingForNetwork)
            advanceTimeBy(600_000L)
            runCurrent()
            assertEquals("the spent budget stays spent", 3, events.resolveCalls.size)
        }
    }

    @Test
    fun `a link that came back while the last ask was on its way still hands the film back`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var urlSeq = 0
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                urlSeq += 1
                // Only the ask the recovery makes is answered, so the race is the one being tested.
                if (urlSeq <= 3) null else "https://resolver.example/returned-$urlSeq.mp4"
            }
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-return"))

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(1_000L)
            runCurrent()
            advanceTimeBy(2_000L)
            runCurrent()

            // The link returns between the second ask and the third, so the third one is made on a
            // connection that is already up again.
            connectivity.goOnline()
            runCurrent()
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(4, events.resolveCalls.size)
            assertEquals("the return that already happened is still a return", 1, events.startedTargets.size)
            val recovered = events.startedTargets.single().second
            assertEquals("https://resolver.example/returned-4.mp4", recovered.streamUrl)
            assertEquals(2_700_000L, recovered.positionMs)
            assertEquals("sid-return", recovered.headers["X-Playback-Session-Id"])
            assertFalse(coordinator.isWaitingForNetwork)
        }
    }

    @Test
    fun `the epoch moves only for a network this observer lost or handed over`() {
        val offline = NetworkEpochTracker(initialOnline = false)
        assertEquals(PlaybackConnectivitySource.State(online = false, networkEpoch = 0L), offline.snapshot())
        // A loss of a link nobody was watching is not an outage the observer may end on its own.
        assertEquals(PlaybackConnectivitySource.State(online = false, networkEpoch = 0L), offline.onLost("wifi-other"))
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 1L), offline.onAvailable("wifi-1"))
        repeat(2) {
            assertEquals("retiring an already dead link spends nothing", PlaybackConnectivitySource.State(online = false, networkEpoch = 1L), offline.onUnavailable())
        }
        // A handover is a new link even when the box stayed the same.
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 2L), offline.onAvailable("eth-1"))
        assertEquals(
            "the stale loss of the previous link is ignored",
            PlaybackConnectivitySource.State(online = true, networkEpoch = 2L),
            offline.onLost("wifi-1")
        )
    }
}
