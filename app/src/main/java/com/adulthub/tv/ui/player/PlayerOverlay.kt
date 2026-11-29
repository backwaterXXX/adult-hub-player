package com.adulthub.tv.ui.player

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.resolver.ORIGINAL_VARIANT_ID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val SEEK_REPEAT_WINDOW_MS = 1_000L
private const val MAX_SEEK_STEP_SECONDS = 60

@Composable
fun PlayerOverlay(
    title: String,
    isPlaying: Boolean,
    isBuffering: Boolean,
    positionFlow: StateFlow<Long>,
    durationMs: Long,
    isOsdVisible: Boolean,
    seekFeedback: String?,
    playPauseFocusRequester: FocusRequester,
    onResetOsdTimer: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onSeekRelative: (deltaMs: Long) -> Unit,
    onSeekTo: (positionMs: Long) -> Unit,
    onRandomClick: () -> Unit,
    onInfoClick: () -> Unit,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    isFavorite: Boolean = false,
    onToggleFavorite: () -> Unit = {},
    seekStepSec: Int = 15,
    playbackSpeed: Float = 1.0f,
    onPlaybackSpeedChange: (Float) -> Unit = {},
    isMuted: Boolean = false,
    onMuteClick: () -> Unit = {},
    resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT,
    onResizeModeChange: (Int) -> Unit = {},
    qualityOptions: List<QualityOption> = emptyList(),
    isQualitySwitching: Boolean = false,
    qualityLoadFailed: Boolean = false,
    onQualitySelected: (String) -> Unit = {},
    onQualityRetry: () -> Unit = {}
) {
    // The position flow is collected here (and not in the parent screen) so that the 1 Hz
    // position updates only recompose the overlay instead of the whole player screen.
    val currentPositionMs by positionFlow.collectAsStateWithLifecycle()
    val duration = durationMs.coerceAtLeast(0L)
    val position = currentPositionMs.coerceIn(0L, if (duration > 0L) duration else Long.MAX_VALUE)
    val progress = if (duration > 0L) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    var nextSeekStepSeconds by remember(seekStepSec) { mutableIntStateOf(seekStepSec) }
    var lastSeekDirection by remember { mutableIntStateOf(0) }
    var lastSeekAtMs by remember { mutableLongStateOf(0L) }
    var isMoreMenuVisible by remember { mutableStateOf(false) }
    var isQualityPickerVisible by remember { mutableStateOf(false) }
    val qualityPickerFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isOsdVisible) {
        if (!isOsdVisible) {
            isMoreMenuVisible = false
            isQualityPickerVisible = false
        }
    }

    LaunchedEffect(isQualityPickerVisible) {
        if (isQualityPickerVisible) {
            runCatching { qualityPickerFocusRequester.requestFocus() }
        }
    }

    val seekWithAcceleration: (Int) -> Unit = { direction ->
        val now = SystemClock.elapsedRealtime()
        val isQuickRepeat = direction == lastSeekDirection && now - lastSeekAtMs <= SEEK_REPEAT_WINDOW_MS
        val stepSeconds = if (isQuickRepeat) nextSeekStepSeconds else seekStepSec
        onSeekRelative(direction * stepSeconds * 1_000L)
        nextSeekStepSeconds = (stepSeconds + seekStepSec).coerceAtMost(MAX_SEEK_STEP_SECONDS)
        lastSeekDirection = direction
        lastSeekAtMs = now
        onResetOsdTimer()
    }

    LaunchedEffect(lastSeekAtMs, seekStepSec) {
        if (lastSeekAtMs > 0L) {
            val seekAt = lastSeekAtMs
            delay(SEEK_REPEAT_WINDOW_MS)
            if (lastSeekAtMs == seekAt) {
                nextSeekStepSeconds = seekStepSec
                lastSeekDirection = 0
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    onResetOsdTimer()
                }
                false
            }
    ) {
        if (!seekFeedback.isNullOrBlank()) {
            PlayerSeekFeedbackBadge(
                seekFeedback = seekFeedback,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        if (isBuffering) {
            PlayerBufferingBadge(modifier = Modifier.align(Alignment.Center))
        }

        AnimatedVisibility(
            visible = isOsdVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                PlayerOsdTopBar(
                    title = title,
                    modifier = Modifier.align(Alignment.TopCenter)
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.7f),
                                    Color.Black.copy(alpha = 0.95f)
                                )
                            )
                        )
                        .padding(horizontal = 48.dp, vertical = 32.dp)
                ) {
                    PlayerProgressRow(
                        position = position,
                        duration = duration,
                        progress = progress,
                        isBuffering = isBuffering,
                        playPauseFocusRequester = playPauseFocusRequester,
                        onSeekWithAcceleration = seekWithAcceleration,
                        onPlayPauseClick = onPlayPauseClick,
                        onSeekTo = onSeekTo,
                        onResetOsdTimer = onResetOsdTimer
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    if (isMoreMenuVisible) {
                        PlayerMoreMenu(
                            playbackSpeed = playbackSpeed,
                            resizeMode = resizeMode,
                            qualityLoadFailed = qualityLoadFailed,
                            qualityOptionsCount = qualityOptions.size,
                            onPlaybackSpeedChange = onPlaybackSpeedChange,
                            onResizeModeChange = onResizeModeChange,
                            onQualityRetry = onQualityRetry,
                            onResetOsdTimer = onResetOsdTimer
                        )
                    }

                    if (isQualityPickerVisible && qualityOptions.size > 1) {
                        PlayerQualityPicker(
                            qualityOptions = qualityOptions,
                            isQualitySwitching = isQualitySwitching,
                            qualityPickerFocusRequester = qualityPickerFocusRequester,
                            onQualitySelected = onQualitySelected,
                            onDismiss = { isQualityPickerVisible = false },
                            onResetOsdTimer = onResetOsdTimer
                        )
                    }

                    PlayerTransportControlsRow(
                        isPlaying = isPlaying,
                        isBuffering = isBuffering,
                        isMuted = isMuted,
                        isFavorite = isFavorite,
                        nextSeekStepSeconds = nextSeekStepSeconds,
                        playPauseFocusRequester = playPauseFocusRequester,
                        qualityOptions = qualityOptions,
                        isQualitySwitching = isQualitySwitching,
                        isQualityPickerVisible = isQualityPickerVisible,
                        isMoreMenuVisible = isMoreMenuVisible,
                        onSeekWithAcceleration = seekWithAcceleration,
                        onPlayPauseClick = onPlayPauseClick,
                        onMuteClick = onMuteClick,
                        onToggleFavorite = onToggleFavorite,
                        onRandomClick = onRandomClick,
                        onInfoClick = onInfoClick,
                        onToggleQualityPicker = {
                            if (!isQualitySwitching) {
                                isQualityPickerVisible = !isQualityPickerVisible
                            }
                        },
                        onToggleMoreMenu = { isMoreMenuVisible = !isMoreMenuVisible },
                        onBackClick = onBackClick,
                        onResetOsdTimer = onResetOsdTimer
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerProgressRow(
    position: Long,
    duration: Long,
    progress: Float,
    isBuffering: Boolean,
    playPauseFocusRequester: FocusRequester,
    onSeekWithAcceleration: (Int) -> Unit,
    onPlayPauseClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onResetOsdTimer: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = formatTime(position),
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )

        Spacer(modifier = Modifier.width(16.dp))

        FocusableProgressBar(
            progress = progress,
            onSeekLeft = { onSeekWithAcceleration(-1) },
            onSeekRight = { onSeekWithAcceleration(1) },
            onTogglePlayPause = {
                if (!isBuffering) {
                    onPlayPauseClick()
                }
                onResetOsdTimer()
            },
            onSeekTo = { positionMs ->
                onSeekTo(positionMs)
                onResetOsdTimer()
            },
            durationMs = duration,
            playPauseFocusRequester = playPauseFocusRequester,
            modifier = Modifier.weight(1f)
        )

        Spacer(modifier = Modifier.width(16.dp))

        Text(
            text = if (duration > 0L) formatTime(duration) else stringResource(R.string.player_time_unknown),
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PlayerTransportControlsRow(
    isPlaying: Boolean,
    isBuffering: Boolean,
    isMuted: Boolean,
    isFavorite: Boolean,
    nextSeekStepSeconds: Int,
    playPauseFocusRequester: FocusRequester,
    qualityOptions: List<QualityOption>,
    isQualitySwitching: Boolean,
    isQualityPickerVisible: Boolean,
    isMoreMenuVisible: Boolean,
    onSeekWithAcceleration: (Int) -> Unit,
    onPlayPauseClick: () -> Unit,
    onMuteClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRandomClick: () -> Unit,
    onInfoClick: () -> Unit,
    onToggleQualityPicker: () -> Unit,
    onToggleMoreMenu: () -> Unit,
    onBackClick: () -> Unit,
    onResetOsdTimer: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        OsdIconButton(
            icon = Icons.Rounded.FastRewind,
            contentDescription = pluralStringResource(
                R.plurals.player_cd_rewind,
                nextSeekStepSeconds,
                nextSeekStepSeconds
            ),
            onClick = { onSeekWithAcceleration(-1) }
        )
        Spacer(modifier = Modifier.width(16.dp))
        OsdIconButton(
            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = stringResource(if (isPlaying) R.string.player_cd_pause else R.string.player_cd_play),
            isPrimary = true,
            enabled = !isBuffering,
            onClick = {
                onPlayPauseClick()
                onResetOsdTimer()
            },
            modifier = Modifier.focusRequester(playPauseFocusRequester)
        )
        Spacer(modifier = Modifier.width(16.dp))
        OsdIconButton(
            icon = Icons.Rounded.FastForward,
            contentDescription = pluralStringResource(
                R.plurals.player_cd_forward,
                nextSeekStepSeconds,
                nextSeekStepSeconds
            ),
            onClick = { onSeekWithAcceleration(1) }
        )
        Spacer(modifier = Modifier.width(16.dp))
        OsdIconButton(
            icon = if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription = stringResource(if (isMuted) R.string.player_cd_unmute else R.string.player_cd_mute),
            isActive = isMuted,
            onClick = {
                onMuteClick()
                onResetOsdTimer()
            }
        )
        Spacer(modifier = Modifier.width(28.dp))
        OsdIconButton(
            icon = if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = stringResource(if (isFavorite) R.string.player_cd_remove_favorite else R.string.player_cd_add_favorite),
            isActive = isFavorite,
            onClick = {
                onToggleFavorite()
                onResetOsdTimer()
            }
        )
        Spacer(modifier = Modifier.width(14.dp))
        OsdIconButton(
            icon = Icons.Rounded.Shuffle,
            contentDescription = stringResource(R.string.player_cd_random),
            onClick = {
                onRandomClick()
                onResetOsdTimer()
            }
        )
        Spacer(modifier = Modifier.width(14.dp))
        OsdIconButton(
            icon = Icons.Rounded.Info,
            contentDescription = stringResource(R.string.player_cd_info),
            onClick = {
                onInfoClick()
                onResetOsdTimer()
            }
        )
        // The quality button joins the bar only while another file version
        // is actually selectable.
        if (qualityOptions.size > 1) {
            Spacer(modifier = Modifier.width(14.dp))
            val selectedOption = qualityOptions.firstOrNull { it.isSelected }
            OsdIconButton(
                icon = Icons.Rounded.HighQuality,
                contentDescription = when {
                    isQualitySwitching -> stringResource(R.string.player_cd_quality_changing)

                    else -> stringResource(
                        R.string.player_cd_quality,
                        selectedOption?.label ?: stringResource(R.string.player_quality_original)
                    )
                },
                isActive = isQualityPickerVisible ||
                    (selectedOption != null && selectedOption.variantId != ORIGINAL_VARIANT_ID),
                onClick = {
                    onToggleQualityPicker()
                    onResetOsdTimer()
                }
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        OsdIconButton(
            icon = Icons.Rounded.MoreHoriz,
            contentDescription = stringResource(R.string.player_cd_more),
            isActive = isMoreMenuVisible,
            onClick = {
                onToggleMoreMenu()
                onResetOsdTimer()
            }
        )
        Spacer(modifier = Modifier.width(14.dp))
        OsdIconButton(
            icon = Icons.Rounded.Close,
            contentDescription = stringResource(R.string.player_cd_close),
            onClick = onBackClick
        )
    }
}
