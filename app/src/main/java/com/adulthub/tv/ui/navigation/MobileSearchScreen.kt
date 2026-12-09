package com.adulthub.tv.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.resolver.resolveResolverUrl
import com.adulthub.tv.ui.search.SearchViewModel
import com.adulthub.tv.ui.theme.NeonPink
import org.koin.compose.koinInject

@Composable
fun MobileSearchScreen(
    vm: SearchViewModel,
    initialQuery: String?,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit,
    onPerson: (String, String) -> Unit
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val clientManager: AdultHubClientManager = koinInject()
    LaunchedEffect(initialQuery) { if (!initialQuery.isNullOrBlank()) vm.onQueryChanged(initialQuery) }
    MobilePage(stringResource(R.string.nav_search)) {
        OutlinedTextField(
            state.query,
            vm::onQueryChanged,
            Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.mobile_search_hint)) },
            trailingIcon = {
                if (state.query.isNotEmpty()) {
                    TextButton(onClick = vm::clearQuery) { Text(stringResource(R.string.action_confirm_clear)) }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            singleLine = true
        )
        if (state.query.isBlank() && state.recentQueries.isNotEmpty()) {
            Text(stringResource(R.string.mobile_recent_searches), style = MaterialTheme.typography.labelLarge, color = NeonPink, modifier = Modifier.padding(top = 8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(state.recentQueries.take(8)) { query ->
                    AssistChip(onClick = { vm.onQueryChanged(query) }, label = { Text(query, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                }
            }
        }
        MobileError(state.errorMessage)
        if (state.isSearching) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).imePadding(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            if (state.movies.isNotEmpty()) {
                item(key = "h_movies") { MobileSearchSectionHeader(stringResource(R.string.mobile_movies)) }
                items(state.movies, key = { "m${it.id}" }) { item ->
                    MobileMediaCard(item.title, clientManager.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) {
                        if (item.providerVideoId != null) onPlay(item.id) else onItem(item.id)
                    }
                }
                // The grid shows one page at a time; without this the rest of the
                // matches never arrives on mobile.
                if (state.hasMoreMovies) {
                    item(key = "movies_more") {
                        TextButton(
                            onClick = vm::loadMoreMovies,
                            enabled = !state.isLoadingMoreMovies
                        ) {
                            Text(stringResource(R.string.mobile_load_more))
                        }
                    }
                }
            }
            if (state.actors.isNotEmpty()) {
                item(key = "h_actors") { MobileSearchSectionHeader(stringResource(R.string.mobile_performers)) }
                items(state.actors, key = { "p${it.id}" }) { person ->
                    MobileMediaCard(person.name, clientManager.getPersonImageUrl(person.id, photoUrl = person.photoUrl)) {
                        onPerson(person.id, person.name)
                    }
                }
            }
            if (state.channelVideos.isNotEmpty()) {
                item(key = "h_channels") { MobileSearchSectionHeader(stringResource(R.string.mobile_channel_videos)) }
                items(state.channelVideos, key = { "c${it.id}" }) { video ->
                    MobileMediaCard(
                        video.title,
                        resolveResolverUrl(video.thumbnail, state.resolverBaseUrl),
                        itemId = video.providerVideoId.ifBlank { video.id }
                    ) { onPlay(video.providerVideoId.ifBlank { video.id }) }
                }
            }
            if (state.hasSearched && !state.isSearching &&
                state.movies.isEmpty() && state.actors.isEmpty() && state.channelVideos.isEmpty()
            ) {
                item(key = "no_results") {
                    Text(
                        stringResource(R.string.mobile_no_results, state.query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 18.dp).fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileSearchSectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = NeonPink,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
    )
}
