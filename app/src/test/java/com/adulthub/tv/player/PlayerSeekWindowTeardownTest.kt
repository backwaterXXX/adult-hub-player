package com.adulthub.tv.player

import com.adulthub.tv.SourceContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seek correlation window of a playback that ends.
 *
 * A seek arms a window of [SEEK_BUFFER_CORRELATION_WINDOW_MS]: when it elapses without buffering, the
 * resume counts as instant and lands in the quality report. The window belongs to the playback that armed
 * it, so every path that ends a playback has to retire it, the way `stopPositionPolling` closes the watched
 * stretch and `prepareAndPlay` drops the retry budget.
 *
 * `startPlayback` and `prepareAndPlay` do, and so does the buffering callback. `stop` and `release` ended a
 * playback with the window still open: the coroutine of the previous stream survived its teardown and could
 * still credit a resume to it, which is what the first test pins. The rest show what the window costs when it
 * is left open, and that leaving to background already closes it by other means.
 */
class PlayerSeekWindowTeardownTest {

    private val managerSource = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "player",
        "PlayerManager.kt"
    )

    @Test
    fun `every path that ends a playback retires its seek window`() {
        listOf(
            "fun prepareAndPlay(",
            "private fun startPlayback(",
            "fun stop() {",
            "fun release() {"
        ).forEach { header ->
            val body = SourceContract.block(managerSource, header)
            assertTrue(
                "'$header' ends a playback and must retire the correlation window armed by its seek",
                body.contains("pendingSeekCompletionJob?.cancel()")
            )
            assertTrue(
                "'$header' must forget the retired window instead of clearing a job it no longer owns",
                body.contains("pendingSeekCompletionJob = null")
            )
        }
    }

    @Test
    fun `buffering settles the window of the seek it buffered for`() {
        val body = SourceContract.block(managerSource, "Player.STATE_BUFFERING -> {")
        assertTrue(
            "a seek that started buffering is not an instant resume, so its window must not outlive it",
            body.contains("pendingSeekCompletionJob?.cancel()")
        )
    }

    @Test
    fun `the window is armed at one place only`() {
        assertEquals(
            "a second arm point would need its own retirement",
            1,
            SourceContract.occurrences(managerSource, "pendingSeekCompletionJob = coroutineScope.launch")
        )
    }

    @Test
    fun `a window left open by a teardown still credits the playback that is gone`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        tracker.onViewerWantsPlayback(true)
        tracker.onRenderedFirstFrame()

        clock = 20_000L
        tracker.onSeekDiscontinuity()

        // The player is torn down here without a playWhenReady callback, which is the state `stop` and
        // `release` leave behind: only cancelling the coroutine keeps this credit from being recorded.
        clock += SEEK_BUFFER_CORRELATION_WINDOW_MS
        tracker.finishSeekWithoutBuffering()

        assertEquals(1, tracker.snapshot().seekInstantCount)
    }

    @Test
    fun `going to background abandons the seek measurement of the paused playback`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        tracker.onViewerWantsPlayback(true)
        tracker.onRenderedFirstFrame()

        clock = 20_000L
        tracker.onSeekDiscontinuity()
        assertEquals(0, tracker.snapshot().seekInstantCount)

        // `pause` says the viewer stopped wanting playback, and a seek of a paused stream resumes no
        // picture: its latency and any instant verdict are dropped rather than recorded later.
        tracker.onViewerWantsPlayback(false)
        clock += SEEK_BUFFER_CORRELATION_WINDOW_MS
        tracker.finishSeekWithoutBuffering()

        assertEquals(0, tracker.snapshot().seekInstantCount)
        assertEquals(0, tracker.snapshot().seekResumeCount)
    }
}
