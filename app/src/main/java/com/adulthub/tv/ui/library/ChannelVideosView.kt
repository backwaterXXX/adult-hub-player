package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.local.TelegramProgressRecord
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.resolver.VideoDto
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.TextSecondary

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ChannelVideosContent(
    selectedChannel: TvChannel,
    state: ChannelsTabState,
    gridState: LazyGridState,
    progressMap: Map<String, TelegramProgressRecord>,
    videoFocusRequesterMap: MutableMap<String, FocusRequester>,
    onVideoClick: (VideoDto) -> Unit,
    onBackToChannels: () -> Unit,
    onRetryChannelVideos: () -> Unit,
    onLoadMore: () -> Unit,
    onSortModeChange: (ChannelSortMode) -> Unit,
    onHideChannel: () -> Unit,
    onDurationFilterChange: (DurationFilter) -> Unit,
    getVideoThumbnailUrl: (String?) -> String
) {
    ChannelVideosHeader(
        selectedChannel = selectedChannel,
        state = state,
        onSortModeChange = onSortModeChange,
        onDurationFilterChange = onDurationFilterChange,
        onHideChannel = onHideChannel,
        onBackToChannels = onBackToChannels
    )

    when {
        state.isLoadingVideos -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator(message = stringResource(R.string.library_loading_channel_videos))
            }
        }

        state.channelVideosError != null && state.channelVideos.isEmpty() -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                ErrorMessage(
                    message = state.channelVideosError,
                    onRetry = onRetryChannelVideos,
                    modifier = Modifier.fillMaxWidth(0.5f)
                )
            }
        }

        state.channelVideos.isEmpty() -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.library_no_videos_in_channel, selectedChannel.title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = TextSecondary
                )
            }
        }

        else -> {
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                state = gridState,
                contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize().focusRestorer()
            ) {
                items(
                    items = state.channelVideos,
                    key = { it.id }
                ) { video ->
                    val requester = remember(video.id) {
                        videoFocusRequesterMap.getOrPut(video.id) { FocusRequester() }
                    }
                    val provId = video.providerVideoId.ifBlank { video.id.removePrefix("telegram:") }
                    val record = progressMap[provId] ?: progressMap[video.id]
                    ChannelVideoCard(
                        video = video,
                        thumbnailUrl = getVideoThumbnailUrl(video.thumbnail),
                        isPlayed = record?.isPlayed == true,
                        progressFraction = record?.progressFraction ?: 0f,
                        onClick = { onVideoClick(video) },
                        modifier = Modifier.focusRequester(requester)
                    )
                }

                if (state.isLoadingMoreVideos) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LoadingIndicator(message = stringResource(R.string.library_loading_more_channel_videos))
                        }
                    }
                }

                if (state.hasMoreVideos && !state.isLoadingMoreVideos) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            TvSecondaryButton(
                                onClick = onLoadMore,
                                modifier = Modifier.height(44.dp)
                            ) {
                                Text(text = stringResource(R.string.library_load_more_videos))
                            }
                        }
                    }
                }

                if (state.channelVideosError != null && state.channelVideos.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = state.channelVideosError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            TvSecondaryButton(
                                onClick = onLoadMore,
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(text = stringResource(R.string.library_retry_loading_more))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelVideosHeader(
    selectedChannel: TvChannel,
    state: ChannelsTabState,
    onSortModeChange: (ChannelSortMode) -> Unit,
    onDurationFilterChange: (DurationFilter) -> Unit,
    onHideChannel: () -> Unit,
    onBackToChannels: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = selectedChannel.title,
                style = MaterialTheme.typography.titleMedium,
                color = NeonPink,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (state.hasMoreVideos) {
                    stringResource(R.string.library_video_count_plus, state.channelVideos.size)
                } else {
                    stringResource(R.string.library_video_count, state.channelVideos.size)
                },
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 1
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Sort Cycler Button
            TvSecondaryButton(
                onClick = {
                    val nextMode = when (state.sortMode) {
                        ChannelSortMode.LATEST -> ChannelSortMode.LONGEST
                        ChannelSortMode.LONGEST -> ChannelSortMode.SHORTEST
                        ChannelSortMode.SHORTEST -> ChannelSortMode.LATEST
                    }
                    onSortModeChange(nextMode)
                },
                modifier = Modifier.height(34.dp)
            ) {
                Text(text = stringResource(R.string.library_sort_value, stringResource(state.sortMode.labelRes)), fontSize = 12.sp)
            }

            // Duration Filter Cycler Button
            TvSecondaryButton(
                onClick = {
                    val nextDuration = when (state.durationFilter) {
                        DurationFilter.ALL -> DurationFilter.SHORT
                        DurationFilter.SHORT -> DurationFilter.MEDIUM
                        DurationFilter.MEDIUM -> DurationFilter.LONG
                        DurationFilter.LONG -> DurationFilter.ALL
                    }
                    onDurationFilterChange(nextDuration)
                },
                modifier = Modifier.height(34.dp)
            ) {
                val durationText = if (state.durationFilter == DurationFilter.ALL) {
                    stringResource(R.string.filter_duration_all)
                } else {
                    stringResource(R.string.library_filter_duration, stringResource(state.durationFilter.labelRes))
                }
                Text(text = durationText, fontSize = 12.sp)
            }

            // Hide Channel Button
            TvSecondaryButton(
                onClick = onHideChannel,
                modifier = Modifier.height(34.dp)
            ) {
                Text(text = stringResource(R.string.action_hide_channel), fontSize = 12.sp)
            }

            // Back to Channels Button
            TvSecondaryButton(
                onClick = onBackToChannels,
                modifier = Modifier.height(34.dp)
            ) {
                Text(text = stringResource(R.string.library_back_to_channels), fontSize = 12.sp)
            }
        }
    }
}
