package com.adulthub.tv.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.tv.material3.Border
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.OutlinedButtonDefaults
import androidx.tv.material3.OutlinedIconButton
import androidx.tv.material3.OutlinedIconButtonDefaults
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import java.util.Locale

@Composable
internal fun PlayerSeekFeedbackBadge(
    seekFeedback: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = 0.8f))
            .border(1.5.dp, NeonPink, RoundedCornerShape(14.dp))
            .padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val isForward = seekFeedback.startsWith("+")
            Icon(
                imageVector = if (isForward) Icons.Rounded.FastForward else Icons.Rounded.FastRewind,
                contentDescription = null,
                tint = NeonPink,
                modifier = Modifier.size(28.dp)
            )
            Text(
                text = seekFeedback,
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
internal fun PlayerBufferingBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        com.adulthub.tv.ui.components.LoadingIndicator()
    }
}

@Composable
internal fun PlayerOsdTopBar(
    title: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.Black.copy(alpha = 0.9f),
                        Color.Black.copy(alpha = 0.5f),
                        Color.Transparent
                    )
                )
            )
            .padding(horizontal = 48.dp, vertical = 28.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )

            Text(
                text = stringResource(R.string.player_brand),
                color = NeonPink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 16.dp)
            )
        }
    }
}

@Composable
internal fun PlayerMoreMenu(
    playbackSpeed: Float,
    resizeMode: Int,
    qualityLoadFailed: Boolean,
    qualityOptionsCount: Int,
    onPlaybackSpeedChange: (Float) -> Unit,
    onResizeModeChange: (Int) -> Unit,
    onQualityRetry: () -> Unit,
    onResetOsdTimer: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black.copy(alpha = 0.85f))
                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val speedText = stringResource(R.string.player_speed, playbackSpeed)
            OsdActionChip(
                icon = Icons.Rounded.Speed,
                text = speedText,
                isActive = playbackSpeed != 1.0f,
                onClick = {
                    onPlaybackSpeedChange(nextPlaybackSpeed(playbackSpeed))
                    onResetOsdTimer()
                }
            )
            val zoomText = resizeModeLabel(resizeMode)
            OsdActionChip(
                icon = Icons.Rounded.AspectRatio,
                text = zoomText,
                isActive = resizeMode != AspectRatioFrameLayout.RESIZE_MODE_FIT,
                onClick = {
                    onResizeModeChange(nextResizeMode(resizeMode))
                    onResetOsdTimer()
                }
            )
            // Without any option the only useful entry left is a retry
            // after the variants request failed.
            if (qualityLoadFailed && qualityOptionsCount <= 1) {
                OsdActionChip(
                    icon = Icons.Rounded.HighQuality,
                    text = stringResource(R.string.player_quality_unavailable_retry),
                    onClick = {
                        onQualityRetry()
                        onResetOsdTimer()
                    }
                )
            }
        }
    }
}

@Composable
internal fun PlayerQualityPicker(
    qualityOptions: List<QualityOption>,
    isQualitySwitching: Boolean,
    qualityPickerFocusRequester: FocusRequester,
    onQualitySelected: (String) -> Unit,
    onDismiss: () -> Unit,
    onResetOsdTimer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusedIndex = qualityOptions.indexOfFirst { it.isSelected }.takeIf { it >= 0 } ?: 0
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.85f))
            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        qualityOptions.forEachIndexed { index, option ->
            OsdActionChip(
                icon = Icons.Rounded.HighQuality,
                text = option.label,
                isActive = option.isSelected,
                onClick = {
                    if (!isQualitySwitching) {
                        onQualitySelected(option.variantId)
                        onDismiss()
                    }
                    onResetOsdTimer()
                },
                modifier = if (index == focusedIndex) {
                    Modifier.focusRequester(qualityPickerFocusRequester)
                } else {
                    Modifier
                }
            )
        }
    }
}

