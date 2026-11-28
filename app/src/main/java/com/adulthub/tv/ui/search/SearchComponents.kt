package com.adulthub.tv.ui.search

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.resolver.VideoDto
import com.adulthub.tv.data.resolver.resolveResolverUrl
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.MovieCard
import com.adulthub.tv.ui.components.PersonCard
import com.adulthub.tv.ui.theme.CardSurface
import com.adulthub.tv.ui.theme.CardSurfaceFocused
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextPrimary
import com.adulthub.tv.ui.theme.TextSecondary
import kotlinx.coroutines.flow.distinctUntilChanged
import org.koin.compose.koinInject

@Composable
internal fun SearchInputField(
    value: String,
    onValueChange: (String) -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val searchInputHint = stringResource(R.string.library_search_input_hint)
    val isFocused by interactionSource.collectIsFocusedAsState()
    var isEditing by rememberSaveable { mutableStateOf(false) }
    var editorHadFocus by rememberSaveable { mutableStateOf(false) }
    val editFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isEditing) {
        if (isEditing) runCatching { editFocusRequester.requestFocus() }
    }

    Box(
        modifier = modifier
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(CardSurface)
            .border(
                width = if (isFocused) 2.dp else 1.dp,
                color = if (isFocused) NeonPink else Color.White.copy(alpha = 0.2f),
                shape = RoundedCornerShape(14.dp)
            )
            .focusRequester(focusRequester)
            .padding(horizontal = 20.dp)
            .then(
                if (isEditing) {
                    Modifier
                } else {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = {
                            editorHadFocus = false
                            isEditing = true
                        }
                    )
                }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        if (isEditing) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = TextStyle(
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                ),
                singleLine = true,
                cursorBrush = SolidColor(NeonPink),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                interactionSource = interactionSource,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(editFocusRequester)
                    .onFocusChanged {
                        if (it.isFocused) {
                            editorHadFocus = true
                        } else if (editorHadFocus) {
                            editorHadFocus = false
                            isEditing = false
                        }
                    }
            )
        } else {
            Text(
                text = value.ifEmpty { searchInputHint },
                style = TextStyle(
                    color = if (value.isEmpty()) Color.White.copy(alpha = 0.45f) else Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            )
        }
    }
}

@Composable
internal fun SearchSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge.copy(
            fontWeight = FontWeight.Bold,
            color = TextPrimary
        ),
        modifier = Modifier.padding(vertical = 4.dp)
    )
}

/** True while the movies grid can still append another page. */
private fun canAppendMovies(uiState: SearchUiState): Boolean = uiState.movies.isNotEmpty() &&
    uiState.hasMoreMovies && !uiState.isLoadingMoreMovies

