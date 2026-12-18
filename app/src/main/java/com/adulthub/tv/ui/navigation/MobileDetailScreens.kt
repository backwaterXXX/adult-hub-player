package com.adulthub.tv.ui.navigation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.adulthub.tv.R
import com.adulthub.tv.data.model.ShuffleContextMode
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.ui.components.LocalPlaybackActivatePrewarm
import com.adulthub.tv.ui.components.formattedDurationLabel
import com.adulthub.tv.ui.detail.ItemDetailNavEvent
import com.adulthub.tv.ui.detail.ItemDetailViewModel
import com.adulthub.tv.ui.person.PersonDetailViewModel
import com.adulthub.tv.ui.theme.NeonPink

@Composable
fun MobilePersonScreen(
    vm: PersonDetailViewModel,
    personId: String,
    personName: String,
    onItem: (String) -> Unit
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(personId, personName) { vm.loadPerson(personId, personName) }
    MobilePage(state.person?.name ?: personName, state.errorMessage) {
        // The same states the TV person screen shows: a loading indicator while the
        // profile resolves, a retry on a failed profile, and a retry for a failed
        // filmography (the profile above it stays visible).
        if (state.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        MobileError(state.errorMessage, onRetry = { vm.loadPerson(personId, personName) })
        MobileError(state.moviesErrorMessage, onRetry = vm::reloadMovies)
        state.person?.bio?.let { Text(it) }
        LazyColumn {
            items(state.movies, key = { it.id }) { item ->
                MobileMediaCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) { onItem(item.id) }
            }
        }
    }
}

@Composable
fun MobileItemDetailScreen(
    vm: ItemDetailViewModel,
    itemId: String,
    onBack: () -> Unit,
    onPlay: (String, Boolean?) -> Unit,
    onItem: (String) -> Unit,
    onPerson: (String, String) -> Unit,
    onSearch: (String) -> Unit,
    isCurrentDestination: Boolean = true
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val prewarmActivate = LocalPlaybackActivatePrewarm.current
    var hasBeenCurrentDestination by rememberSaveable(itemId) { mutableStateOf(false) }
    LaunchedEffect(itemId) { vm.loadDetails(itemId) }
    LaunchedEffect(isCurrentDestination, itemId) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) vm.loadDetails(itemId, refresh = true)
            hasBeenCurrentDestination = true
        }
    }
    // Opening the details screen means a play is one tap away: warm the
    // stream in the background, deduped with the card-click hint.
    LaunchedEffect(itemId) {
        prewarmActivate(TvItem(id = itemId, title = state.item?.title ?: ""))
    }
    LaunchedEffect(vm) {
        vm.navEvents.collect { event ->
            when (event) {
                is ItemDetailNavEvent.NavigateToPlayer -> onPlay(event.itemId, event.resume)
                is ItemDetailNavEvent.NavigateToItemDetail -> onItem(event.itemId)
                is ItemDetailNavEvent.NavigateToPersonDetail -> onPerson(event.personId, event.personName)
                ItemDetailNavEvent.NavigateBack -> onBack()
            }
        }
    }
    MobilePage(state.item?.title ?: stringResource(R.string.mobile_details), state.errorMessage) {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.item?.let { media ->
                AsyncImage(vm.getItemImageUrl(media), contentDescription = media.title, modifier = Modifier.fillMaxWidth().height(280.dp))
                val durationText = formattedDurationLabel(media)
                Text(listOfNotNull(media.year?.toString(), durationText.takeIf(String::isNotBlank)).joinToString(" • "))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onPlay(media.id, false) }) { Text(stringResource(R.string.mobile_play)) }
                    OutlinedButton(onClick = { onPlay(media.id, true) }) { Text(stringResource(R.string.mobile_resume)) }
                    FilterChip(
                        selected = state.isFavorite,
                        onClick = vm::toggleFavorite,
                        label = { Text(if (state.isFavorite) stringResource(R.string.mobile_favorite_on) else stringResource(R.string.mobile_favorite_off)) }
                    )
                    FilterChip(
                        selected = media.isPlayed,
                        onClick = vm::toggleWatched,
                        label = { Text(if (media.isPlayed) stringResource(R.string.mobile_watched) else stringResource(R.string.mobile_mark_watched)) }
                    )
                }
                if (!media.isTelegram) {
                    OutlinedButton(onClick = vm::toggleHidden, enabled = !state.isChangingHidden) {
                        Text(stringResource(if (media.isHidden) R.string.library_restore_video else R.string.library_hide_video))
                    }
                    state.hiddenError?.let { Text(it) }
                }
                Text(media.overview.orEmpty())
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ShuffleContextMode.entries.forEach { mode ->
                        OutlinedButton(onClick = { vm.playRandomContextual(mode) }) { Text(stringResource(mode.labelRes)) }
                    }
                }
                Text(stringResource(R.string.mobile_genres), style = MaterialTheme.typography.titleMedium)
                Row {
                    media.genres.forEach { tag -> TextButton(onClick = { onSearch(tag) }) { Text(tag) } }
                }
                Text(stringResource(R.string.mobile_cast), style = MaterialTheme.typography.titleMedium)
                media.people.forEach { person ->
                    TextButton(onClick = { onPerson(person.id, person.name) }) {
                        Text(listOfNotNull(person.name, person.role).joinToString(" • "))
                    }
                }
            }
            if (state.similarItems.isNotEmpty()) {
                Text(stringResource(R.string.mobile_similar), style = MaterialTheme.typography.titleLarge, color = NeonPink)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.similarItems, key = { it.id }) { item ->
                        MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) { onItem(item.id) }
                    }
                }
            }
        }
    }
}
