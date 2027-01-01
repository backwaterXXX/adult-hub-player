package com.adulthub.tv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRecoveryCoordinatorTest {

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
}
