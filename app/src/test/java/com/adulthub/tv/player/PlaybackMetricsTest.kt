package com.adulthub.tv.player

import androidx.media3.common.C
import androidx.media3.common.Player
import com.adulthub.tv.BuildConfig
import com.adulthub.tv.data.api.VersionDiscoveryDto
import com.adulthub.tv.data.api.booleanCapability
import com.adulthub.tv.data.api.playbackQualityMetricsVersionOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMetricsTest {

    private fun technicalInfo(
        bufferHealthMs: Long? = null,
        hasRenderedFirstFrame: Boolean = false,
        firstFrameMs: Long? = null,
        rebufferCount: Int = 0,
        rebufferDurationMs: Long = 0L,
        seekResumeCount: Int = 0,
        seekResumeAvgMs: Long? = null,
        seekInstantCount: Int = 0,
        droppedFrames: Int = 0,
        droppedFramesMeasured: Boolean = false
    ) = PlaybackTechnicalInfo(
        playMethod = "Direct Play",
        resolution = "1920x1080",
        frameRate = "25 fps",
        videoCodec = "H.264",
        videoBitrate = "1.0 Mbps",
        audioCodec = "AAC",
        audioChannels = "Stereo",
        audioSampleRate = "48000 Hz",
        container = "MP4",
        bufferHealthMs = bufferHealthMs,
        streamUrl = "https://resolver.example.org/stream",
        fileSize = "1.0 MB",
        droppedFrames = droppedFrames,
        droppedFramesMeasured = droppedFramesMeasured,
        hasRenderedFirstFrame = hasRenderedFirstFrame,
        firstFrameMs = firstFrameMs,
        rebufferCount = rebufferCount,
        rebufferDurationMs = rebufferDurationMs,
        seekResumeCount = seekResumeCount,
        seekResumeAvgMs = seekResumeAvgMs,
        seekInstantCount = seekInstantCount
    )

    @Test
    fun `start seek resume and real rebuffer are separated`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()

        // Initial start buffering is not a rebuffer.
        clock = 1_000L
        tracker.onBuffering()
        clock = 1_500L
        tracker.finishBufferingMeasurement()
        tracker.onRenderedFirstFrame()
        var snapshot = tracker.snapshot()
        assertEquals(1_500L, snapshot.firstFrameMs)
        assertEquals(0, snapshot.rebufferCount)
        assertEquals(0L, snapshot.rebufferDurationMs)

        // Buffering caused by a seek is a seek resume, not a rebuffer.
        clock = 2_000L
        tracker.onSeekDiscontinuity()
        clock = 2_200L
        tracker.onBuffering()
        clock = 2_500L
        tracker.finishBufferingMeasurement()
        snapshot = tracker.snapshot()
        assertEquals(0, snapshot.rebufferCount)
        assertEquals(0L, snapshot.rebufferDurationMs)
        assertEquals(1, snapshot.seekResumeCount)
        assertEquals(500L, snapshot.seekResumeAvgMs)
        assertEquals(300L, snapshot.lastSeekBufferDurationMs)

        // A later stall without a seek is a real rebuffer.
        clock = 3_000L
        tracker.onBuffering()
        clock = 4_500L
        tracker.finishBufferingMeasurement()
        clock = 5_000L
        tracker.onDroppedFrames(3)
        snapshot = tracker.snapshot()
        assertEquals(1, snapshot.rebufferCount)
        assertEquals(1_500L, snapshot.rebufferDurationMs)
        assertTrue(snapshot.droppedFramesMeasured)
        assertEquals(3, snapshot.droppedFrames)
    }

    @Test
    fun `dropped frames stay unknown until the renderer reports a sample`() {
        val tracker = PlaybackMetricsTracker { 0L }
        tracker.resetForAttempt()
        tracker.onRenderedFirstFrame()
        assertFalse(tracker.snapshot().droppedFramesMeasured)

        tracker.onDroppedFrames(0)
        assertTrue(tracker.snapshot().droppedFramesMeasured)
        assertEquals(0, tracker.snapshot().droppedFrames)
    }

    @Test
    fun `buffer health is the actual contiguous value or null when unknown`() {
        assertEquals(12_500L, calculateBufferHealthMs(7_500L, 20_000L, Player.STATE_READY))
        assertEquals(0L, calculateBufferHealthMs(20_000L, 19_500L, Player.STATE_BUFFERING))
        assertNull(calculateBufferHealthMs(C.TIME_UNSET, 20_000L, Player.STATE_READY))
        assertNull(calculateBufferHealthMs(7_500L, C.TIME_UNSET, Player.STATE_READY))
        assertNull(calculateBufferHealthMs(7_500L, 20_000L, Player.STATE_IDLE))
        assertNull(calculateBufferHealthMs(7_500L, 20_000L, Player.STATE_ENDED))
    }

    @Test
    fun `v1 keeps the old shape while v2 omits unmeasured values instead of sending zero`() {
        val unstarted = technicalInfo(bufferHealthMs = null)
        val v1 = buildPlaybackQualityV1("session-12345678", unstarted)
        assertFalse(v1.started)
        assertNull(v1.firstFrameMs)
        assertEquals(0, v1.rebufferCount)
        assertEquals(0, v1.droppedFrames)

        assertFalse(unstarted.isPlaybackQualityV2Complete())
        val v2Unstarted = buildPlaybackQualityV2("session-12345678", unstarted)
        assertFalse(v2Unstarted.started)
        assertNull(v2Unstarted.firstFrameMs)
        assertNull(v2Unstarted.rebufferCount)
        assertNull(v2Unstarted.droppedFrames)
        assertNull(v2Unstarted.seekResumeCount)

        val json = Json {
            encodeDefaults = true
        }
        val encodedUnstarted = json.encodeToString(v2Unstarted)
        assertTrue(encodedUnstarted.contains("\"metrics_version\":2"))
        assertFalse(encodedUnstarted.contains("rebuffer_count"))
        assertFalse(encodedUnstarted.contains("dropped_frames"))
        assertFalse(encodedUnstarted.contains("first_frame_ms"))

        val started = technicalInfo(
            hasRenderedFirstFrame = true,
            firstFrameMs = 850L,
            rebufferCount = 1,
            rebufferDurationMs = 1_500L,
            seekResumeCount = 1,
            seekResumeAvgMs = 500L,
            seekInstantCount = 1,
            droppedFrames = 0,
            droppedFramesMeasured = true
        )
        assertTrue(started.isPlaybackQualityV2Complete())
        val v2Started = buildPlaybackQualityV2("session-12345678", started)
        assertTrue(v2Started.started)
        assertEquals(850, v2Started.firstFrameMs)
        assertEquals(1, v2Started.rebufferCount)
        assertEquals(1_500L, v2Started.rebufferDurationMs)
        assertEquals(1, v2Started.seekResumeCount)
        assertEquals(500, v2Started.seekResumeAvgMs)
        assertEquals(1, v2Started.seekInstantCount)
        assertEquals(0, v2Started.droppedFrames)
        val encodedStarted = json.encodeToString(v2Started)
        assertTrue(encodedStarted.contains("\"dropped_frames\":0"))

        // Without a dropped-frames sample the client must stay on v1 rather than
        // sending a v2 report the 0.8.6 backend would reject.
        val startedWithoutDropped = technicalInfo(
            hasRenderedFirstFrame = true,
            firstFrameMs = 850L,
            droppedFramesMeasured = false
        )
        assertFalse(startedWithoutDropped.isPlaybackQualityV2Complete())
    }

    @Test
    fun `server version capabilities confirm metrics version 2 and video phash`() {
        val json = Json { ignoreUnknownKeys = true }
        val modern = json.decodeFromString<VersionDiscoveryDto>(
            """{"server_version":"0.8.6","capabilities":{"video_phash":true,"playback_quality_metrics_version":2},"endpoints":{"video_phash":"/api/v1/video-phash"}}"""
        )
        assertEquals(2, playbackQualityMetricsVersionOf(modern))
        assertEquals(true, modern.booleanCapability("video_phash"))

        val older = json.decodeFromString<VersionDiscoveryDto>(
            """{"server_version":"0.8.5","capabilities":{"direct_play":true},"endpoints":{}}"""
        )
        assertEquals(1, playbackQualityMetricsVersionOf(older))
        assertEquals(null, older.booleanCapability("video_phash"))
    }

    @Test
    fun `a new attempt cannot inherit the watched time of the previous one`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 1_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 3_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(2_000L, tracker.watchedDurationMs(clock))

        // A retry or the next film inside the same player visit must not inherit the
        // first start: it inflates playback_duration_ms and deflates stalls per hour.
        clock = 60_000L
        tracker.resetForAttempt()
        // Nothing was polled in the new attempt yet, so nothing may be claimed.
        assertNull(tracker.watchedDurationMs(clock))

        clock = 61_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(0L, tracker.watchedDurationMs(clock))
    }

    @Test
    fun `a new attempt starts paused when the viewer was paused`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 1_000L
        tracker.onRenderedFirstFrame()
        clock = 2_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 3_000L
        tracker.trackWatchTick(clock, watching = true)
        tracker.onViewerWantsPlayback(false)

        // The automatic retry of a paused stream must not assume that the viewer
        // wants to watch: playWhenReady is the player's state, not the attempt's.
        clock = 4_000L
        tracker.resetForAttempt()
        clock = 5_000L
        tracker.trackWatchTick(clock, watching = false)
        tracker.onRenderedFirstFrame()
        clock = 6_000L
        tracker.onBuffering()
        tracker.finishBufferingMeasurement()
        val paused = tracker.snapshot()
        assertEquals(0L, tracker.watchedDurationMs(clock))
        assertEquals(0, paused.rebufferCount)

        clock = 7_000L
        tracker.onViewerWantsPlayback(true)
        clock = 8_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 9_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(1_000L, tracker.watchedDurationMs(clock))
    }

    @Test
    fun `watched time credits only a tick that found a playing picture`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()

        // The load before the first frame is not watching, but it is a measurement.
        clock = 1_000L
        tracker.trackWatchTick(clock, watching = false)
        clock = 2_000L
        tracker.trackWatchTick(clock, watching = false)
        assertEquals(0L, tracker.watchedDurationMs(clock))

        // The first playing tick only anchors; credit comes from the gaps between ticks.
        clock = 3_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(0L, tracker.watchedDurationMs(clock))
        clock = 4_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 5_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(2_000L, tracker.watchedDurationMs(clock))
    }

    @Test
    fun `a paused viewer neither watches nor stalls`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 1_000L
        tracker.onRenderedFirstFrame()

        clock = 2_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 3_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(1_000L, tracker.watchedDurationMs(clock))

        tracker.onViewerWantsPlayback(false)
        clock = 93_000L
        tracker.onBuffering()
        tracker.finishBufferingMeasurement()
        var snapshot = tracker.snapshot()
        assertEquals(0, snapshot.rebufferCount)
        assertEquals(0L, snapshot.rebufferDurationMs)
        assertEquals(1_000L, tracker.watchedDurationMs(clock))

        // A seek made while paused moved no picture, so it is neither a resume
        // latency nor an instant seek.
        clock = 94_000L
        tracker.onSeekDiscontinuity()
        clock = 94_500L
        tracker.onBuffering()
        clock = 95_000L
        tracker.finishBufferingMeasurement()
        snapshot = tracker.snapshot()
        assertEquals(0, snapshot.seekResumeCount)
        assertEquals(0, snapshot.seekInstantCount)
        assertNull(snapshot.seekResumeAvgMs)

        // Resuming starts a new window; the 90 paused seconds are never added back.
        tracker.onViewerWantsPlayback(true)
        clock = 96_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 97_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(2_000L, tracker.watchedDurationMs(clock))
    }

    @Test
    fun `a stall that outlives the pause is credited only while the viewer watched`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 1_000L
        tracker.onRenderedFirstFrame()

        clock = 2_000L
        tracker.onBuffering()
        clock = 5_000L
        tracker.onViewerWantsPlayback(false)
        val snapshot = tracker.snapshot()
        assertEquals(1, snapshot.rebufferCount)
        assertEquals(3_000L, snapshot.rebufferDurationMs)
    }

    @Test
    fun `a gap the poll never ran through is not credited`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 10_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 11_000L
        tracker.trackWatchTick(clock, watching = true)

        // The TV slept: no tick for 80 s, then the poll ran again.
        clock = 91_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 92_000L
        tracker.trackWatchTick(clock, watching = true)
        assertEquals(2_000L, tracker.watchedDurationMs(clock))
    }

    @Test
    fun `reading the watched time never consumes it`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        clock = 1_000L
        tracker.trackWatchTick(clock, watching = true)
        clock = 2_000L
        tracker.trackWatchTick(clock, watching = true)

        val first = tracker.watchedDurationMs(clock)
        val second = tracker.watchedDurationMs(clock)
        val hud = tracker.snapshot()
        assertEquals(1_000L, first)
        assertEquals(first, second)
        assertEquals(hud.rebufferCount, tracker.snapshot().rebufferCount)

        // A HUD refresh must not close an open stall nor move its end.
        tracker.onRenderedFirstFrame()
        clock = 3_000L
        tracker.onBuffering()
        clock = 4_000L
        tracker.snapshot()
        tracker.watchedDurationMs(clock)
        val snapshot = tracker.snapshot()
        assertEquals(1, snapshot.rebufferCount)
        assertEquals(1_000L, snapshot.rebufferDurationMs)
    }

    @Test
    fun `an unwatched session sends no duration key and a long one is clamped`() {
        val json = Json { encodeDefaults = true }
        val unwatched = technicalInfo(hasRenderedFirstFrame = true, firstFrameMs = 850L)
        assertNull(unwatched.playbackDurationMs)
        assertFalse(json.encodeToString(buildPlaybackQualityV1("session-tv-null", unwatched)).contains("playback_duration_ms"))
        assertFalse(json.encodeToString(buildPlaybackQualityV2("session-tv-null", unwatched)).contains("playback_duration_ms"))

        val watched = unwatched.copy(playbackDurationMs = 456_645L)
        assertTrue(json.encodeToString(buildPlaybackQualityV1("session-tv-w", watched)).contains("\"playback_duration_ms\":456645"))

        // Out of range would make the backend reject the whole session, not one digit.
        val overstated = unwatched.copy(playbackDurationMs = 999_999_999_999L)
        assertEquals(86_400_000L, buildPlaybackQualityV1("session-tv-max", overstated).playbackDurationMs)
        assertEquals(86_400_000L, buildPlaybackQualityV2("session-tv-max", overstated).playbackDurationMs)
    }

    @Test
    fun `stage4 diagnostic fields serialize cleanly when present and classify errors`() {
        val info = technicalInfo(
            hasRenderedFirstFrame = true,
            firstFrameMs = 420L,
            droppedFrames = 1,
            droppedFramesMeasured = true
        ).copy(
            videoId = "vid-stage4",
            playbackDurationMs = 90_000L,
            errorCategory = classifyPlaybackError(
                androidx.media3.common.PlaybackException(
                    "decode failed",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED
                )
            ),
            bufferProfile = "fast_start",
            bitrateBps = 6_400_000
        )
        val v2 = buildPlaybackQualityV2("session-stage4", info)
        val json = Json { ignoreUnknownKeys = true }
        val encoded = json.encodeToString(v2)
        assertTrue(
            "each flavour must report its own platform: $encoded",
            encoded.contains(""""client_platform":"${BuildConfig.CLIENT_PLATFORM}"""")
        )
        assertTrue(
            "backend rejects client_platform outside web|desktop|android_tv|android|unknown",
            BuildConfig.CLIENT_PLATFORM in setOf("android_tv", "android")
        )
        assertTrue(encoded.contains(""""video_id":"vid-stage4""""))
        assertTrue(encoded.contains(""""playback_duration_ms":90000"""))
        assertTrue(encoded.contains(""""error_category":"decoder""""))
        assertTrue(encoded.contains(""""buffer_profile":"fast_start""""))
        assertTrue(encoded.contains(""""bitrate_bps":6400000"""))

        assertEquals(
            "network",
            classifyPlaybackError(
                androidx.media3.common.PlaybackException(
                    "timeout",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                )
            )
        )
    }
}
