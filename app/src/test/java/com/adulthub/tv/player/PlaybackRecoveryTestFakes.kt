package com.adulthub.tv.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope

/**
 * The link a playback recovery is tested against: whether it carries internet, and its epoch.
 *
 * Two classes drive the same coordinator - one through the faults a stream throws at it, one through
 * the gestures a viewer makes at it - so the link, the record of decisions and the target they ask the
 * coordinator to recover live here instead of twice.
 */
internal class FakeConnectivitySource(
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

internal data class RecordedEvents(
    val retryStatuses: MutableList<Pair<Int, Int>> = mutableListOf(),
    val startedTargets: MutableList<Pair<Long, PlaybackRecoveryCoordinator.Target>> = mutableListOf(),
    val refreshFailures: MutableList<PlaybackRecoveryCoordinator.Target> = mutableListOf(),
    val resolveCalls: MutableList<Triple<Long, String, Long>> = mutableListOf()
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.newCoordinator(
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

internal fun target(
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
