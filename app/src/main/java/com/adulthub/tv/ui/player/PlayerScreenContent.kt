package com.adulthub.tv.ui.player

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.player.PhashUiStatus
import com.adulthub.tv.player.PlaybackTechnicalInfo
import com.adulthub.tv.player.PlayerManager
import com.adulthub.tv.ui.theme.NeonPink
import kotlinx.coroutines.delay

@Composable
internal fun BoxScope.PlayerStatusBanners(
    retryStatus: String?,
    qualityMessage: String?,
    isQualitySwitching: Boolean
) {
    if (retryStatus != null) {
        Text(
            text = retryStatus.orEmpty(),
            color = Color.White,
            fontSize = 18.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 32.dp)
                .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                .padding(horizontal = 20.dp, vertical = 14.dp)
        )
    }

    qualityMessage?.let { message ->
        Text(
            text = message,
            color = Color.White,
            fontSize = 16.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 32.dp)
                .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                .padding(horizontal = 20.dp, vertical = 12.dp)
        )
    }

    if (isQualitySwitching) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.6f))
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                com.adulthub.tv.ui.components.LoadingIndicator()
                Text(
                    text = stringResource(R.string.player_changing_quality),
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun BoxScope.PlayerReadyContent(
    state: PlayerUiState.Ready,
    playerManager: PlayerManager,
    playerViewHolder: MutableState<PlayerView?>,
    viewModel: PlayerViewModel,
    mobileControls: Boolean,
    isPlaying: Boolean,
    isMuted: Boolean,
    playbackState: Int,
    durationMs: Long,
    isLoadingRandom: Boolean,
    isOsdVisible: Boolean,
    seekFeedback: String?,
    seekStepSec: Int,
    nextSeekStepSeconds: Int,
    seekPreviewPositionMs: Long?,
    playbackSpeed: Float,
    resizeMode: Int,
    qualityState: PlayerQualityState,
    playPauseFocusRequester: FocusRequester,
    phashStatus: PhashUiStatus?,
    hiddenPhashStatusMessage: String?,
    showInfoDialog: Boolean,
    isPlaybackEnded: Boolean,
    playerError: String?,
    retryMessage: String?,
    reportingSessionId: Long?,
    seekFeedbackLabel: (Long) -> String,
    onShowOsd: () -> Unit,
    onResetOsdTimer: () -> Unit,
    onSeekFeedback: (String) -> Unit,
    onSeekRelativeTv: (Int) -> Unit,
    onSeekToAbsolute: (Long) -> Unit,
    onCancelPendingSeek: () -> Unit,
    onPlaybackSpeedChange: (Float) -> Unit,
    onResizeModeChange: (Int) -> Unit,
    onToggleInfoDialog: () -> Unit,
    onQualitySelected: (String) -> Unit,
    onRetryRuntimeError: (PlayerUiState.Ready) -> Unit,
    onClearRetryMessage: () -> Unit,
    onExitPlayer: (Long) -> Unit
) {
    // Video Surface
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                this.resizeMode = resizeMode
                player = playerManager.exoPlayer
                playerViewHolder.value = this
            }
        },
        update = { view ->
            view.player = playerManager.exoPlayer
            view.resizeMode = resizeMode
        },
        modifier = Modifier.fillMaxSize()
    )

    val onPlayPauseClick: () -> Unit = {
        val pauseRequested = playerManager.isPlaying.value
        playerManager.togglePlayPause()
        val positionMs = playerManager.currentPositionMs.value
        viewModel.playbackReporter.reportProgressNow(
            positionMs,
            pauseRequested,
            reportingSessionId
        )
        if (pauseRequested) viewModel.checkpointProgressOnPause(positionMs)
    }
    val onMobileSeekRelative: (Long) -> Unit = { deltaMs ->
        playerManager.seekBy(deltaMs)
        onSeekFeedback(seekFeedbackLabel(deltaMs))
        viewModel.playbackReporter.reportProgressNow(
            playerManager.currentPositionMs.value,
            !playerManager.isPlaying.value,
            reportingSessionId
        )
    }
    val onSpeedChange: (Float) -> Unit = { newSpeed ->
        onPlaybackSpeedChange(newSpeed)
        playerManager.setPlaybackSpeed(newSpeed)
    }
    val isBuffering = playbackState == Player.STATE_BUFFERING || isLoadingRandom

    // Use a touch-first overlay on phones. The TV overlay is designed for a remote.
    if (mobileControls) {
        MobilePlayerOverlay(
            title = state.item.title,
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            positionFlow = playerManager.currentPositionMs,
            durationMs = durationMs,
            isOsdVisible = isOsdVisible,
            onShowOsd = onShowOsd,
            onInteraction = onResetOsdTimer,
            onPlayPauseClick = onPlayPauseClick,
            onSeekRelative = onMobileSeekRelative,
            onSeekTo = onSeekToAbsolute,
            isMuted = isMuted,
            onMuteClick = { playerManager.toggleMute() },
            onRandomClick = {
                onCancelPendingSeek()
                viewModel.playRandomMovie(playerManager.currentPositionMs.value, reportingSessionId)
            },
            onInfoClick = onToggleInfoDialog,
            onBackClick = { onExitPlayer(playerManager.currentPositionMs.value) },
            isFavorite = state.item.isFavorite,
            onToggleFavorite = viewModel::toggleFavorite,
            playbackSpeed = playbackSpeed,
            onPlaybackSpeedChange = onSpeedChange,
            resizeMode = resizeMode,
            onResizeModeChange = onResizeModeChange,
            seekFeedback = seekFeedback,
            seekStepSec = seekStepSec,
            qualityOptions = qualityState.options,
            isQualitySwitching = qualityState.isSwitching,
            qualityLoadFailed = qualityState.qualityUnavailableMessage != null,
            onQualitySelected = onQualitySelected,
            onQualityRetry = { viewModel.retryQualityFetch() }
        )
    } else {
        PlayerOverlay(
            title = state.item.title,
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            positionFlow = playerManager.currentPositionMs,
            durationMs = durationMs,
            isOsdVisible = isOsdVisible,
            seekFeedback = seekFeedback,
            playPauseFocusRequester = playPauseFocusRequester,
            onResetOsdTimer = onResetOsdTimer,
            onPlayPauseClick = onPlayPauseClick,
            isMuted = isMuted,
            onMuteClick = { playerManager.toggleMute() },
            onSeekRelative = onSeekRelativeTv,
            onSeekTo = onSeekToAbsolute,
            onRandomClick = {
                onCancelPendingSeek()
                viewModel.playRandomMovie(playerManager.currentPositionMs.value, reportingSessionId)
            },
            onInfoClick = onToggleInfoDialog,
            onBackClick = { onExitPlayer(playerManager.currentPositionMs.value) },
            isFavorite = state.item.isFavorite,
            onToggleFavorite = { viewModel.toggleFavorite() },
            nextSeekStepSeconds = nextSeekStepSeconds,
            seekPreviewPositionMs = seekPreviewPositionMs,
            playbackSpeed = playbackSpeed,
            onPlaybackSpeedChange = onSpeedChange,
            resizeMode = resizeMode,
            onResizeModeChange = onResizeModeChange,
            qualityOptions = qualityState.options,
            isQualitySwitching = qualityState.isSwitching,
            qualityLoadFailed = qualityState.qualityUnavailableMessage != null,
            onQualitySelected = onQualitySelected,
            onQualityRetry = { viewModel.retryQualityFetch() }
        )
    }

    phashStatus?.takeIf { it.message != hiddenPhashStatusMessage }?.let { status ->
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(20.dp)
                .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
            Text(
                text = status.message,
                color = if (status.terminal && status.message.contains("failed", true)) Color(0xFFFFB4AB) else NeonPink,
                fontSize = 12.sp,
                maxLines = 2
            )
        }
    }

    // Technical Playback Info HUD overlay. Its sampler and state live in this
    // small composable so refreshing the buffer value never recomposes the player.
    PlaybackInfoOverlayHost(
        state = state,
        playerManager = playerManager,
        viewModel = viewModel,
        visible = showInfoDialog,
        isMobile = mobileControls
    )

    // Fallback if playback ended and next random movie could not be started or resolved
    if (isPlaybackEnded && !isLoadingRandom) {
        PlaybackErrorDialog(
            errorMessage = stringResource(R.string.player_error_no_random),
            onRetry = {
                if (!isLoadingRandom) {
                    onCancelPendingSeek()
                    viewModel.playRandomMovie(currentPositionMs = 0L, reportingSessionId = reportingSessionId)
                }
            },
            onBack = { onExitPlayer(playerManager.currentPositionMs.value) }
        )
    }

    // Resume Playback Dialog (Local Telegram or Jellyfin direct play)
    val pendingResume = state.pendingResumePositionMs
    if (pendingResume != null && pendingResume > 0L) {
        ResumePlaybackDialog(
            resumePositionMs = pendingResume,
            onResume = {
                viewModel.onResumeDialogHandled()
                onCancelPendingSeek()
                playerManager.seekTo(pendingResume)
                playerManager.play()
            },
            onStartFromBeginning = {
                viewModel.onResumeDialogHandled()
                onCancelPendingSeek()
                playerManager.seekTo(0L)
                playerManager.play()
            }
        )
    }

    // Runtime Playback Exception Dialog
    playerError?.let { err ->
        LaunchedEffect(err) { onClearRetryMessage() }
        PlaybackErrorDialog(
            errorMessage = err,
            retryMessage = retryMessage,
            onRetry = { onRetryRuntimeError(state) },
            onBack = { onExitPlayer(playerManager.currentPositionMs.value) }
        )
    }
}

@Composable
private fun PlaybackInfoOverlayHost(
    state: PlayerUiState.Ready,
    playerManager: PlayerManager,
    viewModel: PlayerViewModel,
    visible: Boolean,
    isMobile: Boolean
) {
    val seekRevision by playerManager.seekRevision.collectAsStateWithLifecycle()
    var technicalInfo by remember(state.playbackRequestId, seekRevision) {
        mutableStateOf<PlaybackTechnicalInfo?>(null)
    }
    LaunchedEffect(visible, state.playbackRequestId, seekRevision) {
        // A seek or a new film removes the old sample before the next local read.
        technicalInfo = null
        if (!visible) return@LaunchedEffect
        while (true) {
            technicalInfo = playerManager.getTechnicalInfo(
                playbackInfo = state.playbackInfo,
                resolverLatencyMs = state.resolverLatencyMs,
                reportedVariant = viewModel.activeVariant()
            )
            delay(400L)
        }
    }
    technicalInfo?.let { info ->
        PlaybackInfoOverlay(
            technicalInfo = info,
            isMobile = isMobile
        )
    }
}
