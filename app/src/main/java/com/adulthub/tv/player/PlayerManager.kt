package com.adulthub.tv.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import com.adulthub.tv.BuildConfig
import com.adulthub.tv.R
import com.adulthub.tv.data.local.BufferProfile
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.resolver.VideoVariant
import com.adulthub.tv.diagnostics.AppLog as Log
import com.adulthub.tv.ui.components.userFacingMessage
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

private const val TAG = "PlayerManager"
private const val SEEK_INCREMENT_MS = 10_000L
private const val POSITION_POLL_INTERVAL_MS = 1_000L
private const val MAX_AUTOMATIC_RETRIES = 3
private const val STABLE_PLAYBACK_MS = 30_000L
private const val QUALITY_SWITCH_TIMEOUT_MS = 20_000L
private const val QUALITY_SWITCH_MAX_PROGRESS_EXTENSIONS = 2
private const val MEDIA_SESSION_ID = "AdultHubTvSession"

/** The header the backend binds playback advice to; the same value goes to the capabilities query. */
private const val PLAYBACK_SESSION_HEADER = "X-Playback-Session-Id"

private data class PlaybackRequest(
    val itemId: String,
    val streamUrl: String,
    val title: String?,
    val headers: Map<String, String>
)

private enum class QualitySwitchPhase { CANDIDATE, RESTORING }

private data class PendingQualitySwitch(
    val previousRequest: PlaybackRequest,
    val previousQuality: VideoVariant?,
    val positionMs: Long,
    val resumePlayback: Boolean,
    val continuation: CancellableContinuation<Boolean>,
    var phase: QualitySwitchPhase = QualitySwitchPhase.CANDIDATE
)

