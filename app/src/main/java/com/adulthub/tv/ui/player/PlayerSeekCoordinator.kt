package com.adulthub.tv.ui.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val SEEK_TRAILING_QUIET_MS = 160L
internal const val SEEK_REPEAT_WINDOW_MS = 1_000L
internal const val MAX_SEEK_STEP_SECONDS = 60

/**
 * Position shown in the TV controls while the coordinator has a preview target.
 *
 * Polling keeps updating the real player position, but it must not overwrite the
 * target the viewer has already chosen with repeated remote presses.
 */
internal fun displayedSeekPosition(previewPositionMs: Long?, playerPositionMs: Long): Long =
    previewPositionMs ?: playerPositionMs

internal fun clampSeekPosition(positionMs: Long, durationMs: Long): Long {
    val upperBound = if (durationMs > 0L) durationMs else Long.MAX_VALUE
    return positionMs.coerceIn(0L, upperBound)
}

/**
 * Coalesces repeated TV seek intents while keeping the first seek immediate.
 *
 * The target is calculated from the previous user intent, not from the player's
 * delayed position read. A single press issues exactly one seek. Further presses
 * inside one burst replace the pending target and commit only the final one after
 * a short quiet window, so rapid presses never queue one HTTP range request each.
 */
internal class PlayerSeekCoordinator(
    private val scope: CoroutineScope,
    private val onSeekTo: (Long) -> Unit,
    private val nowMs: () -> Long,
    private val quietDelayMs: Long = SEEK_TRAILING_QUIET_MS,
    private val repeatWindowMs: Long = SEEK_REPEAT_WINDOW_MS,
    private val maxStepSeconds: Int = MAX_SEEK_STEP_SECONDS
) {
    private val _previewPositionMs = MutableStateFlow<Long?>(null)
    val previewPositionMs: StateFlow<Long?> = _previewPositionMs.asStateFlow()

    private val _nextAcceleratedStepSeconds = MutableStateFlow<Int?>(null)
    val nextAcceleratedStepSeconds: StateFlow<Int?> = _nextAcceleratedStepSeconds.asStateFlow()

    private var generation = 0L
    private var timerToken = 0L
    private var burstOpen = false
    private var pendingTargetMs: Long? = null
    private var lastIntentAtMs: Long? = null
    private var closeBurstJob: Job? = null
    private var trailingJob: Job? = null
    private var accelerationResetJob: Job? = null
    private var lastAcceleratedDirection = 0
    private var lastAcceleratedAtMs = 0L
    private var nextStepSeconds: Int? = null
    private var lastBaseStepSeconds = 0
    private var lastPlayerPositionMs: Long? = null

    /**
     * Records one relative seek intent and returns its signed delta.
     *
     * [accelerate] is enabled only for the existing TV transport buttons and the
     * focused progress bar. The root D-pad keeps the configured fixed step.
     */
    fun seekRelative(
        direction: Int,
        stepMs: Long,
        accelerate: Boolean,
        durationMs: Long,
        playerPositionMs: Long,
        timestampMs: Long = nowMs()
    ): Long {
        if (direction == 0 || stepMs <= 0L) return 0L
        val signedDirection = if (direction > 0) 1 else -1
        val baseStepSeconds = ((stepMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
        val appliedStepMs = if (accelerate) {
            acceleratedStepMs(signedDirection, baseStepSeconds, timestampMs)
        } else {
            stepMs
        }
        val deltaMs = appliedStepMs * signedDirection
        val anchorMs = _previewPositionMs.value ?: playerPositionMs
        val targetMs = clampSeekPosition(addWithoutOverflow(anchorMs, deltaMs), durationMs)
        _previewPositionMs.value = targetMs
        lastIntentAtMs = timestampMs
        if (!burstOpen) {
            burstOpen = true
            pendingTargetMs = null
            issueSeek(targetMs)
            scheduleBurstClose(++timerToken)
        } else {
            pendingTargetMs = targetMs
            scheduleTrailingCommit(++timerToken)
        }
        return deltaMs
    }

    /** Manual absolute seek cancels any pending relative work and applies immediately. */
    fun seekToAbsolute(positionMs: Long, durationMs: Long) {
        cancelPending()
        val targetMs = clampSeekPosition(positionMs, durationMs)
        onSeekTo(targetMs)
    }

    /**
     * Tracks the player's real position only to retire a preview once the seek lands.
     *
     * While a trailing target is pending, polling is ignored for the preview. A
     * matching or crossed position clears the preview; it never writes a different
     * position into it.
     */
    fun onPlayerPosition(positionMs: Long) {
        val previewMs = _previewPositionMs.value
        val previousMs = lastPlayerPositionMs
        lastPlayerPositionMs = positionMs
        if (previewMs == null || pendingTargetMs != null) return
        if (positionReached(previewMs, previousMs, positionMs)) {
            _previewPositionMs.value = null
        }
    }

    private fun positionReached(previewMs: Long, previousMs: Long?, positionMs: Long): Boolean {
        if (previousMs == null) return positionMs == previewMs
        val crossed = if (previousMs <= previewMs) previewMs <= positionMs else previewMs >= positionMs
        return positionMs == previewMs || crossed
    }

    /** Cancels pending timers and clears preview/acceleration state on lifecycle changes. */
    fun cancelPending() {
        generation += 1
        timerToken += 1
        closeBurstJob?.cancel()
        closeBurstJob = null
        trailingJob?.cancel()
        trailingJob = null
        accelerationResetJob?.cancel()
        accelerationResetJob = null
        burstOpen = false
        pendingTargetMs = null
        lastIntentAtMs = null
        lastPlayerPositionMs = null
        _previewPositionMs.value = null
        resetAcceleration()
    }

    private fun issueSeek(targetMs: Long) {
        onSeekTo(targetMs)
    }

    private fun scheduleBurstClose(token: Long) {
        closeBurstJob?.cancel()
        val expectedGeneration = generation
        closeBurstJob = scope.launch {
            if (!awaitQuiet(token, expectedGeneration)) return@launch
            if (!burstOpen || pendingTargetMs != null || token != timerToken) return@launch
            burstOpen = false
            lastIntentAtMs = null
            closeBurstJob = null
        }
    }

    private fun scheduleTrailingCommit(token: Long) {
        closeBurstJob?.cancel()
        closeBurstJob = null
        trailingJob?.cancel()
        val expectedGeneration = generation
        trailingJob = scope.launch {
            if (!awaitQuiet(token, expectedGeneration)) return@launch
            val targetMs = pendingTargetMs ?: return@launch
            if (!burstOpen || token != timerToken || expectedGeneration != generation) return@launch
            pendingTargetMs = null
            trailingJob = null
            burstOpen = false
            lastIntentAtMs = null
            issueSeek(targetMs)
        }
    }

    private suspend fun awaitQuiet(token: Long, expectedGeneration: Long): Boolean {
        var quiet = false
        while (!quiet && token == timerToken && expectedGeneration == generation) {
            val lastIntentMs = lastIntentAtMs ?: break
            val elapsedMs = (nowMs() - lastIntentMs).coerceAtLeast(0L)
            val remainingMs = quietDelayMs - elapsedMs
            if (remainingMs <= 0L) {
                quiet = true
            } else {
                delay(remainingMs)
            }
        }
        return quiet && token == timerToken && expectedGeneration == generation
    }

    private fun acceleratedStepMs(direction: Int, baseStepSeconds: Int, timestampMs: Long): Long {
        if (lastBaseStepSeconds != baseStepSeconds) {
            lastBaseStepSeconds = baseStepSeconds
            nextStepSeconds = baseStepSeconds
            _nextAcceleratedStepSeconds.value = null
        }
        val isQuickRepeat = direction == lastAcceleratedDirection &&
            (timestampMs - lastAcceleratedAtMs).coerceAtLeast(0L) <= repeatWindowMs
        val stepSeconds = if (isQuickRepeat) (nextStepSeconds ?: baseStepSeconds) else baseStepSeconds
        val nextStep = (stepSeconds + baseStepSeconds).coerceAtMost(maxStepSeconds)
        lastAcceleratedDirection = direction
        lastAcceleratedAtMs = timestampMs
        nextStepSeconds = nextStep
        _nextAcceleratedStepSeconds.value = nextStep
        scheduleAccelerationReset(timestampMs)
        return stepSeconds * 1_000L
    }

    private fun scheduleAccelerationReset(timestampMs: Long) {
        accelerationResetJob?.cancel()
        val expectedGeneration = generation
        accelerationResetJob = scope.launch {
            while (true) {
                if (generation != expectedGeneration || lastAcceleratedAtMs != timestampMs) return@launch
                val elapsedMs = (nowMs() - timestampMs).coerceAtLeast(0L)
                val remainingMs = repeatWindowMs - elapsedMs
                if (remainingMs <= 0L) break
                delay(remainingMs)
            }
            if (generation != expectedGeneration || lastAcceleratedAtMs != timestampMs) return@launch
            nextStepSeconds = null
            _nextAcceleratedStepSeconds.value = null
            lastAcceleratedDirection = 0
            lastAcceleratedAtMs = 0L
            accelerationResetJob = null
        }
    }

    private fun resetAcceleration() {
        lastAcceleratedDirection = 0
        lastAcceleratedAtMs = 0L
        nextStepSeconds = null
        lastBaseStepSeconds = 0
        _nextAcceleratedStepSeconds.value = null
    }

    private fun addWithoutOverflow(positionMs: Long, deltaMs: Long): Long = when {
        deltaMs > 0L && positionMs > Long.MAX_VALUE - deltaMs -> Long.MAX_VALUE
        deltaMs < 0L && positionMs < Long.MIN_VALUE - deltaMs -> Long.MIN_VALUE
        else -> positionMs + deltaMs
    }
}
