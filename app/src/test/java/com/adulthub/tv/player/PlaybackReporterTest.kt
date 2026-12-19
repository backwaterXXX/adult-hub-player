package com.adulthub.tv.player

import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.model.PlayMethod
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.PlaybackRepository
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackReporterTest {

    private val testDispatcher = StandardTestDispatcher()
    private val fakePlaybackRepo = FakePlaybackReporterRepo()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `reportStart reports start once with correct ticks`() = runTest(testDispatcher) {
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 5000L },
            getIsPaused = { false }
        )

        reporter.reportStart(5000L, canSeek = true)
        runCurrent()

        assertEquals(5000L * 10_000L, fakePlaybackRepo.lastReportedStartTicks)
        assertEquals("movie-123", fakePlaybackRepo.lastReportedItemId)

        // Second call should not trigger another report
        fakePlaybackRepo.lastReportedStartTicks = null
        reporter.reportStart(6000L, canSeek = true)
        runCurrent()
        assertEquals(null, fakePlaybackRepo.lastReportedStartTicks)

        reporter.stopSession(5000L)
        runCurrent()
    }

    @Test
    fun `stopSession reports stopped with correct position ticks`() = runTest(testDispatcher) {
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 10_000L },
            getIsPaused = { false }
        )
        reporter.reportStart(0L, canSeek = true)

        reporter.stopSession(10_000L)
        runCurrent()

        assertEquals(10_000L * 10_000L, fakePlaybackRepo.lastReportedStoppedTicks)
    }

    @Test
    fun `startSession triggers periodic progress reports`() = runTest(testDispatcher) {
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        var currentPos = 0L
        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { currentPos },
            getIsPaused = { false }
        )
        reporter.reportStart(0L, canSeek = true)

        // Advance 10s
        currentPos = 10_000L
        advanceTimeBy(10_500L)
        runCurrent()

        assertEquals(10_000L * 10_000L, fakePlaybackRepo.lastReportedProgressTicks)

        // Advance another 10s
        currentPos = 20_000L
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(20_000L * 10_000L, fakePlaybackRepo.lastReportedProgressTicks)

        reporter.stopSession(currentPos)
        runCurrent()
    }

    @Test
    fun `queued progress reports are conflated while a slow report is in flight`() = runTest(testDispatcher) {
        val progressGate = CompletableDeferred<Unit>()
        fakePlaybackRepo.progressGate = progressGate
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 0L },
            getIsPaused = { false }
        )
        reporter.reportStart(0L, canSeek = true)
        runCurrent()

        reporter.reportProgressNow(1_000L, isPaused = false)
        advanceTimeBy(500L)
        runCurrent()
        reporter.reportProgressNow(2_000L, isPaused = false)
        advanceTimeBy(500L)
        runCurrent()
        reporter.reportProgressNow(3_000L, isPaused = false)
        advanceTimeBy(500L)
        runCurrent()

        progressGate.complete(Unit)
        runCurrent()
        reporter.stopSession(4_000L)
        advanceUntilIdle()

        assertEquals(2, fakePlaybackRepo.progressReportCount)
        assertEquals(3_000L * 10_000L, fakePlaybackRepo.lastReportedProgressTicks)
        assertEquals(4_000L * 10_000L, fakePlaybackRepo.lastReportedStoppedTicks)
    }

    @Test
    fun `a queued report of a session that ended is not written into the next account`() = runTest(testDispatcher) {
        val accountA = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        fakePlaybackRepo.activeIdentity = accountA
        val progressGate = CompletableDeferred<Unit>()
        fakePlaybackRepo.progressGate = progressGate
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 0L },
            getIsPaused = { false }
        )
        reporter.reportStart(0L, canSeek = true)
        runCurrent()

        // The queue is held by a slow progress report of the first account.
        reporter.reportProgressNow(1_000L, isPaused = false)
        advanceTimeBy(500L)
        runCurrent()

        // Another account signs in while that report is still in flight.
        fakePlaybackRepo.activeIdentity = SessionIdentity("https://adulthub.example.com", "user-b", generation = 2)

        reporter.stopSession(2_000L)
        progressGate.complete(Unit)
        advanceUntilIdle()

        // The queued stop belongs to the signed-out session, so it is dropped.
        assertEquals(null, fakePlaybackRepo.lastReportedStoppedTicks)
        assertEquals(1, fakePlaybackRepo.progressReportCount)
        assertEquals(accountA, fakePlaybackRepo.lastOwner)
    }

    @Test
    fun `pause progress is sent immediately and duplicate pause events are coalesced`() = runTest(testDispatcher) {
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))
        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 1_000L },
            getIsPaused = { true }
        )
        reporter.reportStart(0L, canSeek = true)
        runCurrent()

        reporter.reportProgressNow(1_000L, isPaused = true)
        runCurrent()
        // No 500 ms coalescing delay for a pause/background checkpoint.
        assertEquals(1_000L * 10_000L, fakePlaybackRepo.lastReportedProgressTicks)
        assertEquals(1, fakePlaybackRepo.progressReportCount)

        // ON_PAUSE and ON_STOP often arrive together at the same position.
        reporter.reportProgressNow(1_000L, isPaused = true)
        runCurrent()
        assertEquals(1, fakePlaybackRepo.progressReportCount)

        reporter.reportProgressNow(2_000L, isPaused = true)
        runCurrent()
        assertEquals(2, fakePlaybackRepo.progressReportCount)
        assertEquals(2_000L * 10_000L, fakePlaybackRepo.lastReportedProgressTicks)
        reporter.stopSession(2_000L)
        runCurrent()
    }

    @Test
    fun `cancelForAccountChange drops queued reports before the next account`() = runTest(testDispatcher) {
        val accountA = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        fakePlaybackRepo.activeIdentity = accountA
        val gate = CompletableDeferred<Unit>()
        fakePlaybackRepo.progressGate = gate
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))
        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 1_000L },
            getIsPaused = { false }
        )
        reporter.reportStart(0L, canSeek = true)
        runCurrent()
        reporter.reportProgressNow(1_000L, isPaused = false)
        advanceTimeBy(500L)
        runCurrent()
        reporter.stopSession(2_000L)
        reporter.cancelForAccountChange()

        fakePlaybackRepo.activeIdentity = SessionIdentity("https://adulthub.example.com", "user-b", generation = 2)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(null, fakePlaybackRepo.lastReportedStoppedTicks)
    }

    @Test
    fun `closing a playback before the resume choice reports nothing`() = runTest(testDispatcher) {
        val reporter = PlaybackReporter(fakePlaybackRepo, CoroutineScope(testDispatcher))

        // The player is prepared and paused behind the resume dialog: no start yet.
        reporter.startSession(
            itemId = "movie-123",
            mediaSourceId = "ms-1",
            playSessionId = "ps-1",
            playMethod = PlayMethod.DIRECT_PLAY,
            getCurrentPositionMs = { 0L },
            getIsPaused = { true }
        )

        reporter.stopSession(0L)
        advanceUntilIdle()

        assertEquals(null, fakePlaybackRepo.lastReportedStartTicks)
        assertEquals(null, fakePlaybackRepo.lastReportedStoppedTicks)
    }
}

