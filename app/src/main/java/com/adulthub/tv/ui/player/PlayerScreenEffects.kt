package com.adulthub.tv.ui.player

import android.app.Activity
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.adulthub.tv.data.local.PreferenceWriteException
import com.adulthub.tv.diagnostics.AppLog as Log
import com.adulthub.tv.player.PhashCoordinator
import com.adulthub.tv.player.PlayerManager
import com.adulthub.tv.player.adultHubVideoId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@OptIn(UnstableApi::class)
@Composable
internal fun PlayerLifecycleEffects(
    activity: Activity?,
    lifecycleOwner: LifecycleOwner?,
    playerManager: PlayerManager,
    viewModel: PlayerViewModel,
    getReportingSessionId: () -> Long?,
    onCancelPendingSeek: () -> Unit = {}
) {
    val latestCancelPendingSeek by rememberUpdatedState(onCancelPendingSeek)
    // Keep screen on during playback
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        PlayerScreenState.isPlayerScreenVisible = true
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            PlayerScreenState.isPlayerScreenVisible = false
        }
    }

    DisposableEffect(activity, playerManager) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                latestCancelPendingSeek()
                playerManager.pause()
                val positionMs = playerManager.currentPositionMs.value
                val sessionId = getReportingSessionId()
                viewModel.playbackReporter.reportProgressNow(
                    positionMs,
                    isPaused = true,
                    sessionId = sessionId
                )
                viewModel.checkpointProgressOnPause(positionMs)
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    // Cleanup when leaving screen
    DisposableEffect(playerManager) {
        onDispose {
            latestCancelPendingSeek()
            viewModel.onExitPlayer(playerManager.currentPositionMs.value, getReportingSessionId())
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun PlayerPlaybackEffects(
    playerManager: PlayerManager,
    viewModel: PlayerViewModel,
    phashCoordinator: PhashCoordinator,
    readyState: PlayerUiState.Ready?,
    isLoadingRandom: Boolean,
    uiState: PlayerUiState,
    getReportingSessionId: () -> Long?,
    onResetPlaybackUi: () -> Unit,
    onShowOsd: () -> Unit,
    onCancelPendingSeek: () -> Unit = {}
) {
    val latestReadyState by rememberUpdatedState(readyState)
    val latestCancelPendingSeek by rememberUpdatedState(onCancelPendingSeek)
    val phashItem = readyState?.item
    DisposableEffect(phashItem?.id) {
        onDispose {
            phashItem?.let { adultHubVideoId(it) }?.let { phashCoordinator.stopObservation(it) }
        }
    }
    // The view model must not hold the player, so it reads the metrics of the session it is
    // about to replace through this seam. Cleared on dispose: a released player has none.
    DisposableEffect(playerManager, viewModel) {
        viewModel.technicalInfoProvider = { info, latency ->
            playerManager.getTechnicalInfo(info, latency)
        }
        onDispose { viewModel.technicalInfoProvider = null }
    }
    // Connect PlayerManager callbacks to ViewModel and PlaybackReporter
    LaunchedEffect(playerManager) {
        // A runtime error often means that the stream address expired. The retry
        // resolves the playback data again instead of reusing the old address.
        playerManager.streamUrlProvider = { itemId, _ ->
            viewModel.resolveFreshStreamUrl(itemId)
        }
        playerManager.onPlaybackReady = { posMs ->
            // The player can be ready while the resume dialog still waits for its
            // answer; the view model keeps the start until the viewer decides.
            viewModel.onPlaybackReady(
                positionMs = posMs,
                canSeek = playerManager.exoPlayer.isCurrentMediaItemSeekable,
                sessionId = getReportingSessionId()
            )
        }
        playerManager.onPlaybackEnded = {
            val session = getReportingSessionId()
            latestReadyState?.let { ready ->
                viewModel.reportPlaybackQuality(
                    ready,
                    playerManager.getTechnicalInfo(ready.playbackInfo, ready.resolverLatencyMs)
                )
            }
            if (viewModel.onPlaybackEnded(playerManager.currentPositionMs.value, session)) {
                latestCancelPendingSeek()
                viewModel.playRandomMovie(currentPositionMs = 0L, reportingSessionId = session)
            }
        }
    }

    // A random video is resolved while the previous one is still loaded. Pausing it
    // keeps the user from hearing a video the screen no longer shows, and a failed
    // request stops it entirely, so audio never continues behind the error dialog.
    LaunchedEffect(isLoadingRandom) {
        if (isLoadingRandom) {
            latestCancelPendingSeek()
            playerManager.pause()
        }
    }
    LaunchedEffect(uiState is PlayerUiState.Error) {
        if (uiState is PlayerUiState.Error) {
            latestCancelPendingSeek()
            playerManager.stop()
        }
    }

    PlayerPlaybackStartEffect(
        playerManager = playerManager,
        viewModel = viewModel,
        readyState = readyState,
        onResetPlaybackUi = onResetPlaybackUi,
        onShowOsd = onShowOsd
    )
    PlayerPlaybackProgressEffects(
        playerManager = playerManager,
        viewModel = viewModel,
        readyState = readyState
    )
    PlayerPlaybackPhashEffect(
        playerManager = playerManager,
        phashCoordinator = phashCoordinator,
        readyState = readyState
    )
}

@Composable
private fun PlayerPlaybackStartEffect(
    playerManager: PlayerManager,
    viewModel: PlayerViewModel,
    readyState: PlayerUiState.Ready?,
    onResetPlaybackUi: () -> Unit,
    onShowOsd: () -> Unit
) {
    // Recompose the UI for metadata/favorite changes without restarting this playback request.
    LaunchedEffect(readyState?.playbackRequestId, playerManager) {
        val state = readyState ?: return@LaunchedEffect
        val info = state.playbackInfo
        // Start reporting session. The view model owns it and knows its id from
        // the first moment, so every cleanup path can stop exactly this session.
        viewModel.startReportingSession(
            itemId = info.itemId,
            mediaSourceId = info.mediaSourceId,
            playSessionId = info.playSessionId,
            playMethod = info.playMethod,
            getCurrentPositionMs = { playerManager.currentPositionMs.value },
            getIsPaused = { !playerManager.isPlaying.value }
        )

        onResetPlaybackUi()
        playerManager.setPlaybackSpeed(1.0f)

        // Prepare ExoPlayer
        playerManager.prepareAndPlay(
            streamUrl = info.streamUrl,
            startPositionMs = state.startPositionMs,
            title = info.title,
            headers = info.headers + mapOf("X-Playback-Session-Id" to state.qualitySessionId),
            itemId = state.item.id
        )

        // If waiting for user to confirm resume from ResumePlaybackDialog, pause immediately
        if (state.pendingResumePositionMs != null && state.pendingResumePositionMs > 0L) {
            playerManager.pause()
        }

        onShowOsd()
    }
}

@Composable
private fun PlayerPlaybackProgressEffects(
    playerManager: PlayerManager,
    viewModel: PlayerViewModel,
    readyState: PlayerUiState.Ready?
) {
    LaunchedEffect(readyState?.playbackRequestId, playerManager) {
        if (readyState == null) return@LaunchedEffect
        while (true) {
            delay(60_000L)
            if (playerManager.isPlaying.value) {
                try {
                    viewModel.checkpointTelegramProgress(playerManager.currentPositionMs.value)
                } catch (_: PreferenceWriteException) {
                    Log.w("PlaybackProgress", "The periodic progress write failed")
                }
            }
        }
    }

    // Track the position for the view model without touching Compose state, so the 1 Hz
    // updates never recompose this screen. The same tick reports a start that was held
    // back by the resume dialog once the playback really plays.
    LaunchedEffect(playerManager) {
        while (true) {
            viewModel.updatePlaybackPosition(
                positionMs = playerManager.currentPositionMs.value,
                isPlaying = playerManager.isPlaying.value
            )
            delay(1_000L)
        }
    }
}

@Composable
private fun PlayerPlaybackPhashEffect(
    playerManager: PlayerManager,
    phashCoordinator: PhashCoordinator,
    readyState: PlayerUiState.Ready?
) {
    LaunchedEffect(readyState?.playbackRequestId, playerManager) {
        val state = readyState ?: return@LaunchedEffect
        delay(8_000L)
        // Buffering can last longer than the initial delay. Wait for actual playback
        // instead of silently skipping pHash for this playback request.
        playerManager.isPlaying.first { it }
        try {
            phashCoordinator.enqueueGeneration(state.item, playerManager.durationMs.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.i("PlaybackPhash", "optional sampling unavailable (${error.javaClass.simpleName})")
        }
    }
}

internal fun handlePlayerRootKeyEvent(
    event: KeyEvent,
    hasPendingResumeDialog: Boolean,
    isOsdVisible: Boolean,
    isPlaybackEnded: Boolean,
    hasPlayerError: Boolean,
    showInfoDialog: Boolean,
    seekStepSec: Int,
    onShowOsd: () -> Unit,
    onSeekBy: (Long) -> Unit
): Boolean {
    if (hasPendingResumeDialog || event.type != KeyEventType.KeyDown) return false
    val canIntercept = !isOsdVisible && !isPlaybackEnded && !hasPlayerError && !showInfoDialog
    if (!canIntercept) return false

    return when (event.key) {
        Key.DirectionCenter, Key.Enter, Key.NumPadEnter,
        Key.DirectionUp, Key.DirectionDown -> {
            onShowOsd()
            true
        }

        Key.DirectionLeft -> {
            onSeekBy(-seekStepSec * 1_000L)
            true
        }

        Key.DirectionRight -> {
            onSeekBy(seekStepSec * 1_000L)
            true
        }

        else -> false
    }
}
