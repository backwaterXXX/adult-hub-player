package com.adulthub.tv.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.adulthub.tv.BuildConfig
import com.adulthub.tv.R
import com.adulthub.tv.data.api.PlaybackQualityReportDto
import com.adulthub.tv.data.api.PlaybackQualityReportV2Dto
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.resolver.VideoVariant
import com.adulthub.tv.data.resolver.formatBitrate
import com.adulthub.tv.data.resolver.formatQualityDescriptor
import com.adulthub.tv.diagnostics.AppLog as Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val DIAG_TAG = "PlayerManager"
private const val MIN_TRUSTWORTHY_FILE_SIZE_BYTES = 1024L * 1024L
internal const val SEEK_BUFFER_CORRELATION_WINDOW_MS = 3_000L

/**
 * Upper bound for one credited stretch of watching.
 *
 * Watched time is credited between position ticks (PlayerManager.POSITION_POLL_INTERVAL_MS),
 * so a stretch longer than two ticks cannot be evidence of a moving picture - it means the
 * poll did not run (screen off, task killed, player paused between callbacks).
 */
internal const val MAX_CREDITED_WATCH_INTERVAL_MS = 2_000L

data class PlaybackTechnicalInfo(
    val playMethod: String,
    val resolution: String,
    val frameRate: String,
    val videoCodec: String,
    val videoBitrate: String,
    val audioCodec: String,
    val audioChannels: String,
    val audioSampleRate: String,
    val container: String,
    /** Real contiguous buffer ahead, or null when the player has no usable sample. */
    val bufferHealthMs: Long?,
    val streamUrl: String,
    val fileSize: String,
    val retryCount: Int = 0,
    val resolverLatencyMs: Long? = null,
    val decoderMode: String = "Hardware (HW)",
    val droppedFrames: Int = 0,
    val droppedFramesMeasured: Boolean = false,
    val hasRenderedFirstFrame: Boolean = false,
    val firstFrameMs: Long? = null,
    val rebufferCount: Int = 0,
    val rebufferDurationMs: Long = 0L,
    val lastSeekBufferDurationMs: Long? = null,
    val seekResumeMs: Long? = null,
    val seekResumeAvgMs: Long? = null,
    val seekResumeCount: Int = 0,
    val seekInstantCount: Int = 0,
    val qualityLabel: String = "Unknown",
    val downloadRate: String = "Unknown",
    val videoId: String? = null,
    /**
     * Seconds the viewer actually watched: a playing picture, excluding the wait for the
     * first frame, every user pause, every seek and every buffering stretch. This is the
     * `playback_duration_ms` denominator the backend uses for stalls per hour.
     */
    val playbackDurationMs: Long? = null,
    val errorCategory: String? = null,
    val bufferProfile: String? = null,
    val bitrateBps: Int? = null
)