@Composable
internal fun OsdIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isPrimary: Boolean = false,
    isActive: Boolean = false,
    activeColor: Color = NeonPink,
    enabled: Boolean = true
) {
    val buttonSize = if (isPrimary) 56.dp else 46.dp
    val iconSize = if (isPrimary) 30.dp else 22.dp

    OutlinedIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = OutlinedIconButtonDefaults.shape(CircleShape),
        scale = OutlinedIconButtonDefaults.scale(
            scale = 1.0f,
            focusedScale = if (isPrimary) 1.15f else 1.1f
        ),
        colors = OutlinedIconButtonDefaults.colors(
            containerColor = if (isPrimary) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.55f),
            focusedContainerColor = SurfaceDark,
            contentColor = if (isActive) activeColor else Color.White.copy(alpha = 0.9f),
            focusedContentColor = if (isActive) activeColor else Color.White
        ),
        border = OutlinedIconButtonDefaults.border(
            border = Border(
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isActive) activeColor.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.25f)
                )
            ),
            focusedBorder = Border(
                border = BorderStroke(
                    width = 2.5.dp,
                    color = NeonPink
                )
            )
        ),
        modifier = modifier
            .size(buttonSize)
            .semantics { this.contentDescription = contentDescription }
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(iconSize)
        )
    }
}

@Composable
internal fun OsdActionChip(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isActive: Boolean = false
) {
    OutlinedButton(
        onClick = onClick,
        shape = OutlinedButtonDefaults.shape(RoundedCornerShape(14.dp)),
        colors = OutlinedButtonDefaults.colors(
            containerColor = Color.Black.copy(alpha = 0.65f),
            focusedContainerColor = SurfaceDark,
            contentColor = if (isActive) NeonPink else Color.White,
            focusedContentColor = if (isActive) NeonPink else Color.White
        ),
        border = OutlinedButtonDefaults.border(
            border = Border(
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isActive) NeonPink.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.2f)
                )
            ),
            focusedBorder = Border(
                border = BorderStroke(
                    width = 2.dp,
                    color = NeonPink
                )
            )
        ),
        modifier = modifier.height(42.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (isActive) NeonPink else Color.White
            )
            Text(
                text = text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
internal fun FocusableProgressBar(
    progress: Float,
    onSeekLeft: () -> Unit,
    onSeekRight: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (positionMs: Long) -> Unit,
    durationMs: Long,
    playPauseFocusRequester: FocusRequester,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val seekBarDescription = stringResource(R.string.player_cd_seek_bar)
    val clampedProgress = progress.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(
                width = if (isFocused) 2.dp else 0.dp,
                color = if (isFocused) NeonPink else Color.Transparent,
                shape = RoundedCornerShape(14.dp)
            )
            .focusProperties {
                down = playPauseFocusRequester
            }
            .focusable(interactionSource = interactionSource)
            .pointerInput(durationMs, onSeekTo) {
                detectTapGestures { offset ->
                    if (durationMs > 0L && size.width > 0) {
                        val fraction = (offset.x / size.width).coerceIn(0f, 1f)
                        onSeekTo((fraction * durationMs).toLong())
                    }
                }
            }
            .semantics {
                contentDescription = seekBarDescription
                progressBarRangeInfo = ProgressBarRangeInfo(clampedProgress, 0f..1f)
            }
            .onPreviewKeyEvent { event ->
                handleSeekBarKey(event, onSeekLeft, onSeekRight, onTogglePlayPause)
            }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        // Track background
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isFocused) 8.dp else 5.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White.copy(alpha = 0.25f))
        )
        // Progress fill
        Box(
            modifier = Modifier
                .fillMaxWidth(clampedProgress)
                .height(if (isFocused) 8.dp else 5.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(NeonPink)
        )
    }
}

private fun handleSeekBarKey(
    event: KeyEvent,
    onSeekLeft: () -> Unit,
    onSeekRight: () -> Unit,
    onTogglePlayPause: () -> Unit
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.DirectionLeft -> {
            onSeekLeft()
            true
        }

        Key.DirectionRight -> {
            onSeekRight()
            true
        }

        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
            if (event.nativeKeyEvent.repeatCount == 0) {
                onTogglePlayPause()
            }
            true
        }

        else -> false
    }
}

fun formatTime(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L

    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
