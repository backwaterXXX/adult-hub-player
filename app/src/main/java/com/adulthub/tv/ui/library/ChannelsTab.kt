package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.resolver.VideoDto
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import org.koin.compose.koinInject

@Composable
fun ChannelsTab(
    state: ChannelsTabState,
    onChannelClick: (TvChannel) -> Unit,
    onVideoClick: (VideoDto) -> Unit,
    onBackToChannels: () -> Unit,
    onRetry: () -> Unit,
    onRetryChannelVideos: () -> Unit,
    modifier: Modifier = Modifier,
    onLoadMore: () -> Unit = {},
    onSortModeChange: (ChannelSortMode) -> Unit = {},
    onHideChannel: () -> Unit = {},
    onPlayChannelDraw: (TvItem) -> Unit = {},
    onDurationFilterChange: (DurationFilter) -> Unit = {},
    getVideoThumbnailUrl: (String?) -> String = { it.orEmpty() }
) {
    val telegramProgressStore: TelegramProgressStore = koinInject()
    val progressList by telegramProgressStore.allProgress.collectAsStateWithLifecycle(initialValue = emptyList())
    val progressMap = remember(progressList) { progressList.associateBy { it.providerVideoId } }
    val gridState = rememberLazyGridState()
    val channelsGridState = rememberLazyGridState()
    val channelFocusRequesterMap = remember { mutableMapOf<String, FocusRequester>() }
    val videoFocusRequesterMap = remember { mutableMapOf<String, FocusRequester>() }
    // Stale requesters of a reset list would otherwise stay in the maps forever.
    LaunchedEffect(state.channels) { channelFocusRequesterMap.clear() }
    LaunchedEffect(state.channelVideos) { videoFocusRequesterMap.clear() }

    LaunchedEffect(state.lastSelectedChannelId, state.selectedChannel) {
        if (state.selectedChannel == null) {
            val targetId = state.lastSelectedChannelId ?: return@LaunchedEffect
            val index = state.channels.indexOfFirst { it.id == targetId }
            if (index >= 0) {
                channelsGridState.scrollToItem(index)
                delay(150L)
                runCatching { channelFocusRequesterMap[targetId]?.requestFocus() }
            }
        }
    }

    LaunchedEffect(state.lastSelectedVideoId, state.selectedChannel) {
        if (state.selectedChannel != null) {
            val targetId = state.lastSelectedVideoId ?: return@LaunchedEffect
            val index = state.channelVideos.indexOfFirst { it.id == targetId }
            if (index >= 0) {
                gridState.scrollToItem(index)
                delay(150L)
                runCatching { videoFocusRequesterMap[targetId]?.requestFocus() }
            }
        }
    }

    LaunchedEffect(gridState, state.channelVideos.size, state.hasMoreVideos, state.channelVideosError) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .distinctUntilChanged()
            .collect { lastVisibleIndex ->
                if (
                    lastVisibleIndex != null &&
                    state.channelVideos.isNotEmpty() &&
                    lastVisibleIndex >= state.channelVideos.lastIndex - 6 &&
                    state.hasMoreVideos &&
                    state.channelVideosError == null &&
                    !state.isLoadingMoreVideos &&
                    !state.isLoadingVideos
                ) {
                    onLoadMore()
                }
            }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 48.dp)
    ) {
        if (state.selectedChannel != null) {
            key(state.selectedChannel.id) {
                ChannelRandomPicker(state.selectedChannel, state.durationFilter, state.excludedTags, onPlayChannelDraw)
            }
            ChannelVideosContent(
                selectedChannel = state.selectedChannel,
                state = state,
                gridState = gridState,
                progressMap = progressMap,
                videoFocusRequesterMap = videoFocusRequesterMap,
                onVideoClick = onVideoClick,
                onBackToChannels = onBackToChannels,
                onRetryChannelVideos = onRetryChannelVideos,
                onLoadMore = onLoadMore,
                onSortModeChange = onSortModeChange,
                onHideChannel = onHideChannel,
                onDurationFilterChange = onDurationFilterChange,
                getVideoThumbnailUrl = getVideoThumbnailUrl
            )
        } else {
            ChannelsListContent(
                state = state,
                channelsGridState = channelsGridState,
                channelFocusRequesterMap = channelFocusRequesterMap,
                onChannelClick = onChannelClick,
                onRetry = onRetry
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ChannelsListContent(
    state: ChannelsTabState,
    channelsGridState: LazyGridState,
    channelFocusRequesterMap: MutableMap<String, FocusRequester>,
    onChannelClick: (TvChannel) -> Unit,
    onRetry: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = pluralStringResource(
                R.plurals.library_video_channels_count,
                state.channels.size,
                state.channels.size
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary
        )
    }

    when {
        state.isLoading -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator(message = stringResource(R.string.library_loading_channels))
            }
        }

        state.errorMessage != null && state.channels.isEmpty() -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                ErrorMessage(
                    message = state.errorMessage,
                    onRetry = onRetry,
                    modifier = Modifier.fillMaxWidth(0.5f)
                )
            }
        }

        state.isEmpty -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.library_no_channels_available),
                    style = MaterialTheme.typography.bodyLarge,
                    color = TextSecondary
                )
            }
        }

        else -> {
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                state = channelsGridState,
                contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize().focusRestorer()
            ) {
                items(
                    items = state.channels,
                    key = { it.id }
                ) { channel ->
                    val requester = remember(channel.id) {
                        channelFocusRequesterMap.getOrPut(channel.id) { FocusRequester() }
                    }
                    ChannelCard(
                        channel = channel,
                        onClick = { onChannelClick(channel) },
                        modifier = Modifier.focusRequester(requester)
                    )
                }
            }
        }
    }
}