internal class PlaybackMetricsTracker(
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    var preparingStartedAt: Long? = null
    var lastErrorCategory: String? = null

    // Written from the loader thread when a live reserve revises a running player, read by the
    // reporter thread, so it cannot be cached in a register on either side.
    @Volatile
    var activeBufferProfileId: String? = null
    var readyLoggedForCurrentMedia = false
    var videoDecoderName: String? = null
    var audioDecoderName: String? = null
    var totalDroppedFrames = 0
    var droppedFramesMeasured = false
        private set
    var firstFrameMs: Long? = null
    var hasRenderedFirstFrame = false
    private var bufferingStartedAtMs: Long? = null
    private var rebufferCount = 0
    private var totalRebufferDurationMs = 0L
    private var pendingSeekAtMs: Long? = null
    private var seekBufferingStartedAtMs: Long? = null
    private var lastSeekBufferDurationMs: Long? = null

    // Full seek -> resume latency: from the seek discontinuity until playback
    // is READY again. Seeks that never trigger buffering (back-buffer hits)
    // resume instantly and are counted separately.
    private var pendingSeekResumeAtMs: Long? = null
    private var seekResumeCount = 0
    private var totalSeekResumeMs = 0L
    private var lastSeekResumeMs: Long? = null
    private var seekInstantCount = 0

    // Watched time: disjoint stretches between position ticks during which the player
    // really had a moving picture. Nothing is derived from the wall clock, so a pause,
    // a seek wait or a buffering stretch cannot inflate the stalls-per-hour denominator.
    private var totalWatchedMs = 0L
    private var watchingSinceMs: Long? = null
    private var watchTicksObserved = 0

    // Mirrors Player.playWhenReady. A stall that starts while the viewer is paused was
    // never seen, and a seek made while paused never resumed a picture. The intent belongs
    // to the player, not to one attempt, so resetForAttempt leaves it alone: onPlayWhenReadyChanged
    // reports every change, including the one a new attempt makes when it resumes.
    @Volatile private var viewerWantsPlayback = true

    @Volatile var streamFileSizeBytes: Long? = null

    @Volatile var streamContentType: String? = null

    // Written from the ExoPlayer loader thread and read on the main thread, so a plain
    // volatile += would lose increments between the read and the write-back.
    val totalBytesTransferred = AtomicLong()
    private var downloadRateSampleBytes = 0L
    private var downloadRateSampleAtMs = 0L
    private var lastDownloadRateBps: Long? = null

    fun resetForAttempt() {
        streamFileSizeBytes = null
        streamContentType = null
        videoDecoderName = null
        audioDecoderName = null
        // Playback statistics always describe the current attempt. Automatic retries therefore
        // restart the counters as well, otherwise several attempts are reported as one session
        // and the buffering of a retry is counted as a rebuffer of the previous attempt. The
        // watched-time clock restarts with them so that the stalls-per-hour numerator and
        // denominator always describe the same window.
        totalDroppedFrames = 0
        droppedFramesMeasured = false
        firstFrameMs = null
        hasRenderedFirstFrame = false
        bufferingStartedAtMs = null
        rebufferCount = 0
        totalRebufferDurationMs = 0L
        pendingSeekAtMs = null
        seekBufferingStartedAtMs = null
        lastSeekBufferDurationMs = null
        pendingSeekResumeAtMs = null
        seekResumeCount = 0
        totalSeekResumeMs = 0L
        lastSeekResumeMs = null
        seekInstantCount = 0
        totalWatchedMs = 0L
        watchingSinceMs = null
        watchTicksObserved = 0
        totalBytesTransferred.set(0L)
        downloadRateSampleBytes = 0L
        downloadRateSampleAtMs = 0L
        lastDownloadRateBps = null
        preparingStartedAt = nowMs()
        lastErrorCategory = null
        readyLoggedForCurrentMedia = false
    }

    fun onError(error: PlaybackException) {
        lastErrorCategory = classifyPlaybackError(error)
    }

    fun onBuffering() {
        val now = nowMs()
        val seekAt = pendingSeekAtMs
        if (seekAt != null) {
            // Buffering right after a seek belongs to the seek measurement, not
            // to the real rebuffer counter.
            if (seekBufferingStartedAtMs == null) seekBufferingStartedAtMs = now
            pendingSeekAtMs = null
            return
        }
        if (hasRenderedFirstFrame && viewerWantsPlayback && bufferingStartedAtMs == null) {
            bufferingStartedAtMs = now
            rebufferCount++
        }
    }

    /**
     * Credits watched time from the position poll of the player.
     *
     * Only a tick that found the player READY and playing earns credit, and only for the gap
     * since the previous tick. A longer gap than [MAX_CREDITED_WATCH_INTERVAL_MS] is dropped
     * rather than guessed at: it proves the poll was not running, so nothing can claim a
     * picture was moving through it.
     */
    fun trackWatchTick(now: Long, watching: Boolean) {
        watchTicksObserved += 1
        if (!watching) {
            closeWatchingWindow(now)
            return
        }
        creditWatched(now)
        watchingSinceMs = now
    }

    /**
     * Reports the viewer pressing play or pause.
     *
     * Pausing closes the watched stretch, settles a buffering stretch that had already been
     * counted, and abandons a pending seek measurement: a seek made while paused resumes no
     * picture, so neither its latency nor an "instant" verdict may be recorded.
     */
    fun onViewerWantsPlayback(wants: Boolean) {
        if (wants == viewerWantsPlayback) return
        viewerWantsPlayback = wants
        if (wants) return
        val now = nowMs()
        closeWatchingWindow(now)
        bufferingStartedAtMs?.let { startedAt ->
            totalRebufferDurationMs += (now - startedAt).coerceAtLeast(0L)
            bufferingStartedAtMs = null
        }
        pendingSeekAtMs = null
        pendingSeekResumeAtMs = null
        seekBufferingStartedAtMs = null
    }

    /** Closes the open watched stretch, for a path that stops polling without a callback. */
    fun finishWatching() {
        closeWatchingWindow(nowMs())
    }

    private fun creditWatched(now: Long) {
        val since = watchingSinceMs ?: return
        val gap = now - since
        if (gap in 1L..MAX_CREDITED_WATCH_INTERVAL_MS) totalWatchedMs += gap
    }

    private fun closeWatchingWindow(now: Long) {
        creditWatched(now)
        watchingSinceMs = null
    }

    /**
     * Watched seconds of the current attempt, or null when the poll never ran.
     *
     * Null keeps the key out of the report, so the backend stores NULL instead of a zero
     * that would read as "watched nothing" rather than "was not measured".
     */
    fun watchedDurationMs(now: Long = nowMs()): Long? {
        if (watchTicksObserved == 0 && watchingSinceMs == null) return null
        val open = watchingSinceMs?.let { if (now - it in 1L..MAX_CREDITED_WATCH_INTERVAL_MS) now - it else 0L } ?: 0L
        return (totalWatchedMs + open).coerceAtMost(86_400_000L)
    }

    fun onDroppedFrames(droppedFrames: Int) {
        if (droppedFrames < 0) return
        totalDroppedFrames += droppedFrames
        droppedFramesMeasured = true
    }

    fun finishSeekWithoutBuffering() {
        if (pendingSeekAtMs == null) return
        pendingSeekAtMs = null
        // The settle window elapsed without a BUFFERING event. This seek used
        // data already in the back buffer and can now be counted as instant -
        // but only for a viewer who was playing. A paused seek moved no picture,
        // so its measurement is abandoned instead of being credited later.
        if (viewerWantsPlayback) countInstantSeekResume() else pendingSeekResumeAtMs = null
    }

    fun onSeekDiscontinuity() {
        if (hasRenderedFirstFrame) {
            pendingSeekAtMs = nowMs()
            // A pending measurement from an earlier seek that never correlated
            // with buffering was an instant resume as well.
            if (pendingSeekResumeAtMs != null) countInstantSeekResume()
            pendingSeekResumeAtMs = pendingSeekAtMs
        }
    }

    private fun countInstantSeekResume() {
        pendingSeekResumeAtMs = null
        seekInstantCount++
        Log.i(DIAG_TAG, "seek_resume_instant=true instant_total=$seekInstantCount")
    }

    fun onRenderedFirstFrame() {
        val now = nowMs()
        preparingStartedAt?.let { startedAt ->
            if (firstFrameMs == null) firstFrameMs = now - startedAt
            Log.i(DIAG_TAG, "first_frame_ms=$firstFrameMs")
        }
        hasRenderedFirstFrame = true
        preparingStartedAt = null
    }

    fun onReadyLogged() {
        if (!readyLoggedForCurrentMedia) {
            readyLoggedForCurrentMedia = true
            preparingStartedAt?.let { startedAt ->
                Log.i(DIAG_TAG, "media_ready_ms=${nowMs() - startedAt}")
            }
        }
    }

    fun finishBufferingMeasurement() {
        val now = nowMs()
        bufferingStartedAtMs?.let { startedAt ->
            val durationMs = (now - startedAt).coerceAtLeast(0L)
            totalRebufferDurationMs += durationMs
            Log.i(DIAG_TAG, "rebuffer_event_ms=$durationMs total_rebuffers=$rebufferCount")
            bufferingStartedAtMs = null
        }
        seekBufferingStartedAtMs?.let { startedAt ->
            lastSeekBufferDurationMs = (now - startedAt).coerceAtLeast(0L)
            Log.i(DIAG_TAG, "seek_buffer_ms=$lastSeekBufferDurationMs")
            seekBufferingStartedAtMs = null
            // Only a seek-correlated buffering proves the seek refetched data;
            // the READY that closes it is the moment playback resumed.
            pendingSeekResumeAtMs?.let { seekAt ->
                // "Resumed" is only true for a viewer who wanted to play. A seek made while
                // paused loaded data without ever showing a moving picture.
                if (viewerWantsPlayback) {
                    lastSeekResumeMs = (now - seekAt).coerceAtLeast(0L)
                    seekResumeCount++
                    totalSeekResumeMs += lastSeekResumeMs ?: 0L
                    val avgMs = totalSeekResumeMs / seekResumeCount
                    Log.i(
                        DIAG_TAG,
                        "seek_resume_ms=$lastSeekResumeMs avg_ms=$avgMs buffered_total=$seekResumeCount instant_total=$seekInstantCount"
                    )
                } else {
                    Log.i(DIAG_TAG, "seek_resume_skipped_paused=true")
                }
                pendingSeekResumeAtMs = null
            }
        }
    }

    private fun avgSeekResumeMs(): Long? = if (seekResumeCount > 0) totalSeekResumeMs / seekResumeCount else null

    /**
     * Measures the download speed between two HUD refreshes.
     *
     * Only bytes that actually arrived are counted. Before the first usable sample the
     * rate stays unknown, and a sample without transferred bytes keeps the last known
     * value instead of claiming a speed that was not measured.
     */
    private fun sampleDownloadRateBps(): Long? {
        val now = nowMs()
        val bytes = totalBytesTransferred.get()
        if (downloadRateSampleAtMs == 0L) {
            downloadRateSampleAtMs = now
            downloadRateSampleBytes = bytes
            return null
        }
        val elapsedMs = now - downloadRateSampleAtMs
        if (elapsedMs < 500L) return lastDownloadRateBps
        val deltaBytes = bytes - downloadRateSampleBytes
        downloadRateSampleAtMs = now
        downloadRateSampleBytes = bytes
        if (deltaBytes > 0L) {
            lastDownloadRateBps = deltaBytes * 8_000L / elapsedMs
        }
        return lastDownloadRateBps
    }

    fun snapshot(): PlaybackMetricsSnapshot = PlaybackMetricsSnapshot(
        hasRenderedFirstFrame = hasRenderedFirstFrame,
        firstFrameMs = firstFrameMs,
        rebufferCount = rebufferCount,
        rebufferDurationMs = totalRebufferDurationMs +
            (bufferingStartedAtMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L),
        seekResumeCount = seekResumeCount,
        seekResumeAvgMs = avgSeekResumeMs(),
        seekInstantCount = seekInstantCount,
        lastSeekBufferDurationMs = lastSeekBufferDurationMs,
        droppedFrames = totalDroppedFrames,
        droppedFramesMeasured = droppedFramesMeasured
    )

    @OptIn(UnstableApi::class)
    fun buildTechnicalInfo(
        exoPlayer: ExoPlayer,
        playbackInfo: PlaybackInfo,
        resolverLatencyMs: Long?,
        variant: VideoVariant?,
        totalRetryCount: Int
    ): PlaybackTechnicalInfo {
        val videoFormat = exoPlayer.videoFormat
        val audioFormat = exoPlayer.audioFormat

        val decoderLabel = decoderMode(videoDecoderName, audioDecoderName)
        val playMethodLabel = playMethod(playbackInfo.streamUrl)

        val res = if (videoFormat != null && videoFormat.width > 0 && videoFormat.height > 0) {
            "${videoFormat.width}x${videoFormat.height}"
        } else {
            "Unknown"
        }

        val fps = if (videoFormat != null && videoFormat.frameRate > 0) {
            String.format(Locale.US, "%.1f fps", videoFormat.frameRate)
        } else {
            "Unknown"
        }

        val vCodec = formatVideoCodec(videoFormat?.sampleMimeType, videoFormat?.codecs)

        val fileSizeForBitrate = streamFileSizeBytes ?: playbackInfo.fileSizeBytes
        val durationMs = exoPlayer.duration.takeIf { it > 0L } ?: playbackInfo.durationMs ?: 0L
        val estimatedBitrate = fileSizeForBitrate?.takeIf { it > 0L && durationMs > 0L }
            ?.let { (it * 8_000L / durationMs).coerceAtLeast(1L).toInt() }
        // Bitrate hierarchy: what the decoder reports, then what the server knows about
        // the variant, then what the file size implies. None of them is ever guessed as 0.
        val contentBitrate = videoFormat?.bitrate?.takeIf { it > 0 }?.toLong()
            ?: variant?.bitrate
            ?: variant?.estimatedAverageBitrate
            ?: estimatedBitrate?.toLong()
        val vBitrate = contentBitrate?.let {
            val text = if (it >= 1_000_000L) {
                String.format(Locale.US, "%.1f Mbps", it / 1_000_000.0)
            } else {
                "${it / 1000} kbps"
            }
            if (videoFormat?.bitrate?.let { value -> value > 0 } == true) text else "~$text"
        } ?: "Unknown"

        val aCodec = formatAudioCodec(audioFormat?.sampleMimeType)

        val channels = when (audioFormat?.channelCount) {
            1 -> "Mono (1.0)"
            2 -> "Stereo (2.0)"
            6 -> "5.1 Surround"
            8 -> "7.1 Surround"
            else -> if (audioFormat?.channelCount != null && audioFormat.channelCount > 0) "${audioFormat.channelCount} ch" else "Unknown"
        }

        val sampleRate = if (audioFormat != null && audioFormat.sampleRate > 0) {
            "${audioFormat.sampleRate} Hz"
        } else {
            "Unknown"
        }

        val path = runCatching { Uri.parse(playbackInfo.streamUrl).path.orEmpty() }.getOrDefault("")
        val container = listOfNotNull(playbackInfo.container, streamContentType, path.substringAfterLast('.', ""))
            .firstNotNullOfOrNull(::containerLabel) ?: "Unknown"

        val bufferHealth = calculateBufferHealthMs(
            currentPositionMs = exoPlayer.currentPosition,
            bufferedPositionMs = exoPlayer.bufferedPosition,
            playbackState = exoPlayer.playbackState
        )

        return PlaybackTechnicalInfo(
            playMethod = playMethodLabel,
            resolution = res,
            frameRate = fps,
            videoCodec = vCodec,
            videoBitrate = vBitrate,
            audioCodec = aCodec,
            audioChannels = channels,
            audioSampleRate = sampleRate,
            container = container,
            bufferHealthMs = bufferHealth,
            streamUrl = playbackInfo.streamUrl,
            fileSize = formatFileSize(
                streamFileSizeBytes ?: playbackInfo.fileSizeBytes?.takeIf { it >= MIN_TRUSTWORTHY_FILE_SIZE_BYTES }
            ),
            retryCount = totalRetryCount,
            resolverLatencyMs = resolverLatencyMs,
            decoderMode = decoderLabel,
            droppedFrames = totalDroppedFrames,
            droppedFramesMeasured = droppedFramesMeasured,
            hasRenderedFirstFrame = hasRenderedFirstFrame,
            firstFrameMs = firstFrameMs,
            rebufferCount = rebufferCount,
            rebufferDurationMs = totalRebufferDurationMs +
                (bufferingStartedAtMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L),
            lastSeekBufferDurationMs = lastSeekBufferDurationMs,
            seekResumeMs = lastSeekResumeMs,
            seekResumeAvgMs = avgSeekResumeMs(),
            seekResumeCount = seekResumeCount,
            seekInstantCount = seekInstantCount,
            qualityLabel = variant?.let(::formatQualityDescriptor) ?: "Unknown",
            downloadRate = formatBitrate(sampleDownloadRateBps()) ?: "Unknown",
            videoId = playbackInfo.itemId.takeIf { it.isNotBlank() },
            playbackDurationMs = watchedDurationMs(),
            errorCategory = lastErrorCategory,
            bufferProfile = activeBufferProfileId,
            bitrateBps = contentBitrate?.coerceIn(1L, 500_000_000L)?.toInt()
        )
    }
}