/** Ask for the next page once the last cards of the grid are close to view. */
@Composable
private fun MoviesPagingEffect(
    gridState: LazyGridState,
    movies: List<TvItem>,
    hasMoreMovies: Boolean,
    isLoadingMoreMovies: Boolean,
    onLoadMoreMovies: () -> Unit
) {
    LaunchedEffect(gridState, movies.size, hasMoreMovies, isLoadingMoreMovies) {
        // Movies are the first grid items, so the last card sits at index
        // ``movies.size`` (the section header occupies index 0). Comparing
        // against the whole grid would wait for the performer rows below.
        val lastMovieIndex = movies.size
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .distinctUntilChanged()
            .collect { lastVisibleIndex ->
                if (hasMoreMovies && !isLoadingMoreMovies &&
                    lastVisibleIndex != null && lastVisibleIndex >= lastMovieIndex - 6
                ) {
                    onLoadMoreMovies()
                }
            }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun SearchResultsList(
    uiState: SearchUiState,
    onLoadMoreMovies: () -> Unit,
    resolverBaseUrl: String,
    resultsFocusRequester: FocusRequester,
    onNavigateToItemDetail: (itemId: String) -> Unit,
    onNavigateToPersonDetail: (personId: String, personName: String) -> Unit,
    onNavigateToPlayer: (itemId: String) -> Unit,
    modifier: Modifier = Modifier,
    clientManager: AdultHubClientManager = koinInject()
) {
    val movies = uiState.movies
    val actors = uiState.actors
    val channelVideos = uiState.channelVideos
    val isLoading = uiState.isSearching
    val gridState = rememberLazyGridState()

    MoviesPagingEffect(
        gridState = gridState,
        movies = movies,
        hasMoreMovies = canAppendMovies(uiState),
        isLoadingMoreMovies = uiState.isLoadingMoreMovies,
        onLoadMoreMovies = onLoadMoreMovies
    )

    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 250.dp),
        state = gridState,
        modifier = modifier
            .focusRequester(resultsFocusRequester)
            .focusRestorer(),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        if (movies.isNotEmpty()) {
            item(key = "section_movies_header", span = { GridItemSpan(maxLineSpan) }) {
                SearchSectionHeader(
                    stringResource(
                        R.string.library_section_movies,
                        if (uiState.moviesTotalCount > movies.size) uiState.moviesTotalCount else movies.size
                    )
                )
            }

            items(items = movies, key = { "movie_${it.id}" }) { item ->
                val imageUrl = clientManager.getItemImageUrl(item)
                MovieCard(
                    item = item,
                    imageUrl = imageUrl,
                    onClick = { onNavigateToItemDetail(item.id) },
                    cardWidth = null
                )
            }

            item(key = "section_movies_spacer", span = { GridItemSpan(maxLineSpan) }) {
                Spacer(modifier = Modifier.height(4.dp))
            }
        }

        // Keep performer results in the same vertical scroll as movies.
        if (actors.isNotEmpty()) {
            item(key = "section_actors_header", span = { GridItemSpan(maxLineSpan) }) {
                SearchSectionHeader(stringResource(R.string.library_section_performers, actors.size))
            }

            items(items = actors, key = { "person_${it.id}" }) { person ->
                val imageUrl = clientManager.getPersonImageUrl(person.id, photoUrl = person.photoUrl)
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PersonCard(
                        person = person,
                        imageUrl = imageUrl,
                        onClick = { onNavigateToPersonDetail(person.id, person.name) }
                    )
                }
            }
        }

        if (channelVideos.isNotEmpty()) {
            item(key = "section_channel_videos_header", span = { GridItemSpan(maxLineSpan) }) {
                SearchSectionHeader(stringResource(R.string.library_section_channel_videos, channelVideos.size))
            }

            items(items = channelVideos, key = { "resolver_${it.id}" }) { video ->
                ResolverVideoCard(
                    video = video,
                    imageUrl = resolveResolverUrl(video.thumbnail, resolverBaseUrl),
                    onClick = {
                        onNavigateToPlayer(video.providerVideoId.ifBlank { video.id })
                    }
                )
            }
        }

        if (isLoading) {
            item(key = "search_in_progress", span = { GridItemSpan(maxLineSpan) }) {
                LoadingIndicator(
                    message = stringResource(R.string.library_searching_remaining_sources),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)
                )
            }
        }
    }
}

@Composable
internal fun ResolverVideoCard(
    video: VideoDto,
    imageUrl: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
        scale = CardDefaults.scale(scale = 1f, focusedScale = 1.06f),
        border = CardDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.12f))),
            focusedBorder = Border(BorderStroke(3.5.dp, NeonPink))
        ),
        colors = CardDefaults.colors(
            containerColor = CardSurface,
            focusedContainerColor = CardSurfaceFocused
        )
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                    .background(SurfaceDark)
            ) {
                if (imageUrl.isNotBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = video.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    maxLines = 1,
                    fontWeight = FontWeight.SemiBold
                )
                val metadata = (video.performers.firstOrNull() ?: video.categories.firstOrNull()).orEmpty()
                if (metadata.isNotBlank()) {
                    Text(
                        text = metadata,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