@UnstableApi
class PlayerManager(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val bufferProfile: BufferProfile = BufferProfile.STANDARD,
    // Must be the application-wide client that carries CleartextOriginInterceptor and
    // PlaybackPolicyInterceptor. The manager never builds its own client, so a stream
    // cannot bypass the cleartext policy.
    private val httpClient: OkHttpClient,
    // Adaptive buffering for Android TV. The mobile client passes nothing and keeps the viewer's
    // profile verbatim. DefaultLoadControl is immutable and ExoPlayer has no buffer knob at
    // runtime, so the answer is read while this player is constructed and becomes the decision for
    // *this* playback. A source that allows a live reserve can still revise it mid-film through
    // TvAdaptiveLoadControl, which only ever asks the loader for more material; rebuilding a
    // running player to apply a later answer would restart the film, which costs the viewer more
    // than the reserve it saves.
    private val bufferWindowSource: TvBufferWindowSource = NoTvBufferAdvice,
    connectivitySource: PlaybackConnectivitySource? = null,
    private val enableNetworkRecovery: Boolean = BuildConfig.FLAVOR == "tv"
) {
    val exoPlayer: ExoPlayer

    // The durations this player was built with, and the origin they came from.
    val bufferWindow: TvBufferWindow
    private val ownsConnectivitySource = connectivitySource == null && enableNetworkRecovery
    private val activeConnectivitySource: PlaybackConnectivitySource = when {
        connectivitySource != null -> connectivitySource
        enableNetworkRecovery -> AndroidPlaybackConnectivitySource(context)
        else -> NoPlaybackConnectivity
    }
    private var mediaSession: MediaSession? = null
    private var positionPollJob: Job? = null
    private var pendingSeekCompletionJob: Job? = null
    private var lastKnownPositionMs = 0L
    private var playbackRequest: PlaybackRequest? = null
    private var pendingQualitySwitch: PendingQualitySwitch? = null
    private var qualitySwitchTimeoutJob: Job? = null
    private var released = false
    private val metrics = PlaybackMetricsTracker()
    private val recoveryCoordinator = PlaybackRecoveryCoordinator(
        scope = coroutineScope,
        connectivitySource = activeConnectivitySource,
        config = PlaybackRecoveryCoordinator.Config(
            enableNetworkRecovery = enableNetworkRecovery,
            maxAutomaticRetries = MAX_AUTOMATIC_RETRIES,
            stablePlaybackMs = STABLE_PLAYBACK_MS
        ),
        // Without a request there is no address to fall back to, and an empty one must never
        // reach the player: the coordinator reads that as a failed refresh and keeps the budget.
        resolveStreamUrl = { itemId, positionMs ->
            playbackRequest?.let { request ->
                resolveRetryStreamUrl(
                    provider = streamUrlProvider,
                    itemId = itemId,
                    positionMs = positionMs,
                    fallbackUrl = request.streamUrl
                )
            }
        },
        isPlaybackIntended = { !released && exoPlayer.playWhenReady },
        listener = object : PlaybackRecoveryCoordinator.Listener {
            override fun onRetryStatus(attempt: Int, maxAttempts: Int) {
                _retryStatus.value = context.getString(R.string.player_retry_status, attempt, maxAttempts)
            }

            override fun onClearRetryStatus() {
                _retryStatus.value = null
            }

            override fun onStartPlayback(target: PlaybackRecoveryCoordinator.Target) {
                if (released) return
                val resumePlayback = exoPlayer.playWhenReady
                val currentRequest = playbackRequest
                playbackRequest = currentRequest?.copy(streamUrl = target.streamUrl)
                    ?: PlaybackRequest(target.itemId, target.streamUrl, target.title, target.headers)
                try {
                    startPlayback(
                        streamUrl = target.streamUrl,
                        startPositionMs = target.positionMs,
                        title = target.title,
                        headers = target.headers,
                        resetPlaybackSpeed = false,
                        resumePlayback = resumePlayback
                    )
                } catch (error: IllegalArgumentException) {
                    _retryStatus.value = null
                    _errorMessage.value = friendlyPrepareError(error)
                    Log.w(TAG, "Automatic retry preparation failed (${error.javaClass.simpleName})")
                } catch (error: IllegalStateException) {
                    _retryStatus.value = null
                    _errorMessage.value = friendlyPrepareError(error)
                    Log.w(TAG, "Automatic retry preparation failed (${error.javaClass.simpleName})")
                }
            }

            override fun onRefreshFailed(target: PlaybackRecoveryCoordinator.Target) {
                _retryStatus.value = null
                val message = context.getString(R.string.player_error_stream_address_refresh)
                _errorMessage.value = message
                onPlaybackError?.invoke(message)
                Log.w(TAG, "Automatic retry failed because the stream address could not be refreshed")
            }
        }
    )

    /** The quality variant the player was told to play, when the server describes it. */
    @Volatile var activeQuality: VideoVariant? = null
        private set

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            metrics.videoDecoderName = decoderName
            Log.i(TAG, "Video decoder initialized: $decoderName")
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            metrics.audioDecoderName = decoderName
            Log.i(TAG, "Audio decoder initialized: $decoderName")
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            metrics.onDroppedFrames(droppedFrames)
        }
    }

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    /** Bumped on every seek/media change so the Info HUD drops its old buffer sample. */
    private val _seekRevision = MutableStateFlow(0L)
    val seekRevision: StateFlow<Long> = _seekRevision.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _retryStatus = MutableStateFlow<String?>(null)
    val retryStatus: StateFlow<String?> = _retryStatus.asStateFlow()

    var onPlaybackReady: ((positionMs: Long) -> Unit)? = null
    var onPlaybackEnded: (() -> Unit)? = null
    var onPlaybackError: ((error: String) -> Unit)? = null

    /** Detaches the view before the player is released. */
    var onBeforeRelease: (() -> Unit)? = null

    /** Receives the real player position so the TV seek preview can retire when the seek lands. */
    var onPlayerPositionChanged: ((positionMs: Long) -> Unit)? = null

    /** Cancels pending TV seek work before a new media source replaces the current one. */
    var onPlaybackReplaced: (() -> Unit)? = null

    /**
     * Provides a fresh stream URL for an automatic retry.
     *
     * A runtime error often means that the stream URL expired. The retry asks the
     * owner of the playback for a new address instead of reusing the old one.
     */
    var streamUrlProvider: (suspend (itemId: String, positionMs: Long) -> String?)? = null

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            _playbackState.value = playbackState
            val dur = exoPlayer.duration
            if (dur > 0L) {
                _durationMs.value = dur
            }

            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    metrics.onBuffering()
                    pendingSeekCompletionJob?.cancel()
                    pendingSeekCompletionJob = null
                }

                Player.STATE_READY -> {
                    metrics.finishBufferingMeasurement()
                    // The retry budget is not reset here: a stream that reaches READY for a
                    // moment and fails again would otherwise retry forever. It is reset once
                    // the playback ran long enough to count as stable.
                    recoveryCoordinator.onStreamReady()
                    _errorMessage.value = null
                    metrics.onReadyLogged()
                    // The backend binds advice to the stream it has served bytes on, so reaching ready
                    // is the first moment an answer can describe the film being watched, and the ask
                    // sent while it was being prepared can only be answered for some other stream.
                    // Only a build with the live reserve reports this, and the source spends the
                    // sighting on one ask for this film, so a box that reaches ready again after every
                    // rebuffer does not ask again. The released path sends no request this site sent
                    // before.
                    if (bufferWindowSource.liveReserveAllowed) bufferWindowSource.noteStreamReady(liveBitrateBps())
                    updateKnownPosition(exoPlayer.currentPosition)
                    val currentPos = lastKnownPositionMs
                    notifyPlayerPosition(currentPos)
                    onPlaybackReady?.invoke(currentPos)
                    pendingQualitySwitch?.let { pending ->
                        finishQualitySwitch(pending.phase == QualitySwitchPhase.CANDIDATE)
                    }
                }

                Player.STATE_ENDED -> {
                    metrics.finishBufferingMeasurement()
                    recoveryCoordinator.onStopOrRelease()
                    // An ended stream is a finished switch: without this the switch would hang
                    // until the timeout, which would then replay the previous source.
                    pendingQualitySwitch?.let { pending ->
                        finishQualitySwitch(pending.phase == QualitySwitchPhase.CANDIDATE)
                    }
                    onPlaybackEnded?.invoke()
                }

                Player.STATE_IDLE -> metrics.finishBufferingMeasurement()
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                metrics.onSeekDiscontinuity()
                _seekRevision.update { it + 1 }
                updateKnownPosition(newPosition.positionMs)
                notifyPlayerPosition(newPosition.positionMs)
                pendingSeekCompletionJob?.cancel()
                pendingSeekCompletionJob = coroutineScope.launch(Dispatchers.Main) {
                    delay(SEEK_BUFFER_CORRELATION_WINDOW_MS)
                    metrics.finishSeekWithoutBuffering()
                    pendingSeekCompletionJob = null
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                startPositionPolling()
            } else {
                stopPositionPolling()
                updateKnownPosition(exoPlayer.currentPosition)
                notifyPlayerPosition(lastKnownPositionMs)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // The intent to play, not isPlaying, decides whether a stall can be seen:
            // isPlaying also goes false while buffering, which must stay a stall.
            metrics.onViewerWantsPlayback(playWhenReady)
            if (!playWhenReady) {
                recoveryCoordinator.onPaused()
            }
        }

        override fun onRenderedFirstFrame() {
            metrics.onRenderedFirstFrame()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "ExoPlayer error: ${error.errorCodeName} (${error.errorCode})")
            metrics.onError(error)
            updateKnownPosition(exoPlayer.currentPosition)
            val qualitySwitch = pendingQualitySwitch
            if (qualitySwitch != null && qualitySwitch.phase == QualitySwitchPhase.CANDIDATE) {
                // Preparation failures arrive asynchronously through this listener. Keep
                // the last working source as the active request and prepare it again.
                if (restoreQualitySwitch(qualitySwitch)) return
                // Let the ordinary error path report that playback could not recover.
            } else if (qualitySwitch != null) {
                // The previous source also failed to prepare; complete the request and
                // let the ordinary playback error path display the failure.
                finishQualitySwitch(false)
            }
            if (recoveryCoordinator.onPlaybackError(isTransient(error))) return
            _retryStatus.value = null
            val diagnosticMessage = formatPlaybackErrorMessage(context, error)
            _errorMessage.value = diagnosticMessage
            onPlaybackError?.invoke(diagnosticMessage)
        }
    }

    init {
        bufferWindow = chosenBufferWindow()
        metrics.activeBufferProfileId = bufferWindow.telemetryId
        // No decoder extension (e.g. media3-decoder-ffmpeg) is bundled, so hardware-to-
        // software fallback relies on setEnableDecoderFallback plus the platform c2.*
        // software codecs; an extension renderer mode without an extension is a no-op.
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                bufferWindow.minBufferMs,
                bufferWindow.maxBufferMs,
                bufferWindow.playbackStartMs,
                bufferWindow.rebufferMs
            )
            .setBackBuffer(bufferWindow.backBufferMs, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        // Only a source that says so may revise a running player, and the wrapper can only ever ask
        // for more material inside the bounds this control was built with. The permission is the
        // source's and not the built window's: that window is frozen on the line above, while the
        // advice that describes this film arrives during it. Without the flag the player holds the
        // exact LoadControl this file shipped before the live path existed.
        val reserveControl = if (bufferWindowSource.liveReserveAllowed) {
            TvAdaptiveLoadControl(
                delegate = loadControl,
                built = bufferWindow,
                liveWindow = ::liveBufferWindow,
                bitrateBps = ::liveBitrateBps,
                liveEpoch = { _seekRevision.value },
                onReserveRevised = { metrics.activeBufferProfileId = it.telemetryId }
            )
        } else {
            loadControl
        }

        exoPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setLoadControl(reserveControl)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
            .apply {
                addListener(playerListener)
                addAnalyticsListener(analyticsListener)
                playWhenReady = true
            }

        try {
            mediaSession = MediaSession.Builder(context, exoPlayer)
                .setId(MEDIA_SESSION_ID)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Could not initialize MediaSession (${e.javaClass.simpleName})")
        }
    }

    /**
     * Advice is optional in the strongest sense: the profile the viewer chose is a complete
     * answer on its own. So the only thing that can displace it here is a window the loader would
     * have rejected — arriving at the builder with it would cost playback, and cost it with an
     * error the viewer cannot act on.
     */
    private fun chosenBufferWindow(): TvBufferWindow {
        val manual = TvBufferWindow.manual(bufferProfile)
        val candidate = bufferWindowSource.windowFor(bufferProfile, bitrateBps = null)?.normalized()
        return when {
            candidate == null -> manual

            !candidate.isAcceptedByLoadControl() -> {
                Log.w(TAG, "Adaptive buffer window inconsistent, keeping ${manual.profileId}")
                manual
            }

            else -> candidate
        }
    }

    /**
     * Tells the buffering policy which rate the next decision should price its reserve in.
     *
     * Never called for a seek: a seek moves inside the same source, so it changes the bytes the
     * player must refill but not the window that is right for them, and re-asking there would
     * spend a request on an event the viewer causes several times a minute.
     */
    private fun noteActiveBitrate() {
        bufferWindowSource.noteSourceBitrate(liveBitrateBps())
    }

    /** The rate of the variant the player was told to pull, which is what a reserve costs in bytes. */
    private fun liveBitrateBps(): Long? = activeQuality?.bitrate ?: activeQuality?.estimatedAverageBitrate

    /**
     * The reserve the source stands behind for the film this player is pulling, priced in the bytes
     * of the variant actually selected.
     *
     * Read while the loader decides, because that is the only moment a `DefaultLoadControl` can
     * still change its mind. Nothing here may throw or block: the answer is whether bytes keep
     * arriving. A window the builder would have rejected, or one that came from the viewer's own
     * profile rather than from advice, is not a revision — the built thresholds stand.
     */
    private fun liveBufferWindow(): TvBufferWindow? {
        val candidate = runCatching { bufferWindowSource.windowFor(bufferProfile, liveBitrateBps()) }
            .getOrNull()?.normalized() ?: return null
        return candidate.takeIf {
            it.origin == TvBufferWindowOrigin.ADVICE && it.isAcceptedByLoadControl()
        }
    }

    /**
     * Names the film this player is about to pull bytes for, with the session those bytes carry.
     *
     * The screen names the film it navigated to, and a player that changes film in place leaves that
     * name behind — which is the difference between sizing a reserve from the stream the viewer
     * watches and sizing it from the one they left.
     */
    private fun noteStreamedScope(request: PlaybackRequest) {
        if (request.itemId.isBlank()) return
        runCatching {
            bufferWindowSource.noteStreamedScope(request.itemId, request.headers[PLAYBACK_SESSION_HEADER])
        }
    }

    fun prepareAndPlay(
        streamUrl: String,
        startPositionMs: Long = 0L,
        title: String? = null,
        headers: Map<String, String> = emptyMap(),
        itemId: String = ""
    ) {
        finishQualitySwitch(false)
        pendingSeekCompletionJob?.cancel()
        pendingSeekCompletionJob = null
        _retryStatus.value = null
        activeQuality = null
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        val copiedHeaders = headers.toMap()
        val request = PlaybackRequest(itemId, streamUrl, title, copiedHeaders)
        playbackRequest = request
        lastKnownPositionMs = safeStartMs
        _currentPositionMs.value = safeStartMs
        recoveryCoordinator.onNewMedia(
            PlaybackRecoveryCoordinator.Target(
                itemId = itemId,
                streamUrl = streamUrl,
                title = title,
                headers = copiedHeaders,
                positionMs = safeStartMs
            )
        )
        // The film is named before the rate is noted, because noting the rate is what asks the
        // server: an ask sent before this line would go out under the session of the film the viewer
        // has just left, and the answer to it is worth nothing here.
        noteStreamedScope(request)
        noteActiveBitrate()
        try {
            startPlayback(streamUrl, safeStartMs, title, copiedHeaders, resetPlaybackSpeed = true, resumePlayback = true)
        } catch (error: Exception) {
            _errorMessage.value = friendlyPrepareError(error)
            Log.w(TAG, "Playback preparation failed (${error.javaClass.simpleName})")
        }
    }

    /**
     * Swaps the stream to another quality variant of the same video.
     *
     * The position, the play/pause intent, the volume and the speed stay as they are;
     * only the source changes, so playback never stops first. If the new source cannot
     * be prepared, the previous working address is restored. Returns false when the
     * swap failed even after the restore attempt.
     */
    suspend fun switchQualityStream(streamUrl: String, variant: VideoVariant?): Boolean {
        val request = playbackRequest ?: return false
        if (pendingQualitySwitch != null) return false
        val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val resumePlayback = exoPlayer.playWhenReady
        return suspendCancellableCoroutine { continuation ->
            val pending = PendingQualitySwitch(
                previousRequest = request,
                previousQuality = activeQuality,
                positionMs = positionMs,
                resumePlayback = resumePlayback,
                continuation = continuation
            )
            pendingQualitySwitch = pending
            scheduleQualitySwitchTimeout(pending)
            // A pending automatic retry belongs to the old source and must not race the swap.
            recoveryCoordinator.onQualitySwitchStarted()
            playbackRequest = request.copy(streamUrl = streamUrl)
            recoveryCoordinator.onQualityStreamUpdated(streamUrl)
            activeQuality = variant
            // A different rendition is a different byte cost for the same reserve. The running
            // player keeps its window; this is the evidence for the next one.
            noteActiveBitrate()
            try {
                startPlayback(streamUrl, positionMs, request.title, request.headers, resetPlaybackSpeed = false, resumePlayback = resumePlayback)
            } catch (error: Exception) {
                Log.w(TAG, "Quality switch preparation failed (${error.javaClass.simpleName})")
                restoreQualitySwitch(pending)
            }
            continuation.invokeOnCancellation {
                if (pendingQualitySwitch === pending) {
                    pendingQualitySwitch = null
                    qualitySwitchTimeoutJob?.cancel()
                    qualitySwitchTimeoutJob = null
                }
            }
        }
    }

    private fun restoreQualitySwitch(pending: PendingQualitySwitch): Boolean {
        if (released) {
            finishQualitySwitch(false)
            return false
        }
        pending.phase = QualitySwitchPhase.RESTORING
        scheduleQualitySwitchTimeout(pending)
        playbackRequest = pending.previousRequest
        recoveryCoordinator.onQualityStreamUpdated(pending.previousRequest.streamUrl)
        activeQuality = pending.previousQuality
        noteActiveBitrate()
        try {
            startPlayback(
                streamUrl = pending.previousRequest.streamUrl,
                startPositionMs = pending.positionMs,
                title = pending.previousRequest.title,
                headers = pending.previousRequest.headers,
                resetPlaybackSpeed = false,
                resumePlayback = pending.resumePlayback
            )
            return true
        } catch (error: Exception) {
            Log.w(TAG, "Could not restore previous stream (${error.javaClass.simpleName})")
            finishQualitySwitch(false)
            return false
        }
    }

    private fun finishQualitySwitch(succeeded: Boolean) {
        val pending = pendingQualitySwitch ?: return
        pendingQualitySwitch = null
        qualitySwitchTimeoutJob?.cancel()
        qualitySwitchTimeoutJob = null
        if (!pending.continuation.isActive) return
        // Plain Dispatchers.Main always queues, so the waiting switch resumes in its own
        // frame. Resuming inline would run it inside prepareAndPlay or release on the
        // Main.immediate scope, before that call finished its own bookkeeping.
        coroutineScope.launch(Dispatchers.Main) {
            if (pending.continuation.isActive) pending.continuation.resume(succeeded)
        }
    }

    private fun scheduleQualitySwitchTimeout(pending: PendingQualitySwitch) {
        qualitySwitchTimeoutJob?.cancel()
        qualitySwitchTimeoutJob = coroutineScope.launch(Dispatchers.Main) {
            // A lighter variant of a still transcoding file can need far longer than one window
            // to reach READY. Extra windows are granted only while bytes keep arriving, which
            // tells a slow stream apart from a stalled one.
            var transferredBytesAtLastCheck = 0L
            var progressExtensions = 0
            while (true) {
                delay(QUALITY_SWITCH_TIMEOUT_MS)
                if (pendingQualitySwitch !== pending || released) return@launch
                if (pending.phase != QualitySwitchPhase.CANDIDATE) {
                    Log.w(TAG, "Restoring previous stream timed out")
                    finishQualitySwitch(false)
                    return@launch
                }
                val transferred = metrics.totalBytesTransferred.get()
                val progressed = transferred > transferredBytesAtLastCheck
                transferredBytesAtLastCheck = transferred
                if (progressed && progressExtensions < QUALITY_SWITCH_MAX_PROGRESS_EXTENSIONS) {
                    progressExtensions += 1
                    Log.i(TAG, "Quality switch is still downloading; extending the timeout")
                    continue
                }
                Log.w(TAG, "Quality switch timed out; restoring previous stream")
                restoreQualitySwitch(pending)
                return@launch
            }
        }
    }

    private fun startPlayback(
        streamUrl: String,
        startPositionMs: Long,
        title: String?,
        headers: Map<String, String>,
        resetPlaybackSpeed: Boolean,
        resumePlayback: Boolean
    ) {
        check(!released) { "Cannot start playback after PlayerManager.release()" }
        onPlaybackReplaced?.invoke()
        _errorMessage.value = null
        _durationMs.value = 0L
        _seekRevision.update { it + 1 }
        pendingSeekCompletionJob?.cancel()
        pendingSeekCompletionJob = null
        metrics.resetForAttempt()
        if (resetPlaybackSpeed) {
            exoPlayer.setPlaybackSpeed(1.0f)
        }
        stopPositionPolling()

        val initialUrl = streamUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid stream URL")
        val initialOrigin = "${initialUrl.scheme}://${initialUrl.host}:${initialUrl.port}"
        val httpDataSourceFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent("${BuildConfig.CLIENT_NAME}/${BuildConfig.VERSION_NAME} (${BuildConfig.DEVICE_NAME})")
            .setDefaultRequestProperties(
                headers + mapOf(
                    PLAYBACK_POLICY_ORIGIN_HEADER to initialOrigin,
                    PLAYBACK_POLICY_HEADERS_HEADER to headers.keys.joinToString(",")
                )
            )

        val trackingDataSourceFactory = androidx.media3.datasource.DataSource.Factory {
            FileSizeTrackingDataSource(
                upstream = httpDataSourceFactory.createDataSource(),
                onFileSize = { size -> if (size > 0L) metrics.streamFileSizeBytes = size },
                onContentType = { contentType -> metrics.streamContentType = contentType },
                onBytesTransferred = { count -> metrics.totalBytesTransferred.addAndGet(count.toLong()) }
            )
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(trackingDataSourceFactory)
        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(title ?: "Video")
            .build()

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(streamUrl))
            .setMediaMetadata(mediaMetadata)
            .build()

        val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        exoPlayer.setMediaSource(mediaSource, safeStartMs)
        exoPlayer.prepare()
        lastKnownPositionMs = safeStartMs
        _currentPositionMs.value = safeStartMs
        recoveryCoordinator.updatePosition(safeStartMs)

        exoPlayer.playWhenReady = resumePlayback
    }

    /**
     * Maps a preparation failure to the dialog line a viewer sees.
     *
     * ExoPlayer's [PlaybackException] messages are technical (parsing, DRM, codec
     * internals) and must not reach the friendly line of the error dialog; the
     * generic unknown error is shown instead. Transport failures keep the copy of
     * [userFacingMessage].
     */
    private fun friendlyPrepareError(error: Exception): String = when (error) {
        is PlaybackException -> context.getString(R.string.player_error_unknown)
        else -> error.userFacingMessage(context, R.string.player_error_prepare)
    }

    private fun updateKnownPosition(positionMs: Long) {
        if (positionMs < 0L) return
        if (positionMs > 0L || _playbackState.value != Player.STATE_IDLE) {
            lastKnownPositionMs = positionMs
            _currentPositionMs.value = positionMs
            recoveryCoordinator.updatePosition(positionMs)
        }
    }

    private fun isTransient(error: PlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_TIMEOUT -> true

        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> hasTransientHttpStatus(error)

        else -> false
    }

    fun play() {
        exoPlayer.play()
        if (exoPlayer.playbackState == Player.STATE_IDLE && _errorMessage.value == null) {
            recoveryCoordinator.onResumedWhenIdle()
        }
    }

    fun pause() {
        exoPlayer.pause()
        recoveryCoordinator.onPaused()
    }

    /**
     * Stops the current playback without starting another one.
     *
     * A screen that shows a playback error uses this, so the previous media cannot
     * keep playing audio behind the dialog. A running retry and a pending quality
     * switch belong to the stopped playback and end with it.
     */
    fun stop() {
        if (released) return
        onPlaybackReplaced?.invoke()
        finishQualitySwitch(false)
        recoveryCoordinator.onStopOrRelease()
        // Teardown closes the measurement windows with the playback: a seek correlation that outlived
        // the stopped stream would still credit an instant resume nobody is watching any more.
        pendingSeekCompletionJob?.cancel()
        pendingSeekCompletionJob = null
        playbackRequest = null
        activeQuality = null
        _retryStatus.value = null
        stopPositionPolling()
        exoPlayer.stop()
        _isPlaying.value = false
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun toggleMute() {
        val muted = !_isMuted.value
        _isMuted.value = muted
        exoPlayer.volume = if (muted) 0f else 1f
    }

    fun seekTo(positionMs: Long) {
        val duration = _durationMs.value
        val targetPos = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        exoPlayer.seekTo(targetPos)
        lastKnownPositionMs = targetPos
        _currentPositionMs.value = targetPos
        recoveryCoordinator.updatePosition(targetPos)
    }

    fun seekBy(deltaMs: Long) {
        val current = if (_playbackState.value != Player.STATE_IDLE) exoPlayer.currentPosition else lastKnownPositionMs
        val duration = exoPlayer.duration
        val target = if (duration > 0L) {
            (current + deltaMs).coerceIn(0L, duration)
        } else {
            (current + deltaMs).coerceAtLeast(0L)
        }
        exoPlayer.seekTo(target)
        lastKnownPositionMs = target
        _currentPositionMs.value = target
        recoveryCoordinator.updatePosition(target)
    }

    fun setPlaybackSpeed(speed: Float) {
        exoPlayer.setPlaybackSpeed(speed)
    }

    private fun notifyPlayerPosition(positionMs: Long) {
        if (positionMs >= 0L) {
            onPlayerPositionChanged?.invoke(positionMs)
        }
    }

    private fun startPositionPolling() {
        if (positionPollJob?.isActive == true) return
        positionPollJob = coroutineScope.launch(Dispatchers.Main) {
            try {
                while (isActive) {
                    val pos = exoPlayer.currentPosition
                    updateKnownPosition(pos)
                    notifyPlayerPosition(lastKnownPositionMs)
                    val dur = exoPlayer.duration
                    if (dur > 0L && _durationMs.value != dur) {
                        _durationMs.value = dur
                    }
                    val watching = _playbackState.value == Player.STATE_READY && _isPlaying.value
                    val now = SystemClock.elapsedRealtime()
                    recoveryCoordinator.trackPlayback(now, watching)
                    // Watched seconds are credited from this tick only: the poll runs while
                    // the player plays, so its cadence bounds what can be claimed.
                    metrics.trackWatchTick(now, watching)
                    delay(POSITION_POLL_INTERVAL_MS)
                }
            } catch (e: CancellationException) {
                // Expected when polling cancelled
            }
        }
    }

    private fun stopPositionPolling() {
        recoveryCoordinator.stopTrackingPlayback()
        // Every path that stops the poll also ends the watched stretch: a pause, a stop,
        // a release or the report taken right after one of them.
        metrics.finishWatching()
        positionPollJob?.cancel()
        positionPollJob = null
    }

    fun release() {
        if (released) return
        released = true
        onPlaybackReplaced?.invoke()
        onPlaybackReplaced = null
        onPlayerPositionChanged = null
        finishQualitySwitch(false)
        // The view is detached before the player is released, so the view never
        // holds a released player.
        runCatching { onBeforeRelease?.invoke() }
        onBeforeRelease = null
        recoveryCoordinator.onStopOrRelease()
        if (ownsConnectivitySource) {
            activeConnectivitySource.release()
        }
        // Retired while the listener is still attached, so no window of this playback can report
        // a measurement after the player it measured is gone.
        pendingSeekCompletionJob?.cancel()
        pendingSeekCompletionJob = null
        playbackRequest = null
        _retryStatus.value = null
        stopPositionPolling()
        exoPlayer.removeListener(playerListener)
        exoPlayer.removeAnalyticsListener(analyticsListener)
        try {
            mediaSession?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MediaSession (${e.javaClass.simpleName})")
        }
        mediaSession = null
        exoPlayer.release()
    }

    fun getTechnicalInfo(
        playbackInfo: PlaybackInfo,
        resolverLatencyMs: Long? = null,
        reportedVariant: VideoVariant? = null
    ): PlaybackTechnicalInfo = metrics.buildTechnicalInfo(
        exoPlayer = exoPlayer,
        playbackInfo = playbackInfo,
        resolverLatencyMs = resolverLatencyMs,
        variant = activeQuality ?: reportedVariant,
        totalRetryCount = recoveryCoordinator.retryCount
    )
}

private fun hasTransientHttpStatus(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return cause.responseCode == 408 || cause.responseCode == 429 || cause.responseCode in 500..599
        }
        cause = cause.cause
    }
    return false
}