private class FakePlaybackReporterRepo : PlaybackRepository(mockk(relaxed = true), mockk(relaxed = true)) {
    var activeIdentity: SessionIdentity? = null
    var lastOwner: SessionIdentity? = null
    var lastReportedItemId: String? = null
    var lastReportedStartTicks: Long? = null
    var lastReportedProgressTicks: Long? = null
    var lastReportedStoppedTicks: Long? = null
    var progressReportCount = 0
    var progressGate: CompletableDeferred<Unit>? = null

    override fun currentSessionIdentity(): SessionIdentity? = activeIdentity

    override suspend fun reportPlaybackStart(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long,
        playSessionId: String?,
        canSeek: Boolean,
        playMethod: PlayMethod,
        owner: SessionIdentity?
    ): Result<Unit> {
        lastReportedItemId = itemId
        lastReportedStartTicks = positionTicks
        lastOwner = owner
        return Result.success(Unit)
    }

    override suspend fun reportPlaybackProgress(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long,
        playSessionId: String?,
        isPaused: Boolean,
        canSeek: Boolean,
        playMethod: PlayMethod,
        durationSeconds: Int?,
        isPlayed: Boolean?,
        owner: SessionIdentity?
    ): Result<Unit> {
        progressGate?.await()
        progressReportCount += 1
        lastReportedItemId = itemId
        lastReportedProgressTicks = positionTicks
        lastOwner = owner
        return Result.success(Unit)
    }

    override suspend fun reportPlaybackStopped(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long,
        playSessionId: String?,
        durationSeconds: Int?,
        isPlayed: Boolean?,
        owner: SessionIdentity?
    ): Result<Unit> {
        lastReportedItemId = itemId
        lastReportedStoppedTicks = positionTicks
        lastOwner = owner
        return Result.success(Unit)
    }
}