internal fun classifyPlaybackError(error: PlaybackException): String = when (error.errorCode) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "decoder"

    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "http"

    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_TIMEOUT -> "network"

    else -> "unknown"
}

internal data class PlaybackMetricsSnapshot(
    val hasRenderedFirstFrame: Boolean,
    val firstFrameMs: Long?,
    val rebufferCount: Int,
    val rebufferDurationMs: Long,
    val seekResumeCount: Int,
    val seekResumeAvgMs: Long?,
    val seekInstantCount: Int,
    val lastSeekBufferDurationMs: Long?,
    val droppedFrames: Int,
    val droppedFramesMeasured: Boolean
)

/**
 * The actual contiguous buffer ahead of the playhead. Unknown positions stay
 * null instead of being replaced by an invented zero or a smoothed value.
 */
internal fun buildPlaybackQualityV1(
    sessionId: String,
    metrics: PlaybackTechnicalInfo
): PlaybackQualityReportDto = PlaybackQualityReportDto(
    sessionId = sessionId,
    started = metrics.firstFrameMs != null || metrics.hasRenderedFirstFrame,
    firstFrameMs = metrics.firstFrameMs?.coerceIn(0L, 3_600_000L)?.toInt(),
    rebufferCount = metrics.rebufferCount.coerceAtLeast(0),
    rebufferDurationMs = metrics.rebufferDurationMs.coerceIn(0L, 43_200_000L),
    seekResumeCount = metrics.seekResumeCount.coerceAtLeast(0),
    seekResumeAvgMs = metrics.seekResumeAvgMs?.coerceIn(0L, 3_600_000L)?.toInt(),
    seekInstantCount = metrics.seekInstantCount.coerceAtLeast(0),
    droppedFrames = metrics.droppedFrames.coerceAtLeast(0),
    retryCount = metrics.retryCount.coerceIn(0, 1_000),
    clientPlatform = BuildConfig.CLIENT_PLATFORM,
    videoId = metrics.videoId?.trim()?.takeIf { it.isNotBlank() }?.take(160),
    playbackDurationMs = metrics.playbackDurationMs?.coerceIn(0L, 86_400_000L),
    errorCategory = metrics.errorCategory,
    bufferProfile = metrics.bufferProfile?.trim()?.takeIf { it.isNotBlank() }?.take(32),
    bitrateBps = metrics.bitrateBps?.coerceIn(0, 500_000_000)
)

