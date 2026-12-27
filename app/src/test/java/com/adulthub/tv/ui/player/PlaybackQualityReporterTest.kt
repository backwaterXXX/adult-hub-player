package com.adulthub.tv.ui.player

import com.adulthub.tv.data.api.PlaybackQualityReportDto
import com.adulthub.tv.data.api.PlaybackQualityReportV2Dto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.model.PlayMethod
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.PlaybackRepository
import com.adulthub.tv.player.PlaybackTechnicalInfo
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * One report per reporting session, no matter how many paths reach for it.
 *
 * The backend keeps the first row for a (device, session) pair and discards the rest, so a
 * client that reported twice would publish the shorter of its two measurements.
 */
class PlaybackQualityReporterTest {

    private val owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(dispatcher)

    private class RecordingQualityRepository :
        PlaybackRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        val v1Reports = mutableListOf<PlaybackQualityReportDto>()
        val v2Reports = mutableListOf<PlaybackQualityReportV2Dto>()
        var version = 1

        override suspend fun playbackQualityMetricsVersion(owner: SessionIdentity?): Int = version

        override suspend fun reportPlaybackQuality(
            report: PlaybackQualityReportDto,
            owner: SessionIdentity?
        ): Result<Unit> {
            v1Reports += report
            return Result.success(Unit)
        }

        override suspend fun reportPlaybackQualityV2(
            report: PlaybackQualityReportV2Dto,
            owner: SessionIdentity?
        ): Result<Unit> {
            v2Reports += report
            return Result.success(Unit)
        }
    }

    private fun ready(sessionId: String, requestId: Long): PlayerUiState.Ready = PlayerUiState.Ready(
        item = TvItem(id = "telegram:-100:1:2", title = "Scene", providerVideoId = "-100:1:2"),
        playbackInfo = PlaybackInfo(
            itemId = "telegram:-100:1:2",
            streamUrl = "http://resolver:8090/admin/play/x/stream",
            playMethod = PlayMethod.DIRECT_PLAY
        ),
        playbackRequestId = requestId,
        qualitySessionId = sessionId
    )

    private fun metrics(watchedMs: Long?) = PlaybackTechnicalInfo(
        playMethod = "Direct Play",
        resolution = "1920x1080",
        frameRate = "25 fps",
        videoCodec = "H.264",
        videoBitrate = "1.0 Mbps",
        audioCodec = "AAC",
        audioChannels = "Stereo",
        audioSampleRate = "48000 Hz",
        container = "MP4",
        bufferHealthMs = null,
        streamUrl = "http://resolver:8090/admin/play/x/stream",
        fileSize = "1.0 MB",
        hasRenderedFirstFrame = true,
        firstFrameMs = 2_616L,
        playbackDurationMs = watchedMs
    )

    @Test
    fun `the exit and the disposal path of one session send exactly one report`() = runTest(dispatcher) {
        val repository = RecordingQualityRepository()
        val reporter = PlaybackQualityReporter(repository)
        val session = ready("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", 11L)

        reporter.report(session, metrics(456_645L), owner, scope)
        reporter.report(session, metrics(456_645L), owner, scope)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, repository.v1Reports.size)
        assertEquals(456_645L, repository.v1Reports.single().playbackDurationMs)
    }

    @Test
    fun `a film change reports the outgoing session once`() = runTest(dispatcher) {
        val repository = RecordingQualityRepository()
        val reporter = PlaybackQualityReporter(repository)
        val outgoing = ready("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", 21L)
        val incoming = ready("cccccccc-cccc-cccc-cccc-cccccccccccc", 22L)

        // The change inside the player reports the session it replaces, then the exit
        // reports the new one. The first session must not appear twice.
        reporter.report(outgoing, metrics(120_000L), owner, scope)
        reporter.report(outgoing, metrics(120_000L), owner, scope)
        reporter.report(incoming, metrics(60_000L), owner, scope)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, repository.v1Reports.size)
        assertEquals(
            listOf("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "cccccccc-cccc-cccc-cccc-cccccccccccc"),
            repository.v1Reports.map { it.sessionId }
        )
    }

    @Test
    fun `a session that lost its owner or its report is never sent`() = runTest(dispatcher) {
        val repository = RecordingQualityRepository()
        val reporter = PlaybackQualityReporter(repository)
        val session = ready("dddddddd-dddd-dddd-dddd-dddddddddddd", 31L)

        reporter.report(session, metrics(30_000L), owner = null, scope)
        reporter.report(session, metrics(30_000L), owner, scope)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, repository.v1Reports.size)
        assertEquals(30_000L, repository.v1Reports.single().playbackDurationMs)
    }

    @Test
    fun `a watched time that was never measured stays out of the payload`() = runTest(dispatcher) {
        val repository = RecordingQualityRepository().apply { version = 2 }
        val reporter = PlaybackQualityReporter(repository)
        val complete = metrics(watchedMs = null).copy(droppedFrames = 0, droppedFramesMeasured = true)
        val session = ready("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee", 41L)

        reporter.report(session, complete, owner, scope)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, repository.v2Reports.size)
        assertNull(repository.v2Reports.single().playbackDurationMs)
        assertEquals(0, repository.v1Reports.size)
    }
}
