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
fun MobileLibraryScreen(
    vm: LibraryViewModel,
    initialCategoryId: String?,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit,
    onPerson: (String, String) -> Unit
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    // The tab lives in the view model only: it is restored from the SavedStateHandle after
    // process death, and the saved per-tab focus item is written for the tab that is shown.
    val tab = state.selectedTab
    LaunchedEffect(initialCategoryId) { if (!initialCategoryId.isNullOrBlank()) vm.openCategory(initialCategoryId) }
    MobilePage(stringResource(R.string.nav_library), horizontalPadding = 12.dp, verticalPadding = 6.dp, contentGap = 4.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.widthIn(min = maxWidth).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LibraryTab.entries.forEach { option ->
                    TextButton(onClick = { vm.selectTab(option) }) {
                        Text(stringResource(option.titleRes), color = if (option == tab) NeonPink else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        when (tab) {
            LibraryTab.ALL -> MobileAllItemsTab(vm = vm, allState = state.allState, onItem = onItem, onPlay = onPlay)
            LibraryTab.RANDOM -> MobileRandomTab(vm = vm, randomState = state.randomState, onItem = onItem, onPlay = onPlay)
            LibraryTab.CATEGORIES -> MobileCategoriesTab(vm = vm, categoriesState = state.categoriesState, onItem = onItem)
            LibraryTab.ACTORS -> MobileActorsTab(vm = vm, actorsState = state.actorsState, onPerson = onPerson)
            LibraryTab.STUDIOS -> MobileStudiosTab(vm = vm, studiosState = state.studiosState, onItem = onItem)
            LibraryTab.CHANNELS -> MobileChannelsTab(vm = vm, channelsState = state.channelsState, onPlay = onPlay)
        }
    }
}

@Composable
private fun MobileAllItemsTab(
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
        TextButton(onClick = vm::onSurpriseMeClicked) { Text(stringResource(R.string.mobile_shuffle)) }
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
private fun MobileRandomTab(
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

@Composable
private fun MobileCategoriesTab(
    vm: LibraryViewModel,
    categoriesState: com.adulthub.tv.ui.library.CategoriesTabState,
    onItem: (String) -> Unit
) {
    val selected = categoriesState.selectedCategory
    if (selected != null) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { vm.selectCategory(null) }) { Text(stringResource(R.string.mobile_back_all_categories)) }
            Text(selected.name, style = MaterialTheme.typography.titleMedium)
            if (categoriesState.isLoadingCategoryMovies) LinearProgressIndicator(Modifier.fillMaxWidth())
            MobileError(categoriesState.categoryMoviesError ?: categoriesState.errorMessage)
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(categoriesState.categoryMovies, key = { it.id }) { item -> MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) { onItem(item.id) } }
                item { if (categoriesState.hasMoreCategoryMovies) TextButton(onClick = vm::loadMoreCategoryMovies) { Text(stringResource(R.string.mobile_load_more)) } }
            }
        }
    } else {
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(categoriesState.categories, key = { it.id }) { category ->
                MobileCatalogTile(category.name, pluralStringResource(R.plurals.mobile_titles_count, category.movieCount, category.movieCount)) { vm.selectCategory(category) }
            }
        }
    }
}

@Composable
private fun MobileActorsTab(
    vm: LibraryViewModel,
    actorsState: com.adulthub.tv.ui.library.ActorsTabState,
    onPerson: (String, String) -> Unit
) {
    Column {
        OutlinedTextField(actorsState.searchQuery, vm::setActorSearchQuery, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.mobile_find_performer)) }, singleLine = true)
        LazyRow {
            item {
                FilterChip(selected = actorsState.onlyWithPhoto, onClick = vm::toggleOnlyWithPhoto, label = { Text(stringResource(R.string.mobile_photo_only)) })
                FilterChip(selected = actorsState.selectedLetter == null, onClick = { vm.selectAlphabetLetter(null) }, label = { Text(stringResource(R.string.mobile_all)) })
            }
            items(('A'..'Z').toList()) { letter -> FilterChip(selected = actorsState.selectedLetter == letter, onClick = { vm.selectAlphabetLetter(letter) }, label = { Text(letter.toString()) }) }
        }
        MobileError(actorsState.errorMessage)
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(actorsState.filteredPersons, key = { it.id }) { person ->
                MobileMediaPosterCard(person.name, vm.getPersonImageUrl(person)) { onPerson(person.id, person.name) }
            }
            item { if (actorsState.hasMore) TextButton(onClick = vm::loadMoreActors) { Text(stringResource(R.string.mobile_load_more)) } }
        }
    }
}

