package com.adulthub.tv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRecoveryCoordinatorTest {

    private class FakeConnectivitySource(
        initialOnline: Boolean = true,
        initialEpoch: Long = 0L
    ) : PlaybackConnectivitySource {
        private val _state = MutableStateFlow(
            PlaybackConnectivitySource.State(online = initialOnline, networkEpoch = initialEpoch)
        )
        override val state: StateFlow<PlaybackConnectivitySource.State> = _state.asStateFlow()

        fun goOffline() {
            val current = _state.value
            _state.value = current.copy(online = false)
        }

        fun goOnline() {
            val current = _state.value
            _state.value = PlaybackConnectivitySource.State(
                online = true,
                networkEpoch = current.networkEpoch + 1L
            )
        }
    }

    private data class RecordedEvents(
        val retryStatuses: MutableList<Pair<Int, Int>> = mutableListOf(),
        val startedTargets: MutableList<Pair<Long, PlaybackRecoveryCoordinator.Target>> = mutableListOf(),
        val refreshFailures: MutableList<PlaybackRecoveryCoordinator.Target> = mutableListOf(),
        val resolveCalls: MutableList<Triple<Long, String, Long>> = mutableListOf()
    )

    private fun TestScope.newCoordinator(
        dispatcher: CoroutineDispatcher,
        connectivity: FakeConnectivitySource,
        events: RecordedEvents,
        enableNetworkRecovery: Boolean = true,
        isPlaybackIntended: () -> Boolean = { true },
        resolveStreamUrl: suspend (String, Long) -> String?
    ): PlaybackRecoveryCoordinator = PlaybackRecoveryCoordinator(
        scope = backgroundScope,
        connectivitySource = connectivity,
        dispatcher = dispatcher,
        config = PlaybackRecoveryCoordinator.Config(
            enableNetworkRecovery = enableNetworkRecovery,
            maxAutomaticRetries = 3,
            stablePlaybackMs = 30_000L,
            maxNetworkRecoveries = 3,
            networkSettleDelayMs = 1_000L
        ),
        resolveStreamUrl = { itemId, positionMs ->
            events.resolveCalls += Triple(testScheduler.currentTime, itemId, positionMs)
            resolveStreamUrl(itemId, positionMs)
        },
        isPlaybackIntended = isPlaybackIntended,
        listener = object : PlaybackRecoveryCoordinator.Listener {
            override fun onRetryStatus(attempt: Int, maxAttempts: Int) {
                events.retryStatuses += attempt to maxAttempts
            }

            override fun onClearRetryStatus() = Unit

            override fun onStartPlayback(target: PlaybackRecoveryCoordinator.Target) {
                events.startedTargets += testScheduler.currentTime to target
            }

            override fun onRefreshFailed(target: PlaybackRecoveryCoordinator.Target) {
                events.refreshFailures += target
            }
        }
    )

    private fun target(
        itemId: String = "movie-1",
        url: String = "https://resolver.example/expired.mp4",
        sid: String = "sid-tv-1",
        positionMs: Long = 125_000L
    ) = PlaybackRecoveryCoordinator.Target(
        itemId = itemId,
        streamUrl = url,
        title = "Scene",
        headers = mapOf(
            "Authorization" to "Bearer token",
            "X-Playback-Session-Id" to sid
        ),
        positionMs = positionMs
    )

    @Test
    fun `network epoch tracker ignores initial callback and advances only on reconnect or handover`() {
        val tracker = NetworkEpochTracker(initialOnline = true, initialNetwork = "wifi-1")
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 0L), tracker.snapshot())

        // Initial registration callback for the already-active network is not a transition.
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 0L), tracker.onAvailable("wifi-1"))

        assertEquals(PlaybackConnectivitySource.State(online = false, networkEpoch = 0L), tracker.onLost("wifi-1"))
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 1L), tracker.onAvailable("wifi-1"))

        // Direct handover without onLost advances epoch; stale onLost for old network is ignored.
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 2L), tracker.onAvailable("eth-1"))
        assertEquals(PlaybackConnectivitySource.State(online = true, networkEpoch = 2L), tracker.onLost("wifi-1"))
    }

    @Test
    fun `retries continue through remaining attempts when url refresh fails during outage`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = true)
            val events = RecordedEvents()
            var refreshAttempt = 0
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                refreshAttempt += 1
                if (refreshAttempt < 3) null else "https://resolver.example/fresh-3.mp4"
            }
            coordinator.onNewMedia(target(positionMs = 60_000L))
            connectivity.goOffline()

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            runCurrent()
            assertEquals(listOf(1 to 3), events.retryStatuses)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, events.resolveCalls.size)
            assertEquals(listOf(1 to 3, 2 to 3), events.retryStatuses)

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(2, events.resolveCalls.size)
            assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), events.retryStatuses)

            connectivity.goOnline()
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertEquals(1, events.startedTargets.size)
            val (startedAt, startedTarget) = events.startedTargets.single()
            assertEquals(7_000L, startedAt)
            assertEquals("https://resolver.example/fresh-3.mp4", startedTarget.streamUrl)
            assertEquals(60_000L, startedTarget.positionMs)
            assertEquals("sid-tv-1", startedTarget.headers["X-Playback-Session-Id"])
        }
    }

    @Test
    fun `exhausted retries recover from last position with fresh url and preserved sid when network returns`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = true)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/recovered.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 125_000L, sid = "sid-keep-me"))
            connectivity.goOffline()

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(1, events.refreshFailures.size)
            assertTrue(events.startedTargets.isEmpty())
            assertTrue(coordinator.isWaitingForNetwork)

            // Staying offline for 30s does not poll or retry in a loop.
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            allowRefresh = true
            connectivity.goOnline()
            runCurrent()
            advanceTimeBy(999L)
            runCurrent()
            assertTrue(events.startedTargets.isEmpty())

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, events.startedTargets.size)
            val recovered = events.startedTargets.single().second
            assertEquals("https://resolver.example/recovered.mp4", recovered.streamUrl)
            assertEquals(125_000L, recovered.positionMs)
            assertEquals("sid-keep-me", recovered.headers["X-Playback-Session-Id"])
            assertFalse(coordinator.isWaitingForNetwork)
        }
    }

    @Test
    fun `network returning during final failing attempt still triggers recovery after exhaustion`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var urlSeq = 0
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                urlSeq += 1
                "https://resolver.example/url-$urlSeq.mp4"
            }
            coordinator.onNewMedia(target(positionMs = 95_000L, sid = "sid-race"))

            // Attempts 1, 2, 3 execute and fail asynchronously via onPlaybackError.
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(2_000L)
            runCurrent()
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(3, events.startedTargets.size)

            // Network returns before attempt 3's failure arrives at onPlaybackError.
            connectivity.goOnline()
            runCurrent()

            assertFalse(coordinator.onPlaybackError(isTransient = true))
            assertTrue(coordinator.isWaitingForNetwork)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(4, events.startedTargets.size)
            val recovered = events.startedTargets.last().second
            assertEquals("https://resolver.example/url-4.mp4", recovered.streamUrl)
            assertEquals(95_000L, recovered.positionMs)
            assertEquals("sid-race", recovered.headers["X-Playback-Session-Id"])
        }
    }

    @Test
    fun `movie change cancels pending retry and post-exhaustion network recovery`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val movieAGate = CompletableDeferred<String?>()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { itemId, _ ->
                if (itemId == "movie-A") movieAGate.await() else "https://resolver.example/movieB.mp4"
            }

            // Case 1: movie switches while Movie A's URL refresh is in flight.
            coordinator.onNewMedia(target(itemId = "movie-A", sid = "sid-A", positionMs = 40_000L))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(1_000L)
            runCurrent()
            coordinator.onNewMedia(target(itemId = "movie-B", sid = "sid-B", positionMs = 0L))
            movieAGate.complete("https://resolver.example/movieA-stale.mp4")
            advanceTimeBy(5_000L)
            runCurrent()
            assertTrue(events.startedTargets.isEmpty())

            // Case 2: Movie A is exhausted and waiting for network, then switches to Movie B.
            val events2 = RecordedEvents()
            val coordinator2 = newCoordinator(dispatcher, connectivity, events2) { itemId, _ ->
                if (itemId == "movie-A") null else "https://resolver.example/movieB.mp4"
            }
            coordinator2.onNewMedia(target(itemId = "movie-A", sid = "sid-A"))
            assertTrue(coordinator2.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertTrue(coordinator2.isWaitingForNetwork)

            coordinator2.onNewMedia(target(itemId = "movie-B", sid = "sid-B", positionMs = 0L))
            assertFalse(coordinator2.isWaitingForNetwork)
            connectivity.goOnline()
            advanceTimeBy(10_000L)
            runCurrent()
            assertTrue(events2.startedTargets.isEmpty())
        }
    }

    @Test
    fun `pause cancels pending retry and suppresses network recovery until play`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = true)
            val events = RecordedEvents()
            var intended = true
            var refreshSeq = 0
            val coordinator = newCoordinator(
                dispatcher,
                connectivity,
                events,
                isPlaybackIntended = { intended }
            ) { _, _ ->
                refreshSeq += 1
                "https://resolver.example/fresh-$refreshSeq.mp4"
            }

            coordinator.onNewMedia(target(positionMs = 90_000L, sid = "sid-pause"))
            connectivity.goOffline()
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            runCurrent()

            // Pausing during retry delay cancels pending retry and suppresses network recovery.
            intended = false
            coordinator.onPaused()
            connectivity.goOnline()
            advanceTimeBy(20_000L)
            runCurrent()
            assertTrue(events.resolveCalls.isEmpty())
            assertTrue(events.startedTargets.isEmpty())

            // Resuming when idle refreshes URL and resumes from last position with preserved SID.
            intended = true
            assertTrue(coordinator.onResumedWhenIdle())
            runCurrent()
            assertEquals(1, events.startedTargets.size)
            val resumed = events.startedTargets.single().second
            assertEquals("https://resolver.example/fresh-1.mp4", resumed.streamUrl)
            assertEquals(90_000L, resumed.positionMs)
            assertEquals("sid-pause", resumed.headers["X-Playback-Session-Id"])
        }
    }

    @Test
    fun `pause after exhaustion cancels waiting for network return`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/fresh.mp4" else null
            }

            coordinator.onNewMedia(target(positionMs = 50_000L))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertTrue(coordinator.isWaitingForNetwork)

            coordinator.onPaused()
            assertFalse(coordinator.isWaitingForNetwork)
            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(10_000L)
            runCurrent()
            assertTrue(events.startedTargets.isEmpty())
        }
    }

    @Test
    fun `no fetch loop when network stays online during server failure`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = true, initialEpoch = 3L)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ -> null }
            coordinator.onNewMedia(target())

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            // Network never went offline; advancing 10 minutes must never trigger recovery loops.
            advanceTimeBy(600_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(events.startedTargets.isEmpty())
        }
    }

    @Test
    fun `network drop during settle window does not waste recovery budget`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/settled.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 77_000L))
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            // Network blips online then drops within the 1s settle window.
            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(500L)
            runCurrent()
            connectivity.goOffline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(events.startedTargets.isEmpty())
            assertTrue(coordinator.isWaitingForNetwork)

            // Next stable online transition recovers once.
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(4, events.resolveCalls.size)
            assertEquals(1, events.startedTargets.size)
            assertEquals(77_000L, events.startedTargets.single().second.positionMs)
        }
    }

    @Test
    fun `flapping network recoveries are capped before stable playback`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ -> null }
            coordinator.onNewMedia(target())

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            // Flap offline -> online 6 times while refresh fails; capped at maxNetworkRecoveries (3).
            repeat(6) {
                connectivity.goOnline()
                advanceTimeBy(1_000L)
                runCurrent()
                connectivity.goOffline()
                runCurrent()
            }
            assertEquals(6, events.resolveCalls.size)
            assertFalse(coordinator.isWaitingForNetwork)
        }
    }

    @Test
    fun `stable playback resets retry and network recovery budgets`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/ok.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 10_000L))

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)

            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, events.startedTargets.size)

            coordinator.onStreamReady()
            var now = 0L
            repeat(32) {
                coordinator.trackPlayback(now, watching = true)
                now += 1_000L
            }

            // A new outage after 30s of stable playback has its full retry and recovery budget again.
            allowRefresh = false
            connectivity.goOffline()
            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertTrue(coordinator.isWaitingForNetwork)

            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(2, events.startedTargets.size)
        }
    }

    @Test
    fun `non-transient error and disabled recovery mode never trigger network recovery`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val tvCoordinator = newCoordinator(
                dispatcher,
                connectivity,
                events,
                enableNetworkRecovery = true
            ) { _, _ -> "https://resolver.example/unused.mp4" }
            tvCoordinator.onNewMedia(target())
            assertFalse(tvCoordinator.onPlaybackError(isTransient = false))
            assertFalse(tvCoordinator.isWaitingForNetwork)
            connectivity.goOnline()
            advanceTimeBy(5_000L)
            runCurrent()
            assertTrue(events.startedTargets.isEmpty())

            // Mobile mode (enableNetworkRecovery = false) does not arm post-exhaustion recovery.
            val mobileEvents = RecordedEvents()
            val mobileConnectivity = FakeConnectivitySource(initialOnline = false)
            val mobileCoordinator = newCoordinator(
                dispatcher,
                mobileConnectivity,
                mobileEvents,
                enableNetworkRecovery = false
            ) { _, _ -> null }
            mobileCoordinator.onNewMedia(target())
            assertTrue(mobileCoordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertFalse(mobileCoordinator.isWaitingForNetwork)
            mobileConnectivity.goOnline()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(3, mobileEvents.resolveCalls.size)
            assertTrue(mobileEvents.startedTargets.isEmpty())
        }
    }

    @Test
    fun `updated playback position is preserved across exhausted retries and network recovery`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            var allowRefresh = false
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ ->
                if (allowRefresh) "https://resolver.example/pos-fresh.mp4" else null
            }
            coordinator.onNewMedia(target(positionMs = 10_000L, sid = "sid-pos"))
            coordinator.updatePosition(245_000L)

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals(listOf(245_000L, 245_000L, 245_000L), events.resolveCalls.map { it.third })

            allowRefresh = true
            connectivity.goOnline()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, events.startedTargets.size)
            val recovered = events.startedTargets.single().second
            assertEquals(245_000L, recovered.positionMs)
            assertEquals("sid-pos", recovered.headers["X-Playback-Session-Id"])
        }
    }

    @Test
    fun `stop or release cancels pending retry and post-exhaustion network recovery`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val connectivity = FakeConnectivitySource(initialOnline = false)
            val events = RecordedEvents()
            val coordinator = newCoordinator(dispatcher, connectivity, events) { _, _ -> null }
            coordinator.onNewMedia(target())

            assertTrue(coordinator.onPlaybackError(isTransient = true))
            advanceTimeBy(7_000L)
            runCurrent()
            assertTrue(coordinator.isWaitingForNetwork)

            coordinator.onStopOrRelease()
            assertFalse(coordinator.isWaitingForNetwork)
            connectivity.goOnline()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(3, events.resolveCalls.size)
            assertTrue(events.startedTargets.isEmpty())
        }
    }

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