/**
 * The 0.8.6 backend rejects a v2 report whose non-nullable counters were not
 * measured. Use v2 only when playback started and the renderer delivered a
 * dropped-frames sample; otherwise keep the historical v1 payload.
 */
internal fun PlaybackTechnicalInfo.isPlaybackQualityV2Complete(): Boolean = (firstFrameMs != null || hasRenderedFirstFrame) && droppedFramesMeasured

/**
 * Metrics that the player did not observe stay null and are omitted from JSON,
 * never replaced by zero. Call only when [isPlaybackQualityV2Complete] is true;
 * the remaining nullable latency fields may still be absent.
 */
internal fun buildPlaybackQualityV2(
    sessionId: String,
    metrics: PlaybackTechnicalInfo
): PlaybackQualityReportV2Dto {
    val started = metrics.firstFrameMs != null || metrics.hasRenderedFirstFrame
    val seekCount = metrics.seekResumeCount.coerceAtLeast(0)
    return PlaybackQualityReportV2Dto(
        sessionId = sessionId,
        started = started,
        metricsVersion = 2,
        firstFrameMs = metrics.firstFrameMs?.coerceIn(0L, 3_600_000L)?.toInt(),
        rebufferCount = if (started) metrics.rebufferCount.coerceAtLeast(0) else null,
        rebufferDurationMs = if (started) metrics.rebufferDurationMs.coerceIn(0L, 43_200_000L) else null,
        seekResumeCount = if (started) seekCount else null,
        seekResumeAvgMs = if (started && seekCount > 0) {
            metrics.seekResumeAvgMs?.coerceIn(0L, 3_600_000L)?.toInt()
        } else {
            null
        },
        seekInstantCount = if (started) metrics.seekInstantCount.coerceAtLeast(0) else null,
        droppedFrames = if (metrics.droppedFramesMeasured) metrics.droppedFrames.coerceAtLeast(0) else null,
        retryCount = metrics.retryCount.coerceIn(0, 1_000),
        clientPlatform = BuildConfig.CLIENT_PLATFORM,
        videoId = metrics.videoId?.trim()?.takeIf { it.isNotBlank() }?.take(160),
        playbackDurationMs = metrics.playbackDurationMs?.coerceIn(0L, 86_400_000L),
        errorCategory = metrics.errorCategory,
        bufferProfile = metrics.bufferProfile?.trim()?.takeIf { it.isNotBlank() }?.take(32),
        bitrateBps = metrics.bitrateBps?.coerceIn(0, 500_000_000)
    )
}

