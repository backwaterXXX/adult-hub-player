package com.adulthub.tv.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.OutlinedButtonDefaults
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.player.PlaybackTechnicalInfo
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import java.util.Locale

@Composable
fun ResumePlaybackDialog(
    resumePositionMs: Long,
    onResume: () -> Unit,
    onStartFromBeginning: () -> Unit,
    modifier: Modifier = Modifier
) {
    val resumeButtonFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { resumeButtonFocusRequester.requestFocus() }

    PlayerModalContainer(
        width = 520.dp,
        borderColor = NeonPink,
        modifier = modifier
    ) {
        Text(
            text = stringResource(R.string.player_resume_title),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.Bold,
                color = Color.White
            ),
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.player_resume_message, formatTime(resumePositionMs)),
            style = MaterialTheme.typography.bodyLarge.copy(
                color = Color.White.copy(alpha = 0.8f)
            ),
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(28.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            DialogPrimaryButton(
                text = stringResource(R.string.player_resume_action, formatTime(resumePositionMs)),
                icon = Icons.Rounded.PlayArrow,
                iconSize = 20.dp,
                onClick = onResume,
                modifier = Modifier.focusRequester(resumeButtonFocusRequester)
            )
            Spacer(modifier = Modifier.width(16.dp))
            DialogSecondaryButton(
                text = stringResource(R.string.player_start_over),
                icon = Icons.Rounded.Replay,
                onClick = onStartFromBeginning
            )
        }
    }
}

@Composable
fun PlaybackErrorDialog(
    errorMessage: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    retryMessage: String? = null
) {
    val retryButtonFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { retryButtonFocusRequester.requestFocus() }

    PlayerModalContainer(
        width = 480.dp,
        borderColor = Color.Red,
        modifier = modifier
    ) {
        Text(
            text = stringResource(R.string.player_error_title),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.Bold,
                color = Color.Red
            ),
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodyLarge.copy(
                color = Color.White.copy(alpha = 0.85f)
            ),
            textAlign = TextAlign.Center
        )

        retryMessage?.let { message ->
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium.copy(
                    color = Color(0xFFFFB74D)
                ),
                textAlign = TextAlign.Center
            )
        }

        Spacer(modifier = Modifier.height(28.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            DialogPrimaryButton(
                text = stringResource(R.string.player_retry),
                icon = Icons.Rounded.Refresh,
                iconSize = 18.dp,
                onClick = onRetry,
                modifier = Modifier.focusRequester(retryButtonFocusRequester)
            )
            Spacer(modifier = Modifier.width(16.dp))
            DialogSecondaryButton(
                text = stringResource(R.string.player_back),
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                onClick = onBack
            )
        }
    }
}

@Composable
fun PlaybackInfoOverlay(
    technicalInfo: PlaybackTechnicalInfo,
    modifier: Modifier = Modifier,
    isMobile: Boolean = false
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (isMobile) Modifier.padding(16.dp) else Modifier.padding(top = 28.dp, end = 40.dp)),
        contentAlignment = if (isMobile) Alignment.Center else Alignment.TopEnd
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (isMobile) {
                        Modifier.fillMaxWidth().heightIn(max = 640.dp).verticalScroll(rememberScrollState())
                    } else {
                        Modifier.width(360.dp)
                    }
                )
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.72f))
                .border(1.dp, NeonPink.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                .padding(14.dp)
        ) {
            PlaybackInfoHeader(playMethod = technicalInfo.playMethod)
            Spacer(modifier = Modifier.height(10.dp))
            PlaybackTechStatsRows(technicalInfo = technicalInfo)
        }
    }
}

