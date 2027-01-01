package com.adulthub.tv.player

import kotlinx.coroutines.CancellationException

/**
 * Tracks the automatic retry budget of a playback.
 *
 * The budget covers consecutive failures. It is given back after the media really
 * played for a while, and the playing that counts is one uninterrupted stretch that
 * followed the last failure. Only the wall clock time between two ticks counts, and only
 * while the player is ready and playing: a seek, a pause, a buffering phase or a
 * changed speed cannot shorten the way to a stable playback, and a jump of the position
 * cannot fake it either.
 */
internal class RetryBudget(
    private val stablePlaybackThresholdMs: Long
) {
    private var attempts = 0
    private var stablePlaybackMs = 0L
    private var lastPlayingTickMs: Long? = null

    /** The number of automatic retries that were used. */
    val attemptCount: Int
        get() = attempts

    /** True when another automatic retry is allowed. */
    fun canRetry(maxAttempts: Int): Boolean = attempts < maxAttempts

    /** Registers a failure and returns the number of the attempt. */
    fun registerFailure(): Int {
        attempts += 1
        // A stretch of playing that ended in a failure says nothing about the link, so the time
        // before it stops counting. Without this, a film that plays twenty seconds, fails, plays
        // fifteen and fails again pays out the threshold in instalments, and the automatic retries
        // of a stream that never holds together are handed back forever.
        invalidateStableProgress()
        return attempts
    }

    /**
     * Ends the progress towards the refund without spending an attempt, for a failure that found the
     * budget already spent.
     *
     * The picture before such a failure is no evidence of a stable stream either. Without this, a film
     * that dies once a dozen seconds tops the threshold up from the bursts between its deaths and is
     * handed another round of asks, which is the loop the bound exists to end.
     */
    fun registerBlockedFailure() {
        invalidateStableProgress()
    }

    private fun invalidateStableProgress() {
        stablePlaybackMs = 0L
        lastPlayingTickMs = null
    }

    /**
     * Records the time between two ticks.
     *
     * [playing] is true while the player is ready and not paused. A buffering
     * phase and a pause stop the measurement.
     */
    fun track(nowMs: Long, playing: Boolean) {
        val previous = lastPlayingTickMs
        lastPlayingTickMs = if (playing) nowMs else null
        if (!playing || previous == null) return
        stablePlaybackMs += (nowMs - previous).coerceAtLeast(0L)
        if (stablePlaybackMs < stablePlaybackThresholdMs) return
        stablePlaybackMs = 0L
        attempts = 0
    }

    /**
     * Ends the current measurement and the claim to the refund, without touching the used attempts.
     *
     * Position polling stops while the player is paused or buffering, so the next tick starts from
     * scratch instead of counting the whole break as playback. The seconds gathered before the break
     * go with it: a film that shows a second of picture, buffers, and shows another second never
     * played stably, and adding its bursts up to the threshold would hand the asks back forever.
     * This is the loop the bound exists to end, reached here without a single failure in between.
     */
    fun stopTracking() {
        invalidateStableProgress()
    }

    /** Forgets the budget, for example when a new playback starts. */
    fun reset() {
        attempts = 0
        stablePlaybackMs = 0L
        lastPlayingTickMs = null
    }
}

/**
 * The delay of an automatic retry.
 *
 * The first retry waits a second, the next ones twice as long.
 */
internal fun retryDelayMs(attempt: Int): Long = 1_000L shl (attempt - 1).coerceAtLeast(0)

/**
 * Resolves the stream address for an automatic retry.
 *
 * The address of a stream can expire while the video plays. The retry therefore
 * asks the owner of the playback for a new address and keeps the position. When
 * the owner cannot provide one, the retry fails instead of using the expired
 * address a second time.
 */
internal suspend fun resolveRetryStreamUrl(
    provider: (suspend (itemId: String, positionMs: Long) -> String?)?,
    itemId: String,
    positionMs: Long,
    fallbackUrl: String
): String? {
    if (provider == null) return fallbackUrl
    val refreshed = try {
        provider(itemId, positionMs)
    } catch (cancelled: CancellationException) {
        // A stopped playback cancels the retry; that is not a failed refresh.
        throw cancelled
    } catch (error: Exception) {
        null
    }
    return refreshed?.takeIf { it.isNotBlank() }
}
