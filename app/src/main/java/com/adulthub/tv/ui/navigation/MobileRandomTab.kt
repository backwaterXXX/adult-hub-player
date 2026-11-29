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
internal fun MobileRandomTab(
    vm: LibraryViewModel,
    randomState: AllItemsTabState,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit
) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilterChip(selected = randomState.favoritesOnly, onClick = vm::toggleRandomFavoritesOnly, label = { Text(stringResource(R.string.mobile_favorites)) })
        FilterChip(selected = randomState.unwatchedOnly, onClick = vm::toggleRandomUnwatchedOnly, label = { Text(stringResource(R.string.mobile_unwatched)) })
        QualityTier.entries.filter { it != QualityTier.ALL }.forEach { tier ->
            FilterChip(
                selected = randomState.quality == tier,
                onClick = { vm.setRandomQuality(randomState.quality.toggled(tier)) },
                label = { Text(stringResource(tier.labelRes)) }
            )
        }
        TextButton(onClick = vm::shuffleRandom) { Text(stringResource(R.string.library_shuffle)) }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DurationFilter.entries.forEach { filter ->
            FilterChip(
                selected = randomState.durationFilter == filter,
                onClick = { vm.setRandomDurationFilter(filter) },
                label = { Text(stringResource(filter.labelRes)) }
            )
        }
        MobileTaxonomyFilterMenus(
            tabState = randomState,
            onLoadGenres = vm::loadGenresForFilter,
            onLoadStudios = vm::loadStudiosForFilter,
            onLoadPerformers = vm::loadPerformersForFilter,
            onSelectGenre = vm::selectRandomGenre,
            onSelectStudio = vm::selectRandomStudio,
            onSelectPerformer = vm::selectRandomPerformer
        )
    }
    if (randomState.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
    MobileError(randomState.errorMessage)
    if (randomState.isEmpty && randomState.errorMessage == null) {
        Text(stringResource(R.string.library_random_empty), style = MaterialTheme.typography.bodyMedium)
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp)) {
        items(randomState.items, key = { it.id }) { item ->
            MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) {
                if (item.providerVideoId != null) onPlay(item.id) else onItem(item.id)
            }
        }
        item { if (randomState.hasMore) TextButton(onClick = { vm.loadRandomItems() }) { Text(stringResource(R.string.mobile_load_more)) } }
    }
}
