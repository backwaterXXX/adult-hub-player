package com.adulthub.tv.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.ui.components.TvPageHeader
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.OledBlack
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun LibraryScreen(
    onNavigateBack: () -> Unit,
    onNavigateToItemDetail: (String) -> Unit,
    onNavigateToPersonDetail: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToPlayer: (String) -> Unit = {},
    initialCategoryId: String? = null,
    isCurrentDestination: Boolean = true,
    viewModel: LibraryViewModel = koinViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val contentFocusRequester = remember { FocusRequester() }
    var hasBeenCurrentDestination by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(initialCategoryId) {
        initialCategoryId?.let(viewModel::openCategory)
    }

    val handleBack: () -> Unit = {
        when {
            state.selectedTab == LibraryTab.CATEGORIES && state.categoriesState.selectedCategory != null -> {
                viewModel.selectCategory(null)
            }

            state.selectedTab == LibraryTab.STUDIOS && state.studiosState.selectedStudio != null -> {
                viewModel.selectStudio(null)
            }

            state.selectedTab == LibraryTab.CHANNELS && state.channelsState.selectedChannel != null -> {
                viewModel.selectChannel(null)
            }

            else -> onNavigateBack()
        }
    }

    BackHandler(onBack = handleBack)

    LaunchedEffect(isCurrentDestination) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) {
                // Refresh only the visible fragment/changed items; the list stays
                // composed so focus, scroll and filters are kept.
                viewModel.refreshVisible()
                delay(100L)
                runCatching { contentFocusRequester.restoreFocusedChild() }
            }
            hasBeenCurrentDestination = true
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.navEvents.collect { event ->
            runCatching { contentFocusRequester.saveFocusedChild() }
            when (event) {
                is LibraryNavEvent.NavigateToItemDetail -> onNavigateToItemDetail(event.itemId)
                is LibraryNavEvent.NavigateToPersonDetail -> onNavigateToPersonDetail(event.personId, event.personName)
                is LibraryNavEvent.NavigateToPlayer -> onNavigateToPlayer(event.itemId)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(OledBlack)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(contentFocusRequester)
                .focusGroup()
                .focusRestorer()
        ) {
            // Header with Back button and TabRow
            TvPageHeader(
                title = stringResource(R.string.library_catalog_title),
                onBack = handleBack
            ) {
                // Tabs
                LibraryTab.entries.forEach { tab ->
                    val isSelected = state.selectedTab == tab
                    if (isSelected) {
                        TvPrimaryButton(
                            onClick = { viewModel.selectTab(tab) },
                            modifier = Modifier.height(38.dp)
                        ) {
                            Text(
                                text = stringResource(tab.titleRes),
                                fontSize = 13.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                            )
                        }
                    } else {
                        TvSecondaryButton(
                            onClick = { viewModel.selectTab(tab) },
                            modifier = Modifier.height(38.dp)
                        ) {
                            Text(
                                text = stringResource(tab.titleRes),
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            // Tab Content
            Box(modifier = Modifier.weight(1f)) {
                LibraryTabContent(state = state, viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun LibraryTabContent(
    state: LibraryUiState,
    viewModel: LibraryViewModel
) {
    when (state.selectedTab) {
        LibraryTab.ALL -> {
            AllItemsTab(
                state = state.allState,
                onMovieClick = viewModel::onMovieClicked,
                onLoadMore = { viewModel.loadAllItems(reset = false) },
                onRetry = { viewModel.loadAllItems(reset = true) },
                onSortChange = viewModel::setSort,
                onToggleFavorites = viewModel::toggleFavoritesOnly,
                onToggleUnwatched = viewModel::toggleUnwatchedOnly,
                onToggleHidden = viewModel::toggleHiddenOnly,
                onDurationFilterChange = viewModel::setDurationFilter,
                onSelectQuality = viewModel::setQualityFilter,
                onSelectGenre = viewModel::selectGenre,
                onSelectStudio = viewModel::selectCatalogStudio,
                onSelectPerformer = viewModel::selectPerformer,
                onLoadGenres = viewModel::loadGenresForFilter,
                onLoadStudios = viewModel::loadStudiosForFilter,
                onLoadPerformers = viewModel::loadPerformersForFilter,
                onSurpriseMe = viewModel::onSurpriseMeClicked,
                getImageUrl = viewModel::getItemImageUrl
            )
        }

        LibraryTab.RANDOM -> {
            AllItemsTab(
                state = state.randomState,
                onMovieClick = viewModel::onMovieClicked,
                onLoadMore = { viewModel.loadRandomItems() },
                onRetry = { viewModel.shuffleRandom() },
                onSortChange = { _, _ -> },
                onToggleFavorites = viewModel::toggleRandomFavoritesOnly,
                onToggleUnwatched = viewModel::toggleRandomUnwatchedOnly,
                onDurationFilterChange = viewModel::setRandomDurationFilter,
                onSelectQuality = viewModel::setRandomQuality,
                onSelectGenre = viewModel::selectRandomGenre,
                onSelectStudio = viewModel::selectRandomStudio,
                onSelectPerformer = viewModel::selectRandomPerformer,
                onLoadGenres = viewModel::loadGenresForFilter,
                onLoadStudios = viewModel::loadStudiosForFilter,
                onLoadPerformers = viewModel::loadPerformersForFilter,
                onSurpriseMe = viewModel::onSurpriseMeClicked,
                getImageUrl = viewModel::getItemImageUrl,
                isRandom = true,
                onShuffle = viewModel::shuffleRandom
            )
        }

        LibraryTab.CATEGORIES -> {
            CategoriesTab(
                state = state.categoriesState,
                onCategoryClick = viewModel::selectCategory,
                onMovieClick = viewModel::onMovieClicked,
                onBackToCategories = { viewModel.selectCategory(null) },
                onRetry = viewModel::loadCategories,
                onRetryCategoryMovies = viewModel::retrySelectedCategoryMovies,
                onLoadMore = viewModel::loadMoreCategoryMovies,
                getImageUrl = viewModel::getItemImageUrl
            )
        }

        LibraryTab.ACTORS -> {
            ActorsTab(
                state = state.actorsState,
                onPersonClick = viewModel::onPersonClicked,
                onSelectLetter = viewModel::selectAlphabetLetter,
                onToggleOnlyWithPhoto = viewModel::toggleOnlyWithPhoto,
                onSetSort = viewModel::setActorSort,
                onToggleFiltersVisible = viewModel::toggleActorFiltersVisible,
                onRetry = { viewModel.loadActors() },
                onLoadMore = viewModel::loadMoreActors,
                onSearchQueryChange = viewModel::setActorSearchQuery,
                getImageUrl = viewModel::getPersonImageUrl
            )
        }

        LibraryTab.STUDIOS -> {
            StudiosTab(
                state = state.studiosState,
                onStudioClick = viewModel::selectStudio,
                onMovieClick = viewModel::onMovieClicked,
                onBackToStudios = { viewModel.selectStudio(null) },
                onRetry = viewModel::loadStudios,
                onRetryStudioMovies = viewModel::retrySelectedStudioMovies,
                onLoadMore = viewModel::loadMoreStudioMovies,
                getImageUrl = viewModel::getItemImageUrl
            )
        }

        LibraryTab.CHANNELS -> {
            LibraryChannels(state, viewModel)
        }
    }
}

@Composable
private fun LibraryChannels(state: LibraryUiState, viewModel: LibraryViewModel) {
    ChannelsTab(
        state = state.channelsState,
        onChannelClick = viewModel::selectChannel,
        onVideoClick = viewModel::onChannelVideoClicked,
        onBackToChannels = { viewModel.selectChannel(null) },
        onRetry = viewModel::loadChannels,
        onRetryChannelVideos = viewModel::retrySelectedChannelVideos,
        onLoadMore = viewModel::loadMoreChannelVideos,
        onSortModeChange = viewModel::setChannelSortMode,
        onHideChannel = viewModel::hideCurrentChannel,
        onPlayChannelDraw = viewModel::playChannelDraw,
        onDurationFilterChange = viewModel::setChannelDurationFilter,
        getVideoThumbnailUrl = viewModel::getChannelVideoThumbnailUrl
    )
}