internal fun calculateBufferHealthMs(
    currentPositionMs: Long,
    bufferedPositionMs: Long,
    playbackState: Int,
    timeUnset: Long = C.TIME_UNSET
): Long? = when {
    playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED -> null
    currentPositionMs == timeUnset || bufferedPositionMs == timeUnset -> null
    currentPositionMs < 0L || bufferedPositionMs < 0L -> null
    else -> (bufferedPositionMs - currentPositionMs).coerceAtLeast(0L)
}

internal fun formatPlaybackErrorMessage(context: Context, error: PlaybackException): String {
    val friendlyMessage = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            context.getString(R.string.player_error_network)

        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            context.getString(R.string.player_error_server)

        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ->
            context.getString(R.string.player_error_decoder)

        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
            context.getString(R.string.player_error_audio_output)

        else -> context.getString(R.string.player_error_unknown)
    }
    val failureStage = when {
        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            context.getString(R.string.player_stage_server_response)

        error.errorCodeName.startsWith("ERROR_CODE_IO_") -> context.getString(R.string.player_stage_network)

        error.errorCodeName.startsWith("ERROR_CODE_PARSING_") -> context.getString(R.string.player_stage_media_format)

        error.errorCodeName.contains("DECOD", ignoreCase = true) -> context.getString(R.string.player_stage_video_decoder)

        error.errorCodeName.startsWith("ERROR_CODE_AUDIO_TRACK_") -> context.getString(R.string.player_stage_audio_output)

        else -> context.getString(R.string.player_stage_playback)
    }
    return context.getString(
        R.string.player_error_diagnostic,
        friendlyMessage,
        failureStage,
        error.errorCodeName
    )
}

