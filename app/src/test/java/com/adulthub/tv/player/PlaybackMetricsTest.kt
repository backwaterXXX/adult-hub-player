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
    fun `a new attempt restarts the measured session clock`() {
        var clock = 0L
        val tracker = PlaybackMetricsTracker { clock }
        tracker.resetForAttempt()
        assertEquals(0L, tracker.sessionStartedAtMs ?: -1L)

        // A retry or the next film inside the same player visit must not inherit the
        // first start: it inflates playback_duration_ms and deflates stalls per hour.
        clock = 60_000L
        tracker.resetForAttempt()
        assertEquals(60_000L, tracker.sessionStartedAtMs ?: -1L)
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