@Composable
private fun MobileStudiosTab(
    vm: LibraryViewModel,
    studiosState: com.adulthub.tv.ui.library.StudiosTabState,
    onItem: (String) -> Unit
) {
    val selected = studiosState.selectedStudio
    if (selected != null) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { vm.selectStudio(null) }) { Text(stringResource(R.string.mobile_back_all_studios)) }
            Text(selected.name, style = MaterialTheme.typography.titleMedium)
            if (studiosState.isLoadingStudioMovies) LinearProgressIndicator(Modifier.fillMaxWidth())
            MobileError(studiosState.studioMoviesError ?: studiosState.errorMessage)
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(studiosState.studioMovies, key = { it.id }) { item -> MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) { onItem(item.id) } }
                item { if (studiosState.hasMoreStudioMovies) TextButton(onClick = vm::loadMoreStudioMovies) { Text(stringResource(R.string.mobile_load_more)) } }
            }
        }
    } else {
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(studiosState.studios, key = { it.id }) { studio ->
                val subtitle = studio.movieCount?.let { pluralStringResource(R.plurals.mobile_titles_count, it, it) }
                MobileCatalogTile(studio.name, subtitle) { vm.selectStudio(studio) }
            }
        }
    }
}

@Composable
private fun MobileChannelsTab(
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

@Composable
private fun MobileTaxonomyFilterMenus(
    tabState: AllItemsTabState,
    onLoadGenres: () -> Unit,
    onLoadStudios: () -> Unit,
    onLoadPerformers: () -> Unit,
    onSelectGenre: (TvCategory?) -> Unit,
    onSelectStudio: (TvStudio?) -> Unit,
    onSelectPerformer: (TvPerson?) -> Unit
) {
    var genreMenu by rememberSaveable { mutableStateOf(false) }
    var studioMenu by rememberSaveable { mutableStateOf(false) }
    var performerMenu by rememberSaveable { mutableStateOf(false) }

    Box {
        TextButton(onClick = {
            onLoadGenres()
            genreMenu = true
        }) { Text(tabState.selectedGenre?.name ?: stringResource(R.string.mobile_genre)) }
        DropdownMenu(expanded = genreMenu, onDismissRequest = { genreMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_genres)) }, onClick = {
                onSelectGenre(null)
                genreMenu = false
            })
            tabState.genres.forEach { genre ->
                DropdownMenuItem(text = { Text(genre.name) }, onClick = {
                    onSelectGenre(genre)
                    genreMenu = false
                })
            }
        }
    }
    Box {
        TextButton(onClick = {
            onLoadStudios()
            studioMenu = true
        }) { Text(tabState.selectedStudio?.name ?: stringResource(R.string.mobile_studio)) }
        DropdownMenu(expanded = studioMenu, onDismissRequest = { studioMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_studios)) }, onClick = {
                onSelectStudio(null)
                studioMenu = false
            })
            tabState.studios.forEach { studio ->
                DropdownMenuItem(text = { Text(studio.name) }, onClick = {
                    onSelectStudio(studio)
                    studioMenu = false
                })
            }
        }
    }
    Box {
        TextButton(onClick = {
            onLoadPerformers()
            performerMenu = true
        }) { Text(tabState.selectedPerformer?.name ?: stringResource(R.string.mobile_performer)) }
        DropdownMenu(expanded = performerMenu, onDismissRequest = { performerMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_performers)) }, onClick = {
                onSelectPerformer(null)
                performerMenu = false
            })
            tabState.performers.forEach { performer ->
                DropdownMenuItem(text = { Text(performer.name) }, onClick = {
                    onSelectPerformer(performer)
                    performerMenu = false
                })
            }
        }
    }
}