private fun formatVideoCodec(sampleMimeType: String?, codecs: String?): String = when {
    sampleMimeType?.contains("avc", ignoreCase = true) == true ||
        codecs?.contains("avc", ignoreCase = true) == true -> "H.264 (AVC)"

    sampleMimeType?.contains("hevc", ignoreCase = true) == true ||
        codecs?.contains("hevc", ignoreCase = true) == true -> "H.265 (HEVC)"

    sampleMimeType?.contains("vp9", ignoreCase = true) == true -> "VP9"

    sampleMimeType?.contains("av01", ignoreCase = true) == true -> "AV1"

    !sampleMimeType.isNullOrBlank() -> sampleMimeType

    else -> "Unknown"
}

private fun formatAudioCodec(sampleMimeType: String?): String = when {
    sampleMimeType?.contains("mp4a", ignoreCase = true) == true ||
        sampleMimeType?.contains("aac", ignoreCase = true) == true -> "AAC"

    sampleMimeType?.contains("ac3", ignoreCase = true) == true -> "AC-3"

    sampleMimeType?.contains("eac3", ignoreCase = true) == true -> "E-AC-3"

    sampleMimeType?.contains("opus", ignoreCase = true) == true -> "Opus"

    !sampleMimeType.isNullOrBlank() -> sampleMimeType

    else -> "Unknown"
}

private fun formatFileSize(bytes: Long?): String {
    if (bytes == null || bytes <= 0L) return "Unknown"
    if (bytes < MIN_TRUSTWORTHY_FILE_SIZE_BYTES) return "Unknown"

    val megabytes = bytes / (1024.0 * 1024.0)
    return if (megabytes >= 1024.0) {
        String.format(Locale.US, "%.1f GB", megabytes / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", megabytes)
    }
}

private fun containerLabel(value: String): String? = when (value.substringBefore(';').trim().lowercase()) {
    "mkv", "matroska", "video/x-matroska" -> "MKV"
    "mp4", "m4v", "video/mp4", "application/mp4" -> "MP4"
    "webm", "video/webm" -> "WebM"
    "mov", "video/quicktime" -> "MOV"
    "m3u8", "hls", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "HLS"
    "avi", "video/x-msvideo" -> "AVI"
    "mpeg", "mpg", "video/mpeg" -> "MPEG"
    else -> null
}
