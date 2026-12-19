package com.adulthub.tv.ui.detail

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.LocalPlaybackPrewarm
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.OledBlack
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun ItemDetailScreen(
    itemId: String,
    onNavigateBack: () -> Unit,
    onNavigateToPlayer: (String, Boolean?) -> Unit,
    onNavigateToItemDetail: (String) -> Unit,
    onNavigateToPersonDetail: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToSearch: (String) -> Unit = {},
    isCurrentDestination: Boolean = true,
    viewModel: ItemDetailViewModel = koinViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val contentFocusRequester = remember(itemId) { FocusRequester() }
    var hasBeenCurrentDestination by rememberSaveable(itemId) { mutableStateOf(false) }
    val context = LocalContext.current
    val tagExcludedMessage = stringResource(R.string.tag_excluded_snackbar)
    val settingsDataStore: SettingsDataStore = koinInject()
    val clientManager: AdultHubClientManager = koinInject()
    var selectedTagForAction by remember(itemId) { mutableStateOf<String?>(null) }

    LaunchedEffect(itemId) {
        viewModel.loadDetails(itemId)
    }

    // The details screen is the last stop before play, and the card-focus
    // hint is easily cancelled by a quick D-pad sweep; prewarm once here so
    // the stream is warm however fast the user clicks Play.
    val prewarmItem = LocalPlaybackPrewarm.current
    LaunchedEffect(state.item?.id) {
        state.item?.let(prewarmItem)
    }

    LaunchedEffect(isCurrentDestination, itemId) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) {
                // Coming back from the player refreshes changed metadata and artwork
                // while preserving the focused card/action.
                viewModel.loadDetails(itemId, refresh = true)
                delay(100L)
                runCatching { contentFocusRequester.restoreFocusedChild() }
            }
            hasBeenCurrentDestination = true
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.navEvents.collect { event ->
            when (event) {
                is ItemDetailNavEvent.NavigateToPlayer -> {
                    runCatching { contentFocusRequester.saveFocusedChild() }
                    onNavigateToPlayer(event.itemId, event.resume)
                }

                is ItemDetailNavEvent.NavigateToItemDetail -> {
                    runCatching { contentFocusRequester.saveFocusedChild() }
                    onNavigateToItemDetail(event.itemId)
                }

                is ItemDetailNavEvent.NavigateToPersonDetail -> {
                    runCatching { contentFocusRequester.saveFocusedChild() }
                    onNavigateToPersonDetail(event.personId, event.personName)
                }

                is ItemDetailNavEvent.NavigateBack -> onNavigateBack()
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(OledBlack)
    ) {
        when {
            state.isLoading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(message = stringResource(R.string.library_loading_movie_details))
                }
            }

            state.errorMessage != null && state.item == null -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    ErrorMessage(
                        message = state.errorMessage ?: stringResource(R.string.library_failed_to_load_movie),
                        onRetry = { viewModel.loadDetails(itemId) },
                        modifier = Modifier.fillMaxWidth(0.5f)
                    )
                }
            }

            state.item != null -> {
                val item = state.item!!
                val castActors = remember(item.people) {
                    item.people.filter { it.type == "Actor" || it.type == null }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(contentFocusRequester)
                        .focusRestorer(),
                    contentPadding = PaddingValues(bottom = 64.dp)
                ) {
                    item {
                        ItemDetailHeroBackdrop(
                            item = item,
                            backdropUrl = viewModel.getBackdropImageUrl(item),
                            settingsDataStore = settingsDataStore,
                            clientManager = clientManager,
                            onNavigateBack = onNavigateBack
                        )
                    }

                    item {
                        ItemDetailActionRow(
                            item = item,
                            isFavorite = state.isFavorite,
                            onPlay = viewModel::playMovie,
                            onResume = viewModel::resumeMovie,
                            onPlayRandom = viewModel::playRandom,
                            onPlayRandomContextual = viewModel::playRandomContextual,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onToggleWatched = viewModel::toggleWatched
                        )
                    }

                    item {
                        CatalogVisibilityAction(item, state, viewModel::toggleHidden)
                    }

                    if (item.genres.isNotEmpty() || item.tags.isNotEmpty()) {
                        item {
                            ItemDetailTaxonomyChips(
                                genres = item.genres,
                                tags = item.tags,
                                onTagSelected = { selectedTagForAction = it }
                            )
                        }
                    }

                    if (!item.overview.isNullOrBlank()) {
                        item {
                            ItemDetailOverviewSection(overview = item.overview)
                        }
                    }

                    if (castActors.isNotEmpty()) {
                        item {
                            ItemDetailCastSection(
                                castActors = castActors,
                                getPersonImageUrl = viewModel::getPersonImageUrl,
                                onPersonClick = viewModel::onCastPersonClicked
                            )
                        }
                    }

                    if (!item.isTelegram && state.similarItems.isNotEmpty()) {
                        item {
                            ItemDetailSimilarSection(
                                similarItems = state.similarItems,
                                getItemImageUrl = viewModel::getItemImageUrl,
                                onItemClick = viewModel::onSimilarMovieClicked
                            )
                        }
                    }
                }
            }
        }
    }

    selectedTagForAction?.let { tag ->
        ItemDetailTagActionDialog(
            tag = tag,
            onDismiss = { selectedTagForAction = null },
            onSearchTag = { selectedTag ->
                selectedTagForAction = null
                runCatching { contentFocusRequester.saveFocusedChild() }
                onNavigateToSearch(selectedTag)
            },
            onExcludeTag = { selectedTag ->
                selectedTagForAction = null
                viewModel.excludeTag(selectedTag)
                Toast.makeText(context, tagExcludedMessage, Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
private fun CatalogVisibilityAction(
    item: TvItem,
    state: ItemDetailUiState,
    onToggle: () -> Unit
) {
    if (item.isTelegram) return
    Column(Modifier.padding(horizontal = 48.dp)) {
        TvSecondaryButton(onClick = onToggle, enabled = !state.isChangingHidden) {
            Text(stringResource(if (item.isHidden) R.string.library_restore_video else R.string.library_hide_video))
        }
        state.hiddenError?.let { Text(it) }
    }
}
