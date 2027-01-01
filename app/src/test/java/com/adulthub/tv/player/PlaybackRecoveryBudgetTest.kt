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
 * when the link returns inside the window the recovery was already sitting in. The last case walks all
 * of those hands at once, in the order an evening actually mixes them.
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
                // The ask succeeded, so the film reaches ready. The report described a second of
                // picture before the next death; a dozen is fed here instead, which is more credit
                // than the symptom gives and still short of the thirty seconds a refund asks for.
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

    /**
     * The same loop reached without a single failure being thrown.
     *
     * On the shipped path a rebuffer does not report anything to the coordinator: the player stops
     * showing pictures, [PlayerManager] stops the poll that was crediting them, and a moment later the
     * film is playing again. Forty of those bursts are more wall clock than the threshold of a stable
     * playback, and none of them a playback the viewer would call stable - so none of them may hand the
     * three asks back.
     */
    @Test
    fun `a film that only ever holds a second of picture keeps its budget spent`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ -> null }
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-45min"))

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)

            // The shipped cadence: two polls of ready picture, then the break that stops the poll.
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
            advanceTimeBy(600_000L)
            runCurrent()
            assertEquals("and no second round of asks followed it", 3, events.resolveCalls.size)
        }
    }

    /**
     * A link that came back in the middle of the automatic run is the return that run is owed.
     *
     * The ask that landed on it does hand the film back, and a film that reaches ready for a moment
     * before it dies again has not closed the run - that moment is the symptom this recovery exists
     * for. Retiring the epoch of the run on reaching ready arms the wait against a link that already
     * returned, so the viewer has to drop the connection a second time to be handed the film back.
     */
    @Test
    fun `a link that came back during the automatic asks still hands the spent film back`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var asks = 0
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                asks += 1
                // The second ask lands on the link that came back, the third is the server still
                // refusing the film, and the fourth is the recovery this run is owed.
                if (asks == 2 || asks == 4) "https://resolver.example/ask-$asks.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-45min"))

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals("the first ask still found the link down", 1, events.resolveCalls.size)

            connectivity.goOnline()
            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(2, events.resolveCalls.size)
            assertEquals("the ask made on the returned link handed the film back", 1, events.startedTargets.size)

            // A moment at ready is not a stable playback, so this is still the same run of failures.
            coordinator.onStreamReady()
            repeat(11) { coordinator.trackPlayback(it.toLong() * 1_000L, watching = true) }

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals("the return that already happened is still a return", 4, events.resolveCalls.size)
            assertEquals(2, events.startedTargets.size)
            assertEquals("https://resolver.example/ask-4.mp4", events.startedTargets.last().second.streamUrl)
            assertEquals(2_700_000L, events.startedTargets.last().second.positionMs)
            assertEquals("sid-45min", events.startedTargets.last().second.headers["X-Playback-Session-Id"])
            assertFalse(coordinator.isWaitingForNetwork)

            advanceTimeBy(600_000L)
            runCurrent()
            assertEquals("and one bounded ask is the whole of it", 4, events.resolveCalls.size)
        }
    }

    /**
     * The play gesture spends the link it is made on.
     *
     * A viewer who presses play after the link came back is asking with that link, and a film that dies
     * again before it ever reached ready has not found a newer outage. Waiting on the epoch the run
     * started with would hand that same return a second ask, so one flap of a link buys more than the
     * one recovery the credit is meant for.
     */
    @Test
    fun `a play gesture that already used the returned link does not buy a second ask on it`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var asks = 0
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                asks += 1
                // The automatic run never gets an address; the gesture does, and the film behind it dies
                // before the player is ready. A newer link is answered too.
                if (asks == 4 || asks == 5) "https://resolver.example/ask-$asks.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-gesture"))

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(coordinator.isWaitingForNetwork)

            // The link returns while the film is paused, and the gesture is what asks on it.
            coordinator.onPaused()
            connectivity.goOnline()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals("a paused film is handed nothing", 3, events.resolveCalls.size)

            assertTrue(coordinator.onResumedWhenIdle())
            runCurrent()
            assertEquals("the gesture asked on the link that came back", 4, events.resolveCalls.size)
            assertEquals(1, events.startedTargets.size)

            // That address dies before the player is ever ready, on the same link.
            assertFalse(coordinator.onPlaybackError(isTransient = true))
            assertTrue(coordinator.isWaitingForNetwork)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals("the return the gesture used owes this run nothing more", 4, events.resolveCalls.size)
            assertEquals(1, events.startedTargets.size)

            // A link that really is newer still brings the film back.
            connectivity.goOffline()
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(5, events.resolveCalls.size)
            assertEquals(2, events.startedTargets.size)
            assertEquals("https://resolver.example/ask-5.mp4", events.startedTargets.last().second.streamUrl)
        }
    }

    /**
     * The reported evening, walked at once: dying picture, a link that comes and goes, a remote that is
     * pressed. Each of the three has its own case above; what the reporter saw was all of them together,
     * and a budget that holds one at a time can still be picked by the hand that knows to mix them.
     */
    @Test
    fun `an hour of the reported cadence ends at six asks and stays there`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                "https://resolver.example/again.mp4"
            }
            // Where a viewer parked 45 minutes into a film that will not hold it.
            coordinator.onNewMedia(target(positionMs = 2_700_000L, sid = "sid-hour"))

            // A second of picture, a rebuffer, a death, thirty times over. None of that stretch is
            // uninterrupted, so none of it is ever paid back as an ask.
            var now = 0L
            repeat(30) {
                coordinator.onPlaybackError(isTransient = true)
                repeat(2) {
                    now += 1_000L
                    coordinator.trackPlayback(now, watching = true)
                }
                coordinator.stopTrackingPlayback()
                advanceTimeBy(10_000L)
                runCurrent()
            }
            assertEquals("the three automatic asks are the whole of the run", 3, events.resolveCalls.size)
            assertEquals("and each of them did hand the film back", 3, events.startedTargets.size)

            // Four returns of the link, which is four chances at the three credits the gestures spend on.
            for (flap in 1..4) {
                assertFalse("the run is spent from here on", coordinator.onPlaybackError(isTransient = true))
                advanceTimeBy(2_000L)
                runCurrent()
                connectivity.goOnline()
                advanceTimeBy(2_000L)
                runCurrent()
                assertEquals("return $flap of the link", minOf(3 + flap, 6), events.resolveCalls.size)
            }

            repeat(6) {
                coordinator.onPaused()
                coordinator.onResumedWhenIdle()
                runCurrent()
            }
            assertEquals("a gesture on a spent budget is a report and not an ask", 6, events.resolveCalls.size)

            // A swapped source, an hour of the same cadence, and nothing that reopened it on its own.
            coordinator.onQualitySwitchStarted()
            assertFalse(coordinator.isWaitingForNetwork)
            assertFalse(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(3_600_000L)
            runCurrent()
            assertEquals("the bound held for as long as the viewer watched", 6, events.resolveCalls.size)
            for (ask in events.resolveCalls) {
                assertEquals("every ask of the hour carries the seek of the viewer", 2_700_000L, ask.third)
            }

            // What does reopen the budget is the one thing the symptom never contained: picture that holds.
            repeat(31) {
                now += 1_000L
                coordinator.trackPlayback(now, watching = true)
            }
            assertTrue("half a minute of picture buys the run back", coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(7, events.resolveCalls.size)
        }
    }
}
