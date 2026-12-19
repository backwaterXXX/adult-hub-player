package com.adulthub.tv.ui.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerSeekCoordinatorTest {

    private data class SeekCall(val atMs: Long, val targetMs: Long, val sessionId: Long = 1L)

    private fun TestScope.newCoordinator(
        seeks: MutableList<SeekCall>,
        quietDelayMs: Long = SEEK_TRAILING_QUIET_MS,
        sessionId: Long = 1L
    ) = PlayerSeekCoordinator(
        scope = backgroundScope,
        onSeekTo = { targetMs ->
            seeks += SeekCall(testScheduler.currentTime, targetMs, sessionId)
        },
        nowMs = { testScheduler.currentTime },
        quietDelayMs = quietDelayMs
    )

    private fun TestScope.click(
        coordinator: PlayerSeekCoordinator,
        direction: Int = 1,
        stepMs: Long = 15_000L,
        accelerate: Boolean = true,
        durationMs: Long = 3_600_000L,
        playerPositionMs: Long = 0L
    ): Long = coordinator.seekRelative(
        direction = direction,
        stepMs = stepMs,
        accelerate = accelerate,
        durationMs = durationMs,
        playerPositionMs = playerPositionMs
    )

    @Test
    fun `single root click seeks immediately once and leaves no trailing seek`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        val delta = click(
            coordinator,
            stepMs = 15_000L,
            accelerate = false,
            durationMs = 600_000L,
            playerPositionMs = 30_000L
        )

        assertEquals(15_000L, delta)
        assertEquals(listOf(SeekCall(0L, 45_000L)), seeks)
        assertEquals(45_000L, coordinator.previewPositionMs.value)

        advanceTimeBy(160L)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, seeks.size)
    }

    @Test
    fun `five presses every 120 ms issue exactly two seeks with the final fixed target`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        repeat(5) { index ->
            if (index > 0) {
                advanceTimeBy(120L)
                runCurrent()
            }
            click(coordinator, accelerate = false, durationMs = 600_000L)
        }

        assertEquals(1, seeks.size)
        assertEquals(15_000L, seeks.single().targetMs)
        assertEquals(75_000L, coordinator.previewPositionMs.value)

        advanceTimeBy(159L)
        runCurrent()
        assertEquals(1, seeks.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, seeks.size)
        assertEquals(SeekCall(640L, 75_000L), seeks.last())
        assertEquals(75_000L, coordinator.previewPositionMs.value)
    }

    @Test
    fun `five presses every 120 ms keep button acceleration and commit the final position`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        repeat(5) { index ->
            if (index > 0) {
                advanceTimeBy(120L)
                runCurrent()
            }
            click(coordinator, accelerate = true, durationMs = 3_600_000L)
        }

        assertEquals(1, seeks.size)
        assertEquals(15_000L, seeks.single().targetMs)
        assertEquals(210_000L, coordinator.previewPositionMs.value)
        assertEquals(60, coordinator.nextAcceleratedStepSeconds.value)

        advanceTimeBy(160L)
        runCurrent()
        assertEquals(2, seeks.size)
        assertEquals(SeekCall(640L, 210_000L), seeks.last())
    }

    @Test
    fun `five presses every 300 ms stay immediate but keep the acceleration targets`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)
        val expectedTargets = listOf(15_000L, 45_000L, 90_000L, 150_000L, 210_000L)

        repeat(5) { index ->
            if (index > 0) {
                advanceTimeBy(300L)
                runCurrent()
            }
            click(coordinator, accelerate = true, durationMs = 3_600_000L)
        }

        assertEquals(5, seeks.size)
        assertEquals((0 until 5).map { it * 300L }, seeks.map { it.atMs })
        assertEquals(expectedTargets, seeks.map { it.targetMs })
    }

    @Test
    fun `holding three seconds with repeats commits once after the last repeat and needs no key up`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        repeat(25) { index ->
            if (index > 0) {
                advanceTimeBy(120L)
                runCurrent()
            }
            click(coordinator, accelerate = true, durationMs = 3_600_000L)
        }

        assertEquals(1, seeks.size)
        assertEquals(15_000L, seeks.single().targetMs)
        assertEquals(1_410_000L, coordinator.previewPositionMs.value)

        advanceTimeBy(160L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 15_000L), SeekCall(3_040L, 1_410_000L)), seeks)
    }

    @Test
    fun `direction changes are accumulated and the last direction wins`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        val deltas = listOf(
            click(coordinator, direction = 1, accelerate = true, durationMs = 600_000L, playerPositionMs = 60_000L)
        ).toMutableList()
        advanceTimeBy(120L)
        runCurrent()
        deltas += click(coordinator, direction = 1, accelerate = true, durationMs = 600_000L, playerPositionMs = 60_000L)
        assertEquals(105_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(120L)
        runCurrent()
        deltas += click(coordinator, direction = -1, accelerate = true, durationMs = 600_000L, playerPositionMs = 60_000L)
        assertEquals(90_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(120L)
        runCurrent()
        deltas += click(coordinator, direction = -1, accelerate = true, durationMs = 600_000L, playerPositionMs = 60_000L)
        assertEquals(60_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(120L)
        runCurrent()
        deltas += click(coordinator, direction = 1, accelerate = true, durationMs = 600_000L, playerPositionMs = 60_000L)

        assertEquals(listOf(15_000L, 30_000L, -15_000L, -30_000L, 15_000L), deltas)
        assertEquals(75_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(160L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 75_000L), SeekCall(640L, 75_000L)), seeks)
    }

    @Test
    fun `single press ignores the player's stale position while a burst preview is active`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        click(coordinator, accelerate = true, durationMs = 3_600_000L, playerPositionMs = 0L)
        advanceTimeBy(120L)
        runCurrent()
        click(coordinator, accelerate = true, durationMs = 3_600_000L, playerPositionMs = 0L)
        assertEquals(45_000L, coordinator.previewPositionMs.value)
        assertEquals(displayedSeekPosition(coordinator.previewPositionMs.value, 0L), 45_000L)

        // Polling and listener updates from the old position must not overwrite the preview.
        coordinator.onPlayerPosition(1_000L)
        assertEquals(45_000L, coordinator.previewPositionMs.value)
        assertEquals(displayedSeekPosition(coordinator.previewPositionMs.value, 1_000L), 45_000L)

        advanceTimeBy(160L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 15_000L), SeekCall(280L, 45_000L)), seeks)
        coordinator.onPlayerPosition(44_000L)
        assertEquals(45_000L, coordinator.previewPositionMs.value)
        coordinator.onPlayerPosition(46_000L)
        assertNull(coordinator.previewPositionMs.value)
        assertEquals(displayedSeekPosition(coordinator.previewPositionMs.value, 46_000L), 46_000L)
    }

    @Test
    fun `target is clamped to known film bounds and unknown duration is not clamped`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        click(
            coordinator,
            accelerate = false,
            durationMs = 30_000L,
            playerPositionMs = 25_000L
        )
        assertEquals(30_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(200L)
        runCurrent()

        click(
            coordinator,
            direction = -1,
            accelerate = false,
            durationMs = 30_000L,
            playerPositionMs = 25_000L
        )
        assertEquals(15_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(200L)
        runCurrent()

        click(
            coordinator,
            direction = -1,
            accelerate = false,
            durationMs = 30_000L,
            playerPositionMs = 5_000L
        )
        assertEquals(0L, coordinator.previewPositionMs.value)
        advanceTimeBy(200L)
        runCurrent()

        val unknownDurationSeeks = mutableListOf<SeekCall>()
        val unknownDuration = newCoordinator(unknownDurationSeeks)
        click(
            unknownDuration,
            accelerate = false,
            durationMs = 0L,
            playerPositionMs = 25_000L
        )
        assertEquals(40_000L, unknownDuration.previewPositionMs.value)
    }

    @Test
    fun `absolute seek cancels pending work and applies immediately`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        click(coordinator, accelerate = true, durationMs = 600_000L)
        advanceTimeBy(120L)
        runCurrent()
        click(coordinator, accelerate = true, durationMs = 600_000L)
        assertEquals(45_000L, coordinator.previewPositionMs.value)

        coordinator.seekToAbsolute(120_000L, 600_000L)
        assertEquals(listOf(SeekCall(0L, 15_000L), SeekCall(120L, 120_000L)), seeks)
        assertNull(coordinator.previewPositionMs.value)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, seeks.size)
    }

    @Test
    fun `session change and fast back cancel pending work without writing to the old session`() = runTest {
        val oldSessionSeeks = mutableListOf<SeekCall>()
        val oldCoordinator = newCoordinator(oldSessionSeeks, sessionId = 1L)

        click(oldCoordinator, accelerate = false, durationMs = 600_000L)
        advanceTimeBy(120L)
        runCurrent()
        click(oldCoordinator, accelerate = false, durationMs = 600_000L)
        assertEquals(30_000L, oldCoordinator.previewPositionMs.value)

        oldCoordinator.cancelPending()
        assertNull(oldCoordinator.previewPositionMs.value)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 15_000L, sessionId = 1L)), oldSessionSeeks)

        val newSessionSeeks = mutableListOf<SeekCall>()
        val newSessionCoordinator = newCoordinator(newSessionSeeks, sessionId = 2L)
        click(newSessionCoordinator, accelerate = false, durationMs = 600_000L)
        assertEquals(listOf(SeekCall(1_120L, 15_000L, sessionId = 2L)), newSessionSeeks)
    }

    @Test
    fun `seek works while paused and does not request playback to start`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        var playbackPaused = true
        var playRequests = 0
        val coordinator = PlayerSeekCoordinator(
            scope = backgroundScope,
            onSeekTo = { targetMs ->
                seeks += SeekCall(testScheduler.currentTime, targetMs)
                if (!playbackPaused) playRequests += 1
            },
            nowMs = { testScheduler.currentTime }
        )

        click(coordinator, accelerate = true, durationMs = 600_000L, playerPositionMs = 90_000L)
        advanceTimeBy(120L)
        runCurrent()
        click(coordinator, accelerate = true, durationMs = 600_000L, playerPositionMs = 90_000L)
        advanceTimeBy(160L)
        runCurrent()

        assertEquals(listOf(SeekCall(0L, 105_000L), SeekCall(280L, 135_000L)), seeks)
        assertTrue(playbackPaused)
        assertEquals(0, playRequests)
    }

    @Test
    fun `timer and key at the same deadline keep the final target in both orders`() = runTest {
        val timerFirstSeeks = mutableListOf<SeekCall>()
        val timerFirst = newCoordinator(timerFirstSeeks)
        click(timerFirst, accelerate = false, durationMs = 600_000L)
        advanceTimeBy(160L)
        runCurrent()
        click(timerFirst, accelerate = false, durationMs = 600_000L)
        assertEquals(2, timerFirstSeeks.size)
        assertEquals(30_000L, timerFirstSeeks.last().targetMs)
        assertEquals(30_000L, timerFirst.previewPositionMs.value)

        val keyFirstSeeks = mutableListOf<SeekCall>()
        val keyFirst = newCoordinator(keyFirstSeeks)
        click(keyFirst, accelerate = false, durationMs = 600_000L)
        advanceTimeBy(160L)
        // The key arrives at the same virtual timestamp before the timer task is run.
        click(keyFirst, accelerate = false, durationMs = 600_000L)
        runCurrent()
        advanceTimeBy(160L)
        runCurrent()
        assertEquals(2, keyFirstSeeks.size)
        assertEquals(30_000L, keyFirstSeeks.last().targetMs)
        assertEquals(30_000L, keyFirst.previewPositionMs.value)
    }

    @Test
    fun `fixed step matrix keeps the configured step for five 300 ms presses`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)
        repeat(5) { index ->
            if (index > 0) {
                advanceTimeBy(300L)
                runCurrent()
            }
            click(coordinator, accelerate = false, durationMs = 3_600_000L)
        }
        assertEquals(
            listOf(
                SeekCall(0L, 15_000L),
                SeekCall(300L, 30_000L),
                SeekCall(600L, 45_000L),
                SeekCall(900L, 60_000L),
                SeekCall(1200L, 75_000L)
            ),
            seeks
        )
    }

    @Test
    fun `fixed step hold commits the final position after the last repeat`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)
        repeat(25) { index ->
            if (index > 0) {
                advanceTimeBy(120L)
                runCurrent()
            }
            click(coordinator, accelerate = false, durationMs = 3_600_000L)
        }
        assertEquals(1, seeks.size)
        assertEquals(15_000L, seeks.single().targetMs)
        advanceTimeBy(160L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 15_000L), SeekCall(3040L, 375_000L)), seeks)
    }

    @Test
    fun `fixed step direction change commits the last target`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)
        val directions = listOf(1, 1, -1, -1, 1)
        directions.forEachIndexed { index, direction ->
            if (index > 0) {
                advanceTimeBy(120L)
                runCurrent()
            }
            click(
                coordinator,
                direction = direction,
                accelerate = false,
                durationMs = 600_000L,
                playerPositionMs = 60_000L
            )
        }
        assertEquals(75_000L, coordinator.previewPositionMs.value)
        advanceTimeBy(160L)
        runCurrent()
        assertEquals(listOf(SeekCall(0L, 75_000L), SeekCall(640L, 75_000L)), seeks)
    }

    @Test
    fun `existing button acceleration resets after one quiet second and on configured step change`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        assertEquals(15_000L, click(coordinator, accelerate = true, durationMs = 3_600_000L))
        assertEquals(30, coordinator.nextAcceleratedStepSeconds.value)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(30_000L, click(coordinator, accelerate = true, durationMs = 3_600_000L))
        assertEquals(45, coordinator.nextAcceleratedStepSeconds.value)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(45_000L, click(coordinator, accelerate = true, durationMs = 3_600_000L))
        assertEquals(60, coordinator.nextAcceleratedStepSeconds.value)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(60_000L, click(coordinator, accelerate = true, durationMs = 3_600_000L))
        assertEquals(60, coordinator.nextAcceleratedStepSeconds.value)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(60_000L, click(coordinator, accelerate = true, durationMs = 3_600_000L))

        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(coordinator.nextAcceleratedStepSeconds.value)

        advanceTimeBy(200L)
        runCurrent()
        assertEquals(30_000L, click(coordinator, accelerate = true, stepMs = 30_000L, durationMs = 3_600_000L))
        assertEquals(60, coordinator.nextAcceleratedStepSeconds.value)
    }

    @Test
    fun `non accelerated root seek keeps the configured step while buttons keep acceleration`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)

        assertEquals(
            15_000L,
            click(coordinator, accelerate = false, stepMs = 15_000L, durationMs = 3_600_000L, playerPositionMs = 0L)
        )
        advanceTimeBy(160L)
        runCurrent()
        assertNull(coordinator.nextAcceleratedStepSeconds.value)
        assertEquals(
            15_000L,
            click(coordinator, accelerate = true, stepMs = 15_000L, durationMs = 3_600_000L, playerPositionMs = 15_000L)
        )
        assertEquals(30, coordinator.nextAcceleratedStepSeconds.value)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(
            30_000L,
            click(coordinator, accelerate = true, stepMs = 15_000L, durationMs = 3_600_000L, playerPositionMs = 15_000L)
        )
        assertEquals(45, coordinator.nextAcceleratedStepSeconds.value)
    }

    @Test
    fun `no pending callback runs after cancel even with an active acceleration timer`() = runTest {
        val seeks = mutableListOf<SeekCall>()
        val coordinator = newCoordinator(seeks)
        click(coordinator, accelerate = true, durationMs = 3_600_000L)
        advanceTimeBy(120L)
        runCurrent()
        click(coordinator, accelerate = true, durationMs = 3_600_000L)

        coordinator.cancelPending()
        advanceTimeBy(5_000L)
        runCurrent()

        assertEquals(1, seeks.size)
        assertFalse(seeks.any { it.atMs > 120L })
        assertNull(coordinator.nextAcceleratedStepSeconds.value)
    }
}
