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
internal fun MobileAllItemsTab(
    vm: LibraryViewModel,
    allState: AllItemsTabState,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit
) {
    var sortMenu by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilterChip(selected = allState.favoritesOnly, onClick = vm::toggleFavoritesOnly, label = { Text(stringResource(R.string.mobile_favorites)) })
        FilterChip(selected = allState.unwatchedOnly, onClick = vm::toggleUnwatchedOnly, label = { Text(stringResource(R.string.mobile_unwatched)) })
        QualityTier.entries.filter { it != QualityTier.ALL }.forEach { tier ->
            FilterChip(
                selected = allState.quality == tier,
                onClick = { vm.setQualityFilter(allState.quality.toggled(tier)) },
                label = { Text(stringResource(tier.labelRes)) }
            )
        }
        MobileCatalogVisibilityFilters(vm, allState.hiddenOnly)
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DurationFilter.entries.forEach { filter ->
            FilterChip(selected = allState.durationFilter == filter, onClick = { vm.setDurationFilter(filter) }, label = { Text(stringResource(filter.labelRes)) })
        }
        Box {
            TextButton(onClick = { sortMenu = true }) { Text(stringResource(R.string.mobile_sort)) }
            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                listOf("DateCreated" to R.string.mobile_sort_newest, "SortName" to R.string.mobile_sort_title, "Runtime" to R.string.library_sort_by_duration).forEach { (key, label) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                        vm.setSort(key, allState.sortOrder)
                        sortMenu = false
                    })
                }
            }
        }
        TextButton(
            onClick = {
                val nextOrder = if (allState.sortOrder == SortOrder.DESCENDING) {
                    SortOrder.ASCENDING
                } else {
                    SortOrder.DESCENDING
                }
                vm.setSort(allState.sortBy, nextOrder)
            }
        ) {
            val orderLabel = if (allState.sortOrder == SortOrder.DESCENDING) {
                R.string.library_sort_order_desc
            } else {
                R.string.library_sort_order_asc
            }
            Text(stringResource(orderLabel))
        }
        MobileTaxonomyFilterMenus(
            tabState = allState,
            onLoadGenres = vm::loadGenresForFilter,
            onLoadStudios = vm::loadStudiosForFilter,
            onLoadPerformers = vm::loadPerformersForFilter,
            onSelectGenre = vm::selectGenre,
            onSelectStudio = vm::selectCatalogStudio,
            onSelectPerformer = vm::selectPerformer
        )
    }
    if (allState.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
    MobileError(allState.errorMessage, onRetry = { vm.loadAllItems(reset = true) })
    if (allState.isEmpty && allState.errorMessage == null) {
        Text(stringResource(R.string.library_no_movies_matching_filters), style = MaterialTheme.typography.bodyMedium)
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp)) {
        items(allState.items, key = { it.id }) { item ->
            MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) {
                if (item.providerVideoId != null) onPlay(item.id) else onItem(item.id)
            }
        }
        item { if (allState.hasMore) TextButton(onClick = { vm.loadAllItems() }) { Text(stringResource(R.string.mobile_load_more)) } }
    }
}

@Composable
private fun MobileCatalogVisibilityFilters(vm: LibraryViewModel, hiddenOnly: Boolean) {
    FilterChip(selected = hiddenOnly, onClick = vm::toggleHiddenOnly, label = {
        Text(stringResource(R.string.library_show_hidden))
    })
    if (!hiddenOnly) {
        TextButton(onClick = vm::onSurpriseMeClicked) { Text(stringResource(R.string.mobile_shuffle)) }
    }
}
