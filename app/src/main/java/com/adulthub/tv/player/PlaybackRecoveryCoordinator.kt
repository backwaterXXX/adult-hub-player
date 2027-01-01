package com.adulthub.tv.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val DEFAULT_MAX_AUTOMATIC_RETRIES = 3
internal const val DEFAULT_STABLE_PLAYBACK_MS = 30_000L
internal const val DEFAULT_MAX_NETWORK_RECOVERIES = 3
internal const val DEFAULT_NETWORK_SETTLE_DELAY_MS = 1_000L

/** What an ask hands back when the retry loop is done asking. */
private const val NO_FURTHER_ATTEMPT = 0

/**
 * Coordinates bounded automatic retries and TV post-exhaustion network-return recovery.
 *
 * All retry attempts and network-return recoveries preserve the active item's last known
 * position and headers (including `X-Playback-Session-Id`), resolve a fresh stream URL
 * when a provider is configured, cancel immediately on film change or pause, and enforce
 * strict bounds so neither server errors nor flapping links can create a fetch loop.
 */
internal class PlaybackRecoveryCoordinator(
    private val scope: CoroutineScope,
    private val connectivitySource: PlaybackConnectivitySource = NoPlaybackConnectivity,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val config: Config = Config(),
    private val retryDelayProvider: (Int) -> Long = ::retryDelayMs,
    private val resolveStreamUrl: suspend (itemId: String, positionMs: Long) -> String?,
    private val isPlaybackIntended: () -> Boolean,
    private val listener: Listener
) {
    data class Config(
        val enableNetworkRecovery: Boolean = false,
        val maxAutomaticRetries: Int = DEFAULT_MAX_AUTOMATIC_RETRIES,
        val stablePlaybackMs: Long = DEFAULT_STABLE_PLAYBACK_MS,
        val maxNetworkRecoveries: Int = DEFAULT_MAX_NETWORK_RECOVERIES,
        val networkSettleDelayMs: Long = DEFAULT_NETWORK_SETTLE_DELAY_MS
    )

    data class Target(
        val itemId: String,
        val streamUrl: String,
        val title: String?,
        val headers: Map<String, String>,
        val positionMs: Long
    )

    interface Listener {
        fun onRetryStatus(attempt: Int, maxAttempts: Int)
        fun onClearRetryStatus()
        fun onStartPlayback(target: Target)
        fun onRefreshFailed(target: Target)
    }

    private val retryBudget = RetryBudget(config.stablePlaybackMs)
    private var generation = 0L
    private var target: Target? = null
    private var activeJob: Job? = null
    private var totalRetryCount = 0
    private var networkRecoveriesUsed = 0
    private var awaitingNetworkReturn = false
    private var pausedWithPendingRecovery = false
    private var armedFailureNetworkEpoch = 0L
    private var lastAttemptNetworkEpoch = 0L

    /**
     * The link epoch this run of failures started on, which is the return the run is waiting for.
     *
     * Every attempt samples the link again, so the epoch of the last one can already be the return:
     * a link that came back while the final ask was on its way would be armed away as a return that
     * has happened, and the viewer would have to drop the connection a second time to be handed the
     * film back. Sampling at the failure keeps one bounded ask owed to a link that really came back.
     *
     * Reaching ready does not move it: a film that dies between its rebuffers reaches ready over and
     * over, and only a refund or a new film ends the run. A resume by hand does move it, because that
     * ask spends the link it is made on.
     */
    private var seriesFailureNetworkEpoch = 0L
    private var lastConsumedRecoveryEpoch = Long.MIN_VALUE

    val retryCount: Int
        get() = totalRetryCount

    val isWaitingForNetwork: Boolean
        get() = awaitingNetworkReturn

    fun onNewMedia(newTarget: Target) {
        generation += 1L
        activeJob?.cancel()
        activeJob = null
        awaitingNetworkReturn = false
        pausedWithPendingRecovery = false
        retryBudget.reset()
        totalRetryCount = 0
        networkRecoveriesUsed = 0
        lastAttemptNetworkEpoch = connectivitySource.state.value.networkEpoch
        armedFailureNetworkEpoch = lastAttemptNetworkEpoch
        seriesFailureNetworkEpoch = lastAttemptNetworkEpoch
        lastConsumedRecoveryEpoch = Long.MIN_VALUE
        target = newTarget.copy(positionMs = newTarget.positionMs.coerceAtLeast(0L))
    }

    fun updatePosition(positionMs: Long) {
        if (positionMs >= 0L) {
            target = target?.copy(positionMs = positionMs)
        }
    }

    fun onStreamReady() {
        activeJob?.cancel()
        activeJob = null
        awaitingNetworkReturn = false
        pausedWithPendingRecovery = false
        lastAttemptNetworkEpoch = connectivitySource.state.value.networkEpoch
        listener.onClearRetryStatus()
    }

    fun trackPlayback(nowMs: Long, watching: Boolean) {
        val hadFailures = retryBudget.attemptCount > 0 || networkRecoveriesUsed > 0
        retryBudget.track(nowMs, watching)
        if (hadFailures && retryBudget.attemptCount == 0 && watching) {
            networkRecoveriesUsed = 0
        }
    }

    fun stopTrackingPlayback() {
        retryBudget.stopTracking()
    }

    fun onQualitySwitchStarted() {
        generation += 1L
        activeJob?.cancel()
        activeJob = null
        awaitingNetworkReturn = false
        pausedWithPendingRecovery = false
        listener.onClearRetryStatus()
    }

    fun onQualityStreamUpdated(streamUrl: String) {
        target = target?.copy(streamUrl = streamUrl)
    }

    fun onPaused() {
        if (activeJob != null || awaitingNetworkReturn) {
            pausedWithPendingRecovery = true
        }
        activeJob?.cancel()
        activeJob = null
        awaitingNetworkReturn = false
        retryBudget.stopTracking()
        listener.onClearRetryStatus()
    }

    fun onResumedWhenIdle(): Boolean {
        val activeTarget = target
        if (!pausedWithPendingRecovery || activeTarget == null) return false
        pausedWithPendingRecovery = false
        val expectedGeneration = generation
        activeJob?.cancel()
        activeJob = scope.launch(dispatcher) {
            if (stillActive(expectedGeneration)) {
                lastAttemptNetworkEpoch = connectivitySource.state.value.networkEpoch
                resumeAfterPause(expectedGeneration, activeTarget)
            }
        }
        return true
    }

    /**
     * The one ask a play gesture buys, inside the budget the automatic paths already obey.
     *
     * A viewer repeats the gesture and a remote delivers it twice, so a resume that ignored the
     * budget would be an unbounded way back to the resolver. With nothing left to spend the resume
     * reports the failure instead of asking again.
     */
    private suspend fun resumeAfterPause(expectedGeneration: Long, activeTarget: Target) {
        if (retryBudget.canRetry(config.maxAutomaticRetries)) {
            val attempt = retryBudget.registerFailure()
            totalRetryCount += 1
            listener.onRetryStatus(attempt, config.maxAutomaticRetries)
        } else if (networkRecoveriesUsed < config.maxNetworkRecoveries) {
            networkRecoveriesUsed += 1
        } else {
            listener.onRefreshFailed(activeTarget)
            return
        }
        // The gesture spends the link it is made on, so the wait that follows is for the next one. A
        // resume that reported instead of asking retires nothing.
        seriesFailureNetworkEpoch = lastAttemptNetworkEpoch
        refreshAndStart(expectedGeneration, activeTarget, lastAttemptNetworkEpoch)
    }

    fun onStopOrRelease() {
        generation += 1L
        activeJob?.cancel()
        activeJob = null
        awaitingNetworkReturn = false
        pausedWithPendingRecovery = false
        target = null
        retryBudget.stopTracking()
        listener.onClearRetryStatus()
    }

    fun onPlaybackError(isTransient: Boolean): Boolean {
        val activeTarget = target
        val canRecover = isTransient && activeTarget != null && isPlaybackIntended()
        return if (!canRecover) {
            false
        } else {
            if (retryBudget.attemptCount == 0) {
                seriesFailureNetworkEpoch = connectivitySource.state.value.networkEpoch
            }
            if (retryBudget.canRetry(config.maxAutomaticRetries)) {
                val attempt = retryBudget.registerFailure()
                totalRetryCount += 1
                lastAttemptNetworkEpoch = connectivitySource.state.value.networkEpoch
                listener.onRetryStatus(attempt, config.maxAutomaticRetries)
                launchRetryLoop(generation, attempt)
                true
            } else {
                // Nothing was spent here, and the film still died: the playing before that death may
                // not be counted towards the refund, or a stream that dies every dozen seconds would
                // buy another round of asks out of the bursts between its deaths.
                retryBudget.registerBlockedFailure()
                armNetworkRecovery(generation, seriesFailureNetworkEpoch)
                false
            }
        }
    }

    private fun launchRetryLoop(expectedGeneration: Long, initialAttempt: Int) {
        activeJob?.cancel()
        activeJob = scope.launch(dispatcher) {
            var attempt = initialAttempt
            while (attempt > NO_FURTHER_ATTEMPT) {
                delay(retryDelayProvider(attempt))
                attempt = runRetryStep(expectedGeneration, attempt)
            }
        }
    }

    /**
     * One ask of the retry loop, and the attempt number to ask again with.
     *
     * NO_FURTHER_ATTEMPT ends the loop: the playback was started, the playback is gone, or the budget
     * is spent and what is left is the wait for the network. A loop with a single exit cannot say all
     * three itself, so an ask hands back a number instead of leaving.
     */
    private suspend fun runRetryStep(expectedGeneration: Long, attempt: Int): Int {
        val activeTarget = target?.takeIf { stillActive(expectedGeneration) } ?: return NO_FURTHER_ATTEMPT
        lastAttemptNetworkEpoch = connectivitySource.state.value.networkEpoch
        val refreshedUrl = resolveRetryStreamUrl(
            provider = resolveStreamUrl,
            itemId = activeTarget.itemId,
            positionMs = activeTarget.positionMs,
            fallbackUrl = activeTarget.streamUrl
        )
        // The viewer can leave while the address is being asked for, so the outcome reads the playback
        // again rather than the target this ask was made for.
        return when {
            !stillActive(expectedGeneration) -> NO_FURTHER_ATTEMPT

            refreshedUrl != null -> {
                val updatedTarget = activeTarget.copy(streamUrl = refreshedUrl)
                target = updatedTarget
                listener.onStartPlayback(updatedTarget)
                NO_FURTHER_ATTEMPT
            }

            !retryBudget.canRetry(config.maxAutomaticRetries) -> {
                listener.onClearRetryStatus()
                listener.onRefreshFailed(activeTarget)
                armNetworkRecovery(expectedGeneration, seriesFailureNetworkEpoch, cancelExistingJob = false)
                NO_FURTHER_ATTEMPT
            }

            else -> {
                val nextAttempt = retryBudget.registerFailure()
                totalRetryCount += 1
                listener.onRetryStatus(nextAttempt, config.maxAutomaticRetries)
                nextAttempt
            }
        }
    }

    private fun armNetworkRecovery(
        expectedGeneration: Long,
        failureEpoch: Long,
        cancelExistingJob: Boolean = true
    ) {
        if (!canArmNetworkRecovery(expectedGeneration)) return
        awaitingNetworkReturn = true
        armedFailureNetworkEpoch = failureEpoch
        launchNetworkRecovery(expectedGeneration, cancelExistingJob)
    }

    private fun launchNetworkRecovery(expectedGeneration: Long, cancelExistingJob: Boolean) {
        if (cancelExistingJob) {
            activeJob?.cancel()
        }
        activeJob = scope.launch(dispatcher) {
            var keepWaiting = true
            while (keepWaiting) {
                keepWaiting = !awaitSettledNetwork(expectedGeneration)
            }
        }
    }

    /**
     * One wait for the link: its return, the settle window, and the attempt it earns.
     *
     * True when there is nothing left to wait for - the recovery ran, or this playback stopped being
     * the one the viewer wants. False sends the loop back to the state, which is what a link that
     * flapped inside the settle window needs.
     */
    private suspend fun awaitSettledNetwork(expectedGeneration: Long): Boolean {
        connectivitySource.state.first { isEligibleNetworkReturn(it) || !stillAwaitingNetwork(expectedGeneration) }
        if (!stillAwaitingNetwork(expectedGeneration)) return true
        delay(config.networkSettleDelayMs)
        // A link that flapped inside the window owes this playback nothing yet, and a viewer who left
        // owes it nothing at all, so only a wait that is still live and a return still unspent run.
        val settledState = connectivitySource.state.value
        val earnsAnAttempt = stillAwaitingNetwork(expectedGeneration) && isEligibleNetworkReturn(settledState)
        if (earnsAnAttempt) {
            runPostExhaustionRecoveryAttempt(expectedGeneration, settledState.networkEpoch)
        }
        return earnsAnAttempt || !stillAwaitingNetwork(expectedGeneration)
    }

    private suspend fun runPostExhaustionRecoveryAttempt(expectedGeneration: Long, settledEpoch: Long) {
        lastConsumedRecoveryEpoch = settledEpoch
        awaitingNetworkReturn = false
        val activeTarget = target ?: return
        networkRecoveriesUsed += 1
        lastAttemptNetworkEpoch = settledEpoch
        refreshAndStart(expectedGeneration, activeTarget, settledEpoch)
    }

    private suspend fun refreshAndStart(
        expectedGeneration: Long,
        activeTarget: Target,
        attemptEpoch: Long
    ) {
        val refreshedUrl = resolveRetryStreamUrl(
            provider = resolveStreamUrl,
            itemId = activeTarget.itemId,
            positionMs = activeTarget.positionMs,
            fallbackUrl = activeTarget.streamUrl
        )
        if (!stillActive(expectedGeneration)) return
        if (refreshedUrl != null) {
            val recoveredTarget = activeTarget.copy(streamUrl = refreshedUrl)
            target = recoveredTarget
            listener.onStartPlayback(recoveredTarget)
        } else {
            listener.onRefreshFailed(activeTarget)
            armNetworkRecovery(expectedGeneration, attemptEpoch, cancelExistingJob = false)
        }
    }

    private fun canArmNetworkRecovery(expectedGeneration: Long): Boolean {
        val hasBudget = config.enableNetworkRecovery && networkRecoveriesUsed < config.maxNetworkRecoveries
        return hasBudget && stillActive(expectedGeneration) && target != null
    }

    private fun stillActive(expectedGeneration: Long): Boolean = expectedGeneration == generation && isPlaybackIntended()

    private fun stillAwaitingNetwork(expectedGeneration: Long): Boolean = expectedGeneration == generation && awaitingNetworkReturn && isPlaybackIntended()

    private fun isEligibleNetworkReturn(state: PlaybackConnectivitySource.State): Boolean = state.online &&
        state.networkEpoch > armedFailureNetworkEpoch &&
        state.networkEpoch > lastConsumedRecoveryEpoch
}
