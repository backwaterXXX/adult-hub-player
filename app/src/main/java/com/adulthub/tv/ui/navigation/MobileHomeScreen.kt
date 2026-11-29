package com.adulthub.tv.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adulthub.tv.R
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.ui.home.HomeNavEvent
import com.adulthub.tv.ui.home.HomeViewModel
import com.adulthub.tv.ui.home.SectionState
import kotlinx.coroutines.delay

@Composable
fun MobileHomeScreen(
    vm: HomeViewModel,
    isCurrentDestination: Boolean = true,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit,
    onPerson: (String, String) -> Unit,
    onSearch: () -> Unit,
    onLibrary: () -> Unit,
    onCategory: (String) -> Unit
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    var hasBeenCurrentDestination by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isCurrentDestination) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) {
                delay(500L)
                vm.loadWatchHistory()
            }
            hasBeenCurrentDestination = true
        }
    }
    LaunchedEffect(vm) {
        vm.navEvents.collect { event ->
            when (event) {
                is HomeNavEvent.NavigateToItemDetail -> onItem(event.itemId)
                is HomeNavEvent.NavigateToPlayer -> onPlay(event.itemId)
                is HomeNavEvent.NavigateToPersonDetail -> onPerson(event.personId, event.personName)
                is HomeNavEvent.NavigateToLibraryCategory -> onCategory(event.categoryId)
                HomeNavEvent.NavigateToLibrary -> onLibrary()
                HomeNavEvent.NavigateToSearch -> onSearch()
                HomeNavEvent.NavigateToSettings -> Unit
            }
        }
    }
    val homeTitle = if (state.libraryName.isBlank()) stringResource(R.string.nav_home) else state.libraryName
    MobilePage(homeTitle) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 6.dp)) {
            item { Button(onClick = onLibrary) { Text(stringResource(R.string.mobile_browse_library)) } }
            item { OutlinedButton(onClick = onSearch) { Text(stringResource(R.string.nav_search)) } }
            item { OutlinedButton(onClick = vm::onSurpriseMeClicked) { Text(stringResource(R.string.mobile_surprise_me)) } }
            item { FilterChip(selected = state.randomUnwatchedOnly, onClick = vm::toggleRandomUnwatchedOnly, label = { Text(stringResource(R.string.mobile_unwatched)) }) }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(top = 10.dp, bottom = 16.dp)) {
            mobileMediaSection(R.string.mobile_watch_history, state.watchHistorySection, vm::loadWatchHistory, vm::getItemImageUrl, onPlay, onItem)
            mobileMediaSection(R.string.mobile_recently_added, state.latestSection, vm::loadLatest, vm::getItemImageUrl, onPlay, onItem)
            mobileMediaSection(R.string.mobile_random_picks, state.randomSection, vm::loadRandom, vm::getItemImageUrl, onPlay, onItem)

            state.performersSection.errorMessage?.let { message ->
                mobileSectionFailure(R.string.mobile_performers, message, vm::loadPerformers)
            }
            if (state.performersSection.items.isNotEmpty()) {
                item { Text(stringResource(R.string.mobile_performers), style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold) }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(state.performersSection.items.take(12), key = { it.id }) { person ->
                            MobileMediaPosterCard(person.name, vm.getPersonImageUrl(person)) { onPerson(person.id, person.name) }
                        }
                    }
                }
            }
            state.categoryRows.forEach { row ->
                item { Text(row.categoryName, style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold) }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(row.items.take(12), key = { row.categoryId + it.id }) { media ->
                            MobileMediaPosterCard(media.title, vm.getItemImageUrl(media), itemId = media.id, providerVideoId = media.providerVideoId) { onItem(media.id) }
                        }
                    }
                }
            }
            if (state.categoryRowsLoading) {
                item(key = "category_rows_loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            state.categoryRowsErrorMessage?.let { message ->
                item(key = "category_rows_error") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(message, color = Color.White)
                        OutlinedButton(onClick = vm::reloadCategoryRows) { Text(stringResource(R.string.mobile_retry_categories)) }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.mobileSectionFailure(
    @StringRes title: Int,
    message: String,
    onRetry: () -> Unit
) {
    item(key = "${title}_error") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold)
            Text(message, color = Color.White.copy(alpha = 0.75f))
            OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.mobile_try_again)) }
        }
    }
}

private fun LazyListScope.mobileMediaSection(
    @StringRes title: Int,
    section: SectionState<TvItem>,
    onRetry: () -> Unit,
    getItemImageUrl: (TvItem) -> String?,
    onPlay: (String) -> Unit,
    onItem: (String) -> Unit
) {
    if (section.errorMessage != null) {
        mobileSectionFailure(title, section.errorMessage, onRetry)
        return
    }
    if (section.isLoading) {
        item(key = "${title}_loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        return
    }
    if (section.items.isEmpty()) return
    item { Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold) }
    item {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(end = 4.dp)) {
            items(section.items.take(12), key = { "$title-${it.id}" }) { media ->
                MobileMediaPosterCard(media.title, getItemImageUrl(media), itemId = media.id, providerVideoId = media.providerVideoId) {
                    if (media.providerVideoId != null || media.id.startsWith("telegram:")) onPlay(media.id) else onItem(media.id)
                }
            }
        }
    }
}
