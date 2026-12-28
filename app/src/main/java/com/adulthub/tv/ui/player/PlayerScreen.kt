package com.adulthub.tv.ui.player

import android.app.Activity
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.di.PLAYBACK_HTTP_CLIENT
import com.adulthub.tv.player.PhashCoordinator
import com.adulthub.tv.player.PlayerManager
import com.adulthub.tv.player.TvBufferWindowSource
import com.adulthub.tv.player.adultHubVideoId
import com.adulthub.tv.ui.theme.OledBlack
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.qualifier.named

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    itemId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    resume: Boolean? = null,
    mobileControls: Boolean = false,
    viewModel: PlayerViewModel = koinViewModel()
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val activity = context as? Activity
    val lifecycleOwner = context as? LifecycleOwner

    // Resolved during composition: a handler that pulls a string from LocalContext can be
    // running against a configuration the current values were not drawn for.
    val qualitySwitchFailureMessage = stringResource(R.string.player_quality_switch_failure)
    val streamRefreshFailureMessage = stringResource(R.string.player_stream_refresh_failure)
    val seekForwardTemplate = stringResource(R.string.player_seek_forward)
    val seekBackwardTemplate = stringResource(R.string.player_seek_backward)
    fun seekFeedbackLabel(deltaMs: Long): String = String.format(
        Locale.US,
        if (deltaMs > 0) seekForwardTemplate else seekBackwardTemplate,
        abs(deltaMs / 1000)
    )

    val handoffClient: AdultHubClientManager = koinInject()
    val handoff = remember(itemId) { handoffClient.incomingPlayback?.takeIf { it.videoId == itemId } }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val readyState = uiState as? PlayerUiState.Ready
    val isPlaybackEnded by viewModel.isPlaybackEnded.collectAsStateWithLifecycle()
    val isLoadingRandom by viewModel.isLoadingRandom.collectAsStateWithLifecycle()

    val settingsDataStore: SettingsDataStore = koinInject()
    val playbackHttpClient: OkHttpClient = koinInject(qualifier = named(PLAYBACK_HTTP_CLIENT))
    val bufferWindowSource: TvBufferWindowSource = koinInject()
    val playerViewHolder = remember { mutableStateOf<PlayerView?>(null) }
    val playerManagerState by produceState<PlayerManager?>(null, context, settingsDataStore) {
        // The film this screen was opened for is named before the player exists, because the
        // window is written into the `LoadControl` at build time: an answer committed for the film
        // the viewer left must not be the one this player is built with, and an answer that arrives
        // during this playback is the decision for the next one.
        bufferWindowSource.notePlaybackScope(itemId, null)
        bufferWindowSource.kick()
        val bufferProfile = settingsDataStore.bufferProfile.first()
        val manager = PlayerManager(context, coroutineScope, bufferProfile, playbackHttpClient, bufferWindowSource)
        // The view is detached before the player is released.
        manager.onBeforeRelease = { playerViewHolder.value?.player = null }
        value = manager
        // The composition owns the player. It is released when the screen leaves,
        // also when the screen was left before the player was created.
        awaitDispose { manager.release() }
    }
    LaunchedEffect(itemId, readyState?.qualitySessionId) {
        // Only the resolved playback record carries the session id the player is going to put on
        // its Range requests, and that header is the one name the backend can bind advice to a
        // film with. Asking again here is what turns a fallback answer into a bound one.
        bufferWindowSource.notePlaybackScope(itemId, readyState?.qualitySessionId)
        bufferWindowSource.kick()
    }
    if (playerManagerState == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.player_preparing), color = Color.White)
        }
        return
    }
    val playerManager = requireNotNull(playerManagerState)
    val seekStepSec by settingsDataStore.seekStepSec.collectAsStateWithLifecycle(initialValue = 15)
    val reportingSessionId by viewModel.reportingSessionId.collectAsStateWithLifecycle()
    // PlayerManager callbacks outlive a single playback request, so they read the
    // session through a state holder instead of capturing the value at composition.
    val currentReportingSessionId by rememberUpdatedState(reportingSessionId)
    val phashCoordinator: PhashCoordinator = koinInject()
    val phashJobStatuses by phashCoordinator.jobStatuses.collectAsStateWithLifecycle()

    val isPlaying by playerManager.isPlaying.collectAsStateWithLifecycle()
    val isMuted by playerManager.isMuted.collectAsStateWithLifecycle()
    val playbackState by playerManager.playbackState.collectAsStateWithLifecycle()
    val durationMs by playerManager.durationMs.collectAsStateWithLifecycle()
    val playerError by playerManager.errorMessage.collectAsStateWithLifecycle()
    val retryStatus by playerManager.retryStatus.collectAsStateWithLifecycle()
    val qualityState by viewModel.quality.collectAsStateWithLifecycle()
    val qualityMessage by viewModel.qualityMessage.collectAsStateWithLifecycle()

    var isOsdVisible by rememberSaveable { mutableStateOf(true) }
    var osdTimerTrigger by remember { mutableLongStateOf(0L) }
    var seekFeedback by remember { mutableStateOf<String?>(null) }
    var retryMessage by remember { mutableStateOf<String?>(null) }
    var showInfoDialog by rememberSaveable { mutableStateOf(false) }
    var resizeMode by rememberSaveable { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var playbackSpeed by rememberSaveable { mutableFloatStateOf(1.0f) }
    val playPauseFocusRequester = remember { FocusRequester() }
    val rootFocusRequester = remember { FocusRequester() }

    val seekCoordinatorKey = Triple(readyState?.playbackRequestId, reportingSessionId, seekStepSec)
    val seekCoordinator = remember(playerManager, itemId, seekCoordinatorKey) {
        val sessionId = reportingSessionId
        PlayerSeekCoordinator(
            scope = coroutineScope,
            onSeekTo = { targetMs ->
                playerManager.seekTo(targetMs)
                viewModel.playbackReporter.reportProgressNow(
                    playerManager.currentPositionMs.value,
                    !playerManager.isPlaying.value,
                    sessionId
                )
            },
            nowMs = { SystemClock.elapsedRealtime() }
        )
    }
    val seekPreviewPositionMs by seekCoordinator.previewPositionMs.collectAsStateWithLifecycle()
    val nextAcceleratedSeekStepSeconds by seekCoordinator.nextAcceleratedStepSeconds.collectAsStateWithLifecycle()
    val nextSeekStepSeconds = nextAcceleratedSeekStepSeconds ?: seekStepSec
    val cancelPendingSeek: () -> Unit = remember(seekCoordinator) { { seekCoordinator.cancelPending() } }
    val playerPositionCallback: (Long) -> Unit = remember(seekCoordinator) {
        { positionMs -> seekCoordinator.onPlayerPosition(positionMs) }
    }
    DisposableEffect(playerManager, seekCoordinator) {
        playerManager.onPlayerPositionChanged = playerPositionCallback
        playerManager.onPlaybackReplaced = cancelPendingSeek
        onDispose {
            seekCoordinator.cancelPending()
            if (playerManager.onPlayerPositionChanged === playerPositionCallback) {
                playerManager.onPlayerPositionChanged = null
            }
            if (playerManager.onPlaybackReplaced === cancelPendingSeek) {
                playerManager.onPlaybackReplaced = null
            }
        }
    }

    val onTvSeekRelative: (Int) -> Unit = { direction ->
        val deltaMs = seekCoordinator.seekRelative(
            direction = direction,
            stepMs = seekStepSec * 1_000L,
            accelerate = true,
            durationMs = playerManager.durationMs.value,
            playerPositionMs = playerManager.currentPositionMs.value
        )
        if (deltaMs != 0L) seekFeedback = seekFeedbackLabel(deltaMs)
    }
    val onRootSeekBy: (Long) -> Unit = { deltaMs ->
        val appliedDeltaMs = seekCoordinator.seekRelative(
            direction = if (deltaMs > 0L) 1 else -1,
            stepMs = abs(deltaMs),
            accelerate = false,
            durationMs = playerManager.durationMs.value,
            playerPositionMs = playerManager.currentPositionMs.value
        )
        if (appliedDeltaMs != 0L) seekFeedback = seekFeedbackLabel(appliedDeltaMs)
    }
    val onTvSeekToAbsolute: (Long) -> Unit = { positionMs ->
        seekCoordinator.seekToAbsolute(positionMs, playerManager.durationMs.value)
    }

    LaunchedEffect(qualityMessage) {
        if (qualityMessage != null) {
            delay(4_000L)
            viewModel.onQualityMessageShown()
        }
    }

    val requestQualityChange: (String) -> Unit = { variantId ->
        if (viewModel.beginQualitySwitch(variantId)) {
            cancelPendingSeek()
            coroutineScope.launch {
                // The new address is prepared while the current source keeps playing. The view
                // model ignores a switch whose playback request was superseded, so a late result
                // can neither hijack the new media nor overwrite its quality state.
                val info = viewModel.resolveQualityStreamUrl(variantId)
                if (info == null) {
                    viewModel.abortQualitySwitch(qualitySwitchFailureMessage)
                    return@launch
                }
                // The resolve suspends, so a new playback may have started meanwhile and
                // must not receive the superseded movie's address. The check and the swap
                // are both synchronous on the main thread, so nothing can start in between.
                if (!viewModel.isQualitySwitchCurrent()) return@launch
                val swapped = playerManager.switchQualityStream(info.streamUrl, viewModel.variantFor(variantId))
                if (swapped) {
                    viewModel.confirmQualitySwitch(variantId)
                } else {
                    viewModel.abortQualitySwitch(qualitySwitchFailureMessage)
                }
            }
        }
    }

    // The screen stays composed through the navigation fade-out, so every exit path
    // pauses the player first to keep the previous video's audio from playing over the
    // screen the user returned to. The player itself is released when the composable
    // finally leaves composition.
    val exitPlayer: (Long) -> Unit = { positionMs ->
        cancelPendingSeek()
        playerManager.pause()
        (uiState as? PlayerUiState.Ready)?.let { ready ->
            viewModel.reportPlaybackQuality(
                ready,
                playerManager.getTechnicalInfo(ready.playbackInfo, ready.resolverLatencyMs)
            )
        }
        viewModel.onExitPlayer(positionMs, reportingSessionId)
        onBack()
    }

    PlayerLifecycleEffects(
        activity = activity,
        lifecycleOwner = lifecycleOwner,
        playerManager = playerManager,
        viewModel = viewModel,
        getReportingSessionId = { currentReportingSessionId },
        onCancelPendingSeek = cancelPendingSeek
    )

    // Initial load
    LaunchedEffect(itemId, resume, playerManager) {
        viewModel.loadItem(itemId, resume, handoff?.positionSeconds?.times(1_000L))
    }
    LaunchedEffect(handoff) {
        if (handoff == null) return@LaunchedEffect
        val started = withTimeoutOrNull(32_000L) {
            snapshotFlow {
                when {
                    isPlaying -> true
                    uiState is PlayerUiState.Error || playerError != null -> false
                    else -> null
                }
            }.filterNotNull().first()
        } ?: false
        try {
            handoffClient.completePlaybackHandoff(handoff, started)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed acknowledgment must leave the local player usable.
        }
    }

    val latestReadyForReport by rememberUpdatedState(readyState)
    DisposableEffect(playerManager) {
        onDispose {
            // Emergency/composition disposal path. The reporter is idempotent per
            // playback, so an explicit exit or EOF cannot report the session twice.
            latestReadyForReport?.let { ready ->
                runCatching {
                    viewModel.reportPlaybackQuality(
                        ready,
                        playerManager.getTechnicalInfo(ready.playbackInfo, ready.resolverLatencyMs)
                    )
                }
            }
        }
    }
    val pendingResumeDialogPosition = readyState?.pendingResumePositionMs?.takeIf { it > 0L }
    val phashVideoId = readyState?.item?.let { adultHubVideoId(it) }
    val phashStatus = phashVideoId?.let { phashJobStatuses[it] }
    var hiddenPhashStatusMessage by remember(itemId) { mutableStateOf<String?>(null) }

    PlayerPlaybackEffects(
        playerManager = playerManager,
        viewModel = viewModel,
        phashCoordinator = phashCoordinator,
        readyState = readyState,
        isLoadingRandom = isLoadingRandom,
        uiState = uiState,
        getReportingSessionId = { currentReportingSessionId },
        onResetPlaybackUi = {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            playbackSpeed = 1.0f
        },
        onShowOsd = {
            isOsdVisible = true
            osdTimerTrigger = System.currentTimeMillis()
        },
        onCancelPendingSeek = cancelPendingSeek
    )

    LaunchedEffect(phashVideoId, phashStatus?.message) {
        val message = phashStatus?.message ?: return@LaunchedEffect
        hiddenPhashStatusMessage = null
        delay(PHASH_STATUS_VISIBLE_MS)
        hiddenPhashStatusMessage = message
    }

    // Safely transfer focus when OSD visibility changes
    LaunchedEffect(isOsdVisible) {
        if (isOsdVisible && !mobileControls) {
            delay(100L)
            runCatching { playPauseFocusRequester.requestFocus() }
        } else {
            runCatching { rootFocusRequester.requestFocus() }
        }
    }

    // Auto-hide OSD after 5 seconds if playing and no dialog is open
    LaunchedEffect(isOsdVisible, isPlaying, osdTimerTrigger, isPlaybackEnded, playerError, showInfoDialog) {
        if (isOsdVisible && isPlaying && !isPlaybackEnded && playerError == null && !showInfoDialog) {
            delay(5_000L)
            isOsdVisible = false
        }
    }

    // Clear seek feedback after 1.5s
    LaunchedEffect(seekFeedback) {
        if (seekFeedback != null) {
            delay(1500L)
            seekFeedback = null
        }
    }

    BackHandler {
        when (
            resolvePlayerBackAction(
                showInfoDialog = showInfoDialog,
                hasPendingResumeDialog = pendingResumeDialogPosition != null,
                isOsdVisible = isOsdVisible
            )
        ) {
            PlayerBackAction.CLOSE_INFO_DIALOG -> showInfoDialog = false
            PlayerBackAction.DISMISS_RESUME_DIALOG -> viewModel.onResumeDialogHandled()
            PlayerBackAction.HIDE_OSD -> isOsdVisible = false
            PlayerBackAction.EXIT_PLAYER -> exitPlayer(playerManager.currentPositionMs.value)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(OledBlack)
            .focusRequester(rootFocusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                handlePlayerRootKeyEvent(
                    event = event,
                    hasPendingResumeDialog = pendingResumeDialogPosition != null,
                    isOsdVisible = isOsdVisible,
                    isPlaybackEnded = isPlaybackEnded,
                    hasPlayerError = playerError != null,
                    showInfoDialog = showInfoDialog,
                    seekStepSec = seekStepSec,
                    onShowOsd = {
                        isOsdVisible = true
                        osdTimerTrigger = System.currentTimeMillis()
                    },
                    onSeekBy = onRootSeekBy
                )
            }
    ) {
        PlayerStatusBanners(
            retryStatus = retryStatus,
            qualityMessage = qualityMessage,
            isQualitySwitching = qualityState.isSwitching
        )

        when (val state = uiState) {
            is PlayerUiState.Loading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    com.adulthub.tv.ui.components.LoadingIndicator(
                        message = stringResource(R.string.player_loading_stream)
                    )
                }
            }

            is PlayerUiState.Error -> {
                PlaybackErrorDialog(
                    errorMessage = state.message,
                    onRetry = {
                        if (!isLoadingRandom) {
                            if (isPlaybackEnded) {
                                cancelPendingSeek()
                                viewModel.playRandomMovie(currentPositionMs = 0L, reportingSessionId = reportingSessionId)
                            } else {
                                cancelPendingSeek()
                                viewModel.loadItem(itemId, resume)
                            }
                        }
                    },
                    onBack = { exitPlayer(0L) }
                )
            }

            is PlayerUiState.Ready -> {
                PlayerReadyContent(
                    state = state,
                    playerManager = playerManager,
                    playerViewHolder = playerViewHolder,
                    viewModel = viewModel,
                    mobileControls = mobileControls,
                    isPlaying = isPlaying,
                    isMuted = isMuted,
                    playbackState = playbackState,
                    durationMs = durationMs,
                    isLoadingRandom = isLoadingRandom,
                    isOsdVisible = isOsdVisible,
                    seekFeedback = seekFeedback,
                    seekStepSec = seekStepSec,
                    nextSeekStepSeconds = nextSeekStepSeconds,
                    seekPreviewPositionMs = seekPreviewPositionMs,
                    playbackSpeed = playbackSpeed,
                    resizeMode = resizeMode,
                    qualityState = qualityState,
                    playPauseFocusRequester = playPauseFocusRequester,
                    phashStatus = phashStatus,
                    hiddenPhashStatusMessage = hiddenPhashStatusMessage,
                    showInfoDialog = showInfoDialog,
                    isPlaybackEnded = isPlaybackEnded,
                    playerError = playerError,
                    retryMessage = retryMessage,
                    reportingSessionId = reportingSessionId,
                    seekFeedbackLabel = ::seekFeedbackLabel,
                    onShowOsd = {
                        isOsdVisible = true
                        osdTimerTrigger = System.currentTimeMillis()
                    },
                    onResetOsdTimer = { osdTimerTrigger = System.currentTimeMillis() },
                    onSeekFeedback = { seekFeedback = it },
                    onSeekRelativeTv = onTvSeekRelative,
                    onSeekToAbsolute = onTvSeekToAbsolute,
                    onCancelPendingSeek = cancelPendingSeek,
                    onPlaybackSpeedChange = { playbackSpeed = it },
                    onResizeModeChange = { resizeMode = it },
                    onToggleInfoDialog = { showInfoDialog = !showInfoDialog },
                    onQualitySelected = requestQualityChange,
                    onRetryRuntimeError = { ready ->
                        // The address of an expired stream cannot be reused, so the
                        // playback data is resolved again before the retry.
                        cancelPendingSeek()
                        coroutineScope.launch {
                            val freshUrl = viewModel.resolveFreshStreamUrl(ready.item.id)
                            if (freshUrl != null) {
                                playerManager.prepareAndPlay(
                                    streamUrl = freshUrl,
                                    startPositionMs = playerManager.currentPositionMs.value,
                                    title = ready.playbackInfo.title,
                                    headers = ready.playbackInfo.headers + mapOf("X-Playback-Session-Id" to ready.qualitySessionId),
                                    itemId = ready.item.id
                                )
                            } else {
                                retryMessage = streamRefreshFailureMessage
                            }
                        }
                    },
                    onClearRetryMessage = { retryMessage = null },
                    onExitPlayer = exitPlayer
                )
            }
        }
    }
}

private const val PHASH_STATUS_VISIBLE_MS = 10_000L