@Composable
private fun PlaybackInfoHeader(playMethod: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.player_tech_stats_title),
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold,
                color = Color.White,
                fontSize = 13.sp,
                letterSpacing = 1.sp
            )
        )
        val isDirect = playMethod.contains("Direct", ignoreCase = true)
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(NeonPink.copy(alpha = 0.16f))
                .border(1.dp, NeonPink, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(
                text = if (isDirect) stringResource(R.string.player_tech_direct) else stringResource(R.string.player_tech_transcode),
                color = NeonPink,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun PlaybackTechStatsRows(technicalInfo: PlaybackTechnicalInfo) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        TechnicalInfoRow(label = stringResource(R.string.player_tech_stream_mode), value = technicalInfo.playMethod)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_decoder), value = technicalInfo.decoderMode)
        if (technicalInfo.resolverLatencyMs != null && technicalInfo.resolverLatencyMs > 0L) {
            TechnicalInfoRow(
                label = stringResource(R.string.player_tech_resolver_latency),
                value = stringResource(R.string.player_tech_value_ms, technicalInfo.resolverLatencyMs)
            )
        }
        if (technicalInfo.retryCount > 0) {
            TechnicalInfoRow(label = stringResource(R.string.player_tech_retries), value = "${technicalInfo.retryCount}")
        }
        technicalInfo.firstFrameMs?.let { startupMs ->
            TechnicalInfoRow(
                label = stringResource(R.string.player_tech_first_frame),
                value = stringResource(R.string.player_tech_value_ms, startupMs)
            )
        }
        TechnicalInfoRow(
            label = stringResource(R.string.player_tech_rebuffering),
            value = if (technicalInfo.hasRenderedFirstFrame) {
                pluralStringResource(
                    R.plurals.player_tech_rebuffer_events,
                    technicalInfo.rebufferCount,
                    technicalInfo.rebufferCount,
                    technicalInfo.rebufferDurationMs / 1000
                )
            } else {
                stringResource(R.string.player_tech_unknown)
            }
        )
        technicalInfo.lastSeekBufferDurationMs?.let { seekBufferMs ->
            TechnicalInfoRow(
                label = stringResource(R.string.player_tech_last_seek_buffer),
                value = stringResource(R.string.player_tech_value_ms, seekBufferMs)
            )
        }
        if (technicalInfo.seekResumeCount > 0 || technicalInfo.seekInstantCount > 0) {
            TechnicalInfoRow(
                label = stringResource(R.string.player_tech_seek_resume),
                value = stringResource(
                    R.string.player_tech_seek_resume_value,
                    technicalInfo.seekResumeMs ?: 0L,
                    technicalInfo.seekResumeAvgMs ?: 0L,
                    technicalInfo.seekResumeCount,
                    technicalInfo.seekInstantCount
                )
            )
        }
        TechnicalInfoRow(
            label = stringResource(R.string.player_tech_dropped_frames),
            value = if (technicalInfo.droppedFramesMeasured) "${technicalInfo.droppedFrames}" else stringResource(R.string.player_tech_unknown)
        )
        TechnicalInfoRow(label = stringResource(R.string.player_tech_resolution), value = technicalInfo.resolution)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_quality), value = technicalInfo.qualityLabel)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_video_codec), value = technicalInfo.videoCodec)
        if (technicalInfo.frameRate.isNotBlank()) {
            TechnicalInfoRow(label = stringResource(R.string.player_tech_frame_rate), value = technicalInfo.frameRate)
        }
        if (technicalInfo.videoBitrate.isNotBlank()) {
            TechnicalInfoRow(label = stringResource(R.string.player_tech_content_bitrate), value = technicalInfo.videoBitrate)
        }
        TechnicalInfoRow(label = stringResource(R.string.player_tech_download_speed), value = technicalInfo.downloadRate)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_audio_codec), value = technicalInfo.audioCodec)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_audio_channels), value = technicalInfo.audioChannels)
        if (technicalInfo.audioSampleRate.isNotBlank()) {
            TechnicalInfoRow(label = stringResource(R.string.player_tech_sample_rate), value = technicalInfo.audioSampleRate)
        }
        TechnicalInfoRow(
            label = stringResource(R.string.player_tech_buffer_ahead),
            value = technicalInfo.bufferHealthMs?.let { ms ->
                String.format(Locale.US, "%.1f s", ms / 1000.0)
            } ?: stringResource(R.string.player_tech_unknown)
        )
        TechnicalInfoRow(label = stringResource(R.string.player_tech_container), value = technicalInfo.container)
        TechnicalInfoRow(label = stringResource(R.string.player_tech_file_size), value = technicalInfo.fileSize)
    }
}

@Composable
private fun PlayerModalContainer(
    width: Dp,
    borderColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.85f)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(width)
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceDark)
                .border(2.dp, borderColor, RoundedCornerShape(16.dp))
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content
        )
    }
}

@Composable
private fun DialogPrimaryButton(
    text: String,
    icon: ImageVector,
    iconSize: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.colors(
            containerColor = NeonPink,
            focusedContainerColor = NeonPink,
            contentColor = Color.White,
            focusedContentColor = Color.White
        ),
        shape = ButtonDefaults.shape(RoundedCornerShape(12.dp)),
        modifier = modifier.height(44.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(iconSize)
            )
            Text(text = text, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun DialogSecondaryButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        colors = OutlinedButtonDefaults.colors(
            containerColor = Color.Transparent,
            focusedContainerColor = SurfaceDark,
            contentColor = Color.White,
            focusedContentColor = Color.White
        ),
        border = OutlinedButtonDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.4f))
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, NeonPink)
            )
        ),
        shape = OutlinedButtonDefaults.shape(RoundedCornerShape(12.dp)),
        modifier = modifier.height(44.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Text(text = text, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun TechnicalInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 12.sp
        )
        Text(
            text = value,
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp
        )
    }
}
