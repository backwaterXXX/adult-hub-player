package com.adulthub.tv.ui.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for retiring the previous seek range when the material changes or the app is backgrounded.
 *
 * A trailing target is a range request that has not been asked for yet: once it commits, the player pulls
 * the bytes of that position from the server. A target the viewer superseded therefore has to die together
 * with the burst it came from, or the film that replaced it would be asked for a position nobody chose.
 *
 * [PlayerSeekCoordinatorTest] checks the coordinator on its own. This class drives the same coordinator
 * through the two seams `PlayerScreen` hangs the retirement on - `PlayerManager.onPlaybackReplaced` for a
 * material that replaces the current one, and the lifecycle observer for leaving to background - and counts
 * the requests that reach the player. The film a request was made for is recorded with it, because that is
 * what makes a survivor of the previous material visible.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerSeekSupersessionTest {

    private data class RangeRequest(val atMs: Long, val targetMs: Long, val filmId: String)

    /** The coordinator of one material, exactly as `PlayerScreen` composes it. */
    private fun TestScope.coordinatorFor(
        filmId: String,
        requests: MutableList<RangeRequest>
    ): PlayerSeekCoordinator = PlayerSeekCoordinator(
        scope = backgroundScope,
        onSeekTo = { targetMs -> requests += RangeRequest(testScheduler.currentTime, targetMs, filmId) },
        nowMs = { testScheduler.currentTime }
    )

    private fun TestScope.press(
        coordinator: PlayerSeekCoordinator,
        playerPositionMs: Long = 0L,
        durationMs: Long = 600_000L
    ) {
        coordinator.seekRelative(
            direction = 1,
            stepMs = 15_000L,
            accelerate = false,
            durationMs = durationMs,
            playerPositionMs = playerPositionMs
        )
    }

    @Test
    fun `a material change retires the pending range of the film it replaces`() = runTest {
        val requests = mutableListOf<RangeRequest>()
        val previous = coordinatorFor("film-a", requests)

        press(previous)
        advanceTimeBy(120L)
        runCurrent()
        press(previous, playerPositionMs = 15_000L)
        assertEquals(30_000L, previous.previewPositionMs.value)
        assertEquals(listOf(RangeRequest(0L, 15_000L, "film-a")), requests)

        // The screen keys the coordinator on the material and PlayerManager announces the replacement
        // before the next stream is prepared, so the superseded target is retired with the old film.
        previous.cancelPending()
        val next = coordinatorFor("film-b", requests)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf(RangeRequest(0L, 15_000L, "film-a")), requests)
        assertNull(previous.previewPositionMs.value)
        assertTrue(requests.none { it.filmId == "film-a" && it.atMs > 120L })

        press(next, playerPositionMs = 480_000L)
        assertEquals(
            listOf(
                RangeRequest(0L, 15_000L, "film-a"),
                RangeRequest(2_120L, 495_000L, "film-b")
            ),
            requests
        )
    }

    @Test
    fun `going to background retires the pending range instead of asking for it later`() = runTest {
        val requests = mutableListOf<RangeRequest>()
        val coordinator = coordinatorFor("film-a", requests)

        press(coordinator)
        advanceTimeBy(40L)
        runCurrent()
        press(coordinator, playerPositionMs = 15_000L)
        advanceTimeBy(40L)
        runCurrent()
        press(coordinator, playerPositionMs = 30_000L)
        assertEquals(45_000L, coordinator.previewPositionMs.value)

        // The lifecycle branch cancels before it pauses, so a burst interrupted by HOME never commits.
        coordinator.cancelPending()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf(RangeRequest(0L, 15_000L, "film-a")), requests)
        assertNull(coordinator.previewPositionMs.value)
    }

    @Test
    fun `a burst interrupted by the lifecycle leaves one range and no preview`() = runTest {
        val requests = mutableListOf<RangeRequest>()
        val coordinator = coordinatorFor("film-a", requests)

        repeat(6) { index ->
            if (index > 0) {
                advanceTimeBy(40L)
                runCurrent()
            }
            press(coordinator, playerPositionMs = index * 15_000L)
        }
        assertEquals(90_000L, coordinator.previewPositionMs.value)

        coordinator.cancelPending()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(1, requests.size)
        assertEquals(listOf(15_000L), requests.map { it.targetMs })
    }

    @Test
    fun `the position shown after the change is the new film and not the retired target`() = runTest {
        val requests = mutableListOf<RangeRequest>()
        val coordinator = coordinatorFor("film-a", requests)

        press(coordinator)
        advanceTimeBy(120L)
        runCurrent()
        press(coordinator, playerPositionMs = 15_000L)
        assertEquals(30_000L, coordinator.previewPositionMs.value)

        coordinator.cancelPending()

        assertEquals(480_000L, displayedSeekPosition(coordinator.previewPositionMs.value, 480_000L))
    }

    @Test
    fun `without the retirement the superseded target still commits`() = runTest {
        val requests = mutableListOf<RangeRequest>()
        val coordinator = coordinatorFor("film-a", requests)

        press(coordinator)
        advanceTimeBy(120L)
        runCurrent()
        press(coordinator, playerPositionMs = 15_000L)
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(listOf(15_000L, 30_000L), requests.map { it.targetMs })
    }
}
