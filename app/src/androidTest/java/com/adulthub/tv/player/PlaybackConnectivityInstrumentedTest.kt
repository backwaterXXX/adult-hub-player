package com.adulthub.tv.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adulthub.tv.data.local.BufferProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The observer of the network, on a box that has one.
 *
 * The state machine of the recovery is driven on the JVM, where connectivity is a value somebody hands
 * in. What only a device can answer is whether the half that reads the device agrees with the device:
 * whether a box with a route reports online, whether a link that never went away is mistaken for a
 * return, and whether the listener a player registered is gone again once the player is retired. A
 * callback left behind costs a battery and, worse, a stale verdict about a film that ended.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackConnectivityInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun <T> onMain(block: () -> T): T {
        val holder = arrayOfNulls<Any?>(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { holder[0] = block() }
        @Suppress("UNCHECKED_CAST")
        return holder[0] as T
    }

    /** What the framework itself says, read the blunt way, so the observer can be caught disagreeing. */
    private fun deviceSaysOnline(): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(active)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    /** Round trips through the main thread, so a callback the framework already posted is delivered. */
    private fun drainMainLoop(rounds: Int): Int {
        var delivered = 0
        repeat(rounds) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { delivered += 1 }
        }
        return delivered
    }

    @Test
    fun theObserverAgreesWithTheDeviceAboutItsInternet() {
        val online = deviceSaysOnline()
        val source = onMain { AndroidPlaybackConnectivitySource(context) }
        try {
            // The verdict is taken from the active network at construction: a box that can stream cannot
            // be reported offline, and a box with no capability cannot look online to the recovery.
            assertEquals(online, source.state.value.online)
            assertEquals(0L, source.state.value.networkEpoch)
        } finally {
            onMain { source.release() }
        }
    }

    @Test
    fun theFirstCallbackOfTheFrameworkIsNotANetworkReturn() {
        val source = onMain { AndroidPlaybackConnectivitySource(context) }
        try {
            // Registering a default-network callback reports the network that is already up. Read after
            // those deliveries ran: an epoch that moved here would arm a recovery for a link that never
            // went away, and every film would start with a credit spent.
            assertEquals("the main thread never drained", 4, drainMainLoop(4))
            assertEquals(0L, source.state.value.networkEpoch)
            assertEquals(deviceSaysOnline(), source.state.value.online)
        } finally {
            onMain { source.release() }
        }
    }

    @Test
    fun anIdleLinkStaysTheSameEpoch() {
        val source = onMain { AndroidPlaybackConnectivitySource(context) }
        try {
            val first = source.state.value
            Thread.sleep(OBSERVATION_MS)
            assertEquals(2, drainMainLoop(2))
            val later = source.state.value
            assertEquals("a link nobody lost must not be counted as returned", first.networkEpoch, later.networkEpoch)
            assertEquals(first.online, later.online)
        } finally {
            onMain { source.release() }
        }
    }

    @Test
    fun anObserverCanBeRetiredTwiceAndKeepsItsVerdict() {
        val source = onMain { AndroidPlaybackConnectivitySource(context) }
        val before = source.state.value
        onMain {
            // Release runs twice in the app, once from the screen and once from a composition tearing
            // down, and a listener that is already gone must not throw across the second one.
            source.release()
            source.release()
        }
        // Retiring an observer fabricates nothing: the recovery may still be reading the last verdict.
        assertEquals(before, source.state.value)
    }

    @Test
    fun theTrackerOfTransitionsRefusesToCountALossItNeverSaw() {
        val first = Any()
        val tracker = NetworkEpochTracker(initialOnline = true, initialNetwork = first)
        assertEquals(0L, tracker.onAvailable(first).networkEpoch)
        assertEquals("an untracked network is somebody else's problem", 0L, tracker.onLost(Any()).networkEpoch)
        assertTrue(tracker.onLost(Any()).online)
        // A handover to another network is exactly the moment the recovery waits for.
        assertEquals(1L, tracker.onAvailable(Any()).networkEpoch)
        assertFalse(tracker.onUnavailable().online)
        assertEquals("going offline is not a return", 1L, tracker.onUnavailable().networkEpoch)
    }

    @Test
    fun aBoxWithoutAConnectionIsOfflineFromTheStart() {
        val tracker = NetworkEpochTracker(initialOnline = false)
        assertFalse(tracker.snapshot().online)
        assertEquals(0L, tracker.snapshot().networkEpoch)
        // A listener that never had a network still advances when one arrives, or the recovery would
        // sleep through the return it exists for.
        assertEquals(1L, tracker.onAvailable(Any()).networkEpoch)
    }

    @Test
    fun theManagerOfATelevisionBuildRetiresTheObserverItBuilt() {
        val manager = onMain { PlayerManager(context, scope, BufferProfile.STANDARD, okhttp3.OkHttpClient()) }
        onMain {
            // The second release is the one that would unregister a callback twice.
            manager.release()
            manager.release()
        }
        // A manager that retired its own observer is idle and shows no chip: the recovery of a released
        // playback cannot wake up reporting a retry nobody owns any more.
        assertEquals(Player.STATE_IDLE, manager.playbackState.value)
        assertNull(manager.retryStatus.value)
    }

    @Test
    fun anObserverTheCallerHandedInOutlivesTheManager() {
        val injected = CountingConnectivitySource()
        val manager = onMain {
            PlayerManager(
                context,
                scope,
                BufferProfile.STANDARD,
                okhttp3.OkHttpClient(),
                connectivitySource = injected
            )
        }
        onMain { manager.release() }
        assertEquals("the caller owns what it handed over", 0, injected.releases)
        injected.release()
        assertEquals(1, injected.releases)
    }

    @Test
    fun aBuildWithoutTheRecoveryHasAnObserverThatNeverWakes() {
        val quiet = NoPlaybackConnectivity
        assertTrue(quiet.state.value.online)
        assertEquals(0L, quiet.state.value.networkEpoch)
        // Retiring it is a no-op rather than an error, since the phone build retires it too.
        quiet.release()
        quiet.release()
        assertEquals(0L, quiet.state.value.networkEpoch)
    }

    /** An observer of the shipped interface, counting what the player did to it. */
    private class CountingConnectivitySource : PlaybackConnectivitySource {
        private val flow = MutableStateFlow(
            PlaybackConnectivitySource.State(online = true, networkEpoch = 7L)
        )

        override val state: StateFlow<PlaybackConnectivitySource.State> = flow

        var releases = 0
            private set

        override fun release() {
            releases += 1
        }
    }

    private companion object {
        const val OBSERVATION_MS = 250L
    }
}
