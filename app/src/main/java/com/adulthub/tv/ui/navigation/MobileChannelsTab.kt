package com.adulthub.tv.ui.navigation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adulthub.tv.R
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.ui.library.AllItemsTabState
import com.adulthub.tv.ui.library.ChannelsTabState
import com.adulthub.tv.ui.library.LibraryTab
import com.adulthub.tv.ui.library.LibraryViewModel
import com.adulthub.tv.ui.theme.NeonPink

@Composable
internal fun MobileChannelsTab(
    vm: LibraryViewModel,
    channelsState: ChannelsTabState,
    onPlay: (String) -> Unit
) {
    val selected = channelsState.selectedChannel
    if (selected == null) {
        Column(Modifier.fillMaxSize()) {
            if (channelsState.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            MobileError(channelsState.errorMessage)
            if (!channelsState.isLoading && channelsState.errorMessage != null) TextButton(onClick = vm::loadChannels) { Text(stringResource(R.string.action_retry)) }
            if (!channelsState.isLoading && channelsState.errorMessage == null && channelsState.channels.isEmpty()) {
                Text(stringResource(R.string.mobile_no_channels), color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(vertical = 12.dp))
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(channelsState.channels, key = { it.id }) { channel ->
                    MobileCatalogTile(channel.title, stringResource(R.string.mobile_open_channel)) { vm.selectChannel(channel) }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { vm.selectChannel(null) }) { Text(stringResource(R.string.mobile_back_channels)) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = vm::hideCurrentChannel) { Text(stringResource(R.string.mobile_hide)) }
            }
            Text(selected.title, style = MaterialTheme.typography.titleMedium)
            LazyRow {
                items(ChannelSortMode.entries) { mode -> FilterChip(selected = channelsState.sortMode == mode, onClick = { vm.setChannelSortMode(mode) }, label = { Text(stringResource(mode.labelRes)) }) }
                items(DurationFilter.entries) { filter -> FilterChip(selected = channelsState.durationFilter == filter, onClick = { vm.setChannelDurationFilter(filter) }, label = { Text(stringResource(filter.labelRes)) }) }
            }
            if (channelsState.isLoadingVideos) LinearProgressIndicator(Modifier.fillMaxWidth())
            MobileError(channelsState.channelVideosError)
            if (!channelsState.isLoadingVideos && channelsState.channelVideosError == null && channelsState.channelVideos.isEmpty()) {
                Text(stringResource(R.string.mobile_no_channel_videos), color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(vertical = 12.dp))
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(channelsState.channelVideos, key = { it.id }) { video ->
                    MobileMediaPosterCard(video.title, vm.getChannelVideoThumbnailUrl(video.thumbnail), itemId = video.id, providerVideoId = video.providerVideoId.takeIf { it.isNotBlank() }) { onPlay(video.providerVideoId.ifBlank { video.id }) }
                }
                item { if (channelsState.hasMoreVideos) TextButton(onClick = vm::loadMoreChannelVideos) { Text(stringResource(R.string.mobile_load_more)) } }
            }
        }
    }
}
