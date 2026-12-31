package com.adulthub.tv.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.MovieCard
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.CardSurface
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextSecondary
import kotlinx.coroutines.delay

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun AllItemsTab(
    state: AllItemsTabState,
    onMovieClick: (TvItem) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onSortChange: (String, SortOrder) -> Unit,
    onToggleFavorites: () -> Unit,
    onToggleUnwatched: () -> Unit,
    modifier: Modifier = Modifier,
    onDurationFilterChange: (DurationFilter) -> Unit = {},
    onSelectQuality: (QualityTier) -> Unit = {},
    onSelectGenre: (TvCategory?) -> Unit,
    onSelectStudio: (TvStudio?) -> Unit,
    onSelectPerformer: (TvPerson?) -> Unit,
    onLoadGenres: () -> Unit,
    onLoadStudios: () -> Unit,
    onLoadPerformers: () -> Unit,
    onSurpriseMe: () -> Unit,
    onToggleHidden: (() -> Unit)? = null,
    getImageUrl: (TvItem) -> String,
    isRandom: Boolean = false,
    onShuffle: () -> Unit = {}
) {
    var filterPicker by rememberSaveable { mutableStateOf<CatalogFilter?>(null) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    val filtersButtonFocusRequester = remember { FocusRequester() }
    val filterPanelFirstFocusRequester = remember { FocusRequester() }
    val gridFocusRequester = remember { FocusRequester() }
    val pickerFocusRequesters = remember { CatalogFilter.entries.associateWith { FocusRequester() } }
    // Every hand-over of the D-pad is armed by the action that needs it and served when the target
    // node is on screen, so nothing here depends on how long a television takes to recompose.
    var focusFilterPanel by remember { mutableStateOf(false) }
    var returnFocusToFiltersButton by remember { mutableStateOf(false) }
    var pickerAwaitingFocus by remember { mutableStateOf<CatalogFilter?>(null) }
    val gridState = rememberLazyGridState()
    val focusRequesterMap = remember { mutableMapOf<String, FocusRequester>() }
    // Drop requesters of items that left the list, but keep the ones still
    // present: the return-to-grid restore looks the opened card up by id, and
    // wiping the whole map here would make it no-op and fall back to a
    // positional restore that lands on whatever shifted into the old index.
    LaunchedEffect(state.items) {
        focusRequesterMap.keys.retainAll(state.items.mapTo(HashSet()) { it.id })
    }
    val hasGridItems = !state.isLoading && !state.isEmpty &&
        !(state.errorMessage != null && state.items.isEmpty()) &&
        state.items.isNotEmpty()
    // One docked surface at the right edge: the option list of a catalog while one is open, the
    // filter controls otherwise. Nothing is ever drawn on top of the list.
    val dockedSlot = filterPanelSlot(filtersOpen, filterPicker)

    val closeFilterPicker: () -> Unit = {
        filterPicker?.let { closed ->
            // Handing the D-pad back has to wait for the panel to be on screen again; the option
            // list hid its buttons, and a request issued now would be dropped.
            if (filtersOpen) pickerAwaitingFocus = closed
        }
        filterPicker = null
    }

    BackHandler(enabled = dockedSlot == FilterPanelSlot.CONTROLS) {
        when (filterControlsBack()) {
            FilterPanelExit.TO_TRIGGER -> {
                returnFocusToFiltersButton = true
                filtersOpen = false
            }

            FilterPanelExit.TO_GRID, FilterPanelExit.STAY -> Unit
        }
    }

    // The docked panel decides what happens at each of its edges, so the top bar and the screen edge
    // cannot take the cursor away while the viewer is working through the filters. Only the edge that
    // aims at the list lets the key through, and the panel stays docked while the cursor browses there.
    val controlsEdge: (FocusDirection) -> FilterPanelEdge? = { direction ->
        when (direction) {
            FocusDirection.Up -> FilterPanelEdge.UP
            FocusDirection.Down -> FilterPanelEdge.DOWN
            FocusDirection.Left -> FilterPanelEdge.LEFT
            FocusDirection.Right -> FilterPanelEdge.RIGHT
            else -> null
        }
    }
    val handCursorOver: (FilterPanelExit) -> Boolean = { exit ->
        when (exit) {
            FilterPanelExit.TO_TRIGGER -> {
                returnFocusToFiltersButton = true
                filtersOpen = false
            }

            // The list is the neighbour the key was aiming at, so this move needs no state change and
            // no second focus request issued in the middle of the first one.
            FilterPanelExit.TO_GRID, FilterPanelExit.STAY -> Unit
        }
        filterControlsExitConsumed(exit)
    }
    val activeFilterCount = listOf(
        state.favoritesOnly,
        state.unwatchedOnly,
        state.quality != QualityTier.ALL,
        state.durationFilter != DurationFilter.ALL,
        state.selectedGenre != null,
        state.selectedStudio != null,
        state.selectedPerformer != null
    ).count { it }

    LaunchedEffect(state.lastSelectedItemId) {
        val targetId = state.lastSelectedItemId ?: return@LaunchedEffect
        val index = state.items.indexOfFirst { it.id == targetId }
        if (index >= 0) {
            gridState.scrollToItem(index)
            delay(150L)
            runCatching {
                focusRequesterMap[targetId]?.requestFocus()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 48.dp)
    ) {
        // Compact top bar: count, collapsible side-filter toggle, sort, and shuffle.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = pluralStringResource(
                    R.plurals.library_movies_count,
                    state.totalCount,
                    state.totalCount
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )
            val filtersLabel = if (activeFilterCount > 0) {
                stringResource(R.string.library_filters_button_count, activeFilterCount)
            } else {
                stringResource(R.string.library_filters_button)
            }
            val filtersButtonModifier = Modifier
                .height(36.dp)
                .focusRequester(filtersButtonFocusRequester)
                .focusOnAttach(
                    filtersButtonFocusRequester,
                    armed = returnFocusToFiltersButton,
                    onServed = { returnFocusToFiltersButton = false }
                )
            val toggleFilters: () -> Unit = {
                if (filtersOpen) {
                    returnFocusToFiltersButton = true
                    filtersOpen = false
                } else {
                    focusFilterPanel = true
                    filtersOpen = true
                }
            }
            if (filtersOpen || activeFilterCount > 0) {
                TvPrimaryButton(onClick = toggleFilters, modifier = filtersButtonModifier) {
                    Text(text = filtersLabel, fontSize = 12.sp)
                }
            } else {
                TvSecondaryButton(onClick = toggleFilters, modifier = filtersButtonModifier) {
                    Text(text = filtersLabel, fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            // Sort controls are hidden on the Random tab: the order is always random.
            if (!isRandom) {
                TvSecondaryButton(
                    onClick = {
                        val nextSort = when (state.sortBy) {
                            "DateCreated" -> "SortName"
                            "SortName" -> "Runtime"
                            else -> "DateCreated"
                        }
                        onSortChange(nextSort, state.sortOrder)
                    },
                    modifier = Modifier.height(36.dp)
                ) {
                    val label = stringResource(
                        when (state.sortBy) {
                            "DateCreated" -> R.string.library_sort_by_date_added
                            "SortName" -> R.string.library_sort_by_title
                            "Runtime" -> R.string.library_sort_by_duration
                            else -> R.string.library_sort_by_default
                        }
                    )
                    Text(text = stringResource(R.string.library_sort_value, label), fontSize = 12.sp)
                }

                TvSecondaryButton(
                    onClick = {
                        val nextOrder = if (state.sortOrder == SortOrder.DESCENDING) {
                            SortOrder.ASCENDING
                        } else {
                            SortOrder.DESCENDING
                        }
                        onSortChange(state.sortBy, nextOrder)
                    },
                    modifier = Modifier.height(36.dp)
                ) {
                    val arrow = if (state.sortOrder == SortOrder.DESCENDING) {
                        stringResource(R.string.library_sort_order_desc)
                    } else {
                        stringResource(R.string.library_sort_order_asc)
                    }
                    Text(text = arrow, fontSize = 12.sp)
                }
            }
            if (isRandom) {
                TvPrimaryButton(onClick = onShuffle, modifier = Modifier.height(36.dp)) {
                    Text(stringResource(R.string.library_shuffle), fontSize = 12.sp)
                }
            } else {
                onToggleHidden?.let { toggle ->
                    TvSecondaryButton(onClick = toggle, modifier = Modifier.height(36.dp)) {
                        Text(
                            stringResource(if (state.hiddenOnly) R.string.library_show_visible else R.string.library_show_hidden),
                            fontSize = 12.sp
                        )
                    }
                }
                if (!state.hiddenOnly) {
                    TvPrimaryButton(onClick = onSurpriseMe, modifier = Modifier.height(36.dp)) {
                        Text(stringResource(R.string.home_play_random), fontSize = 12.sp)
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                Box(modifier = Modifier.fillMaxSize()) {
                    when {
                        state.isLoading -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                LoadingIndicator(message = stringResource(R.string.library_loading_movies))
                            }
                        }

                        state.errorMessage != null && state.items.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                ErrorMessage(
                                    message = state.errorMessage,
                                    onRetry = onRetry,
                                    modifier = Modifier.fillMaxWidth(0.5f)
                                )
                            }
                        }

                        state.isEmpty -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = stringResource(
                                        if (isRandom) R.string.library_random_empty else R.string.library_no_movies_matching_filters
                                    ),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = TextSecondary
                                )
                                // A filter can empty every loaded page while later pages still
                                // match, so the way forward stays reachable from an empty grid.
                                if (state.hasMore) {
                                    TvSecondaryButton(
                                        onClick = onLoadMore,
                                        modifier = Modifier.padding(top = 16.dp).height(44.dp)
                                    ) {
                                        Text(text = stringResource(R.string.library_load_more_movies))
                                    }
                                }
                            }
                        }

                        else -> {
                            LazyVerticalGrid(
                                // The panel is part of the layout, so the grid keeps its readable
                                // card width by giving up a column instead of being covered up.
                                columns = GridCells.Fixed(filterPanelGridColumns(dockedSlot != FilterPanelSlot.NONE)),
                                state = gridState,
                                contentPadding = PaddingValues(top = 8.dp, bottom = 48.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .focusRequester(gridFocusRequester)
                                    .focusRestorer()
                            ) {
                                items(
                                    items = state.items,
                                    key = { it.id }
                                ) { item ->
                                    val requester = remember(item.id) {
                                        focusRequesterMap.getOrPut(item.id) { FocusRequester() }
                                    }
                                    MovieCard(
                                        item = item,
                                        imageUrl = getImageUrl(item),
                                        onClick = { onMovieClick(item) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(requester)
                                    )
                                }

                                // Manual pagination is deliberate on TV: an auto-appending grid would
                                // move the viewer's D-pad position while they browse, so the focusable
                                // "load more" tile is the explicit next step. Mobile keeps its own
                                // manual "Load more" button in the same spirit.
                                if (state.hasMore) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 24.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (state.isLoadingMore) {
                                                LoadingIndicator(message = stringResource(R.string.library_loading_more_movies))
                                            } else {
                                                TvSecondaryButton(
                                                    onClick = onLoadMore,
                                                    modifier = Modifier.height(44.dp)
                                                ) {
                                                    Text(text = stringResource(R.string.library_load_more_movies))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                // One docked surface, sliding out of the right edge of the screen and taking its own
                // width off the list, so no filter control is ever drawn over the cards it filters.
                visible = dockedSlot != FilterPanelSlot.NONE,
                enter = slideInHorizontally { fullWidth -> fullWidth } + fadeIn(),
                exit = slideOutHorizontally { fullWidth -> fullWidth } + fadeOut(),
                modifier = Modifier.fillMaxHeight()
            ) {
                val picker = filterPicker
                if (picker != null) {
                    FilterPickerPanel(
                        picker = picker,
                        state = state,
                        onDismiss = closeFilterPicker,
                        onSelectGenre = onSelectGenre,
                        onSelectStudio = onSelectStudio,
                        onSelectPerformer = onSelectPerformer
                    )
                } else {
                    AllItemsSideFilterPanel(
                        state = state,
                        firstFocusRequester = filterPanelFirstFocusRequester,
                        pickerFocusRequesters = pickerFocusRequesters,
                        focusFirstControl = focusFilterPanel,
                        onFocusFirstServed = { focusFilterPanel = false },
                        pickerToFocus = pickerAwaitingFocus,
                        onPickerFocusServed = { pickerAwaitingFocus = null },
                        onExitDirection = { direction ->
                            controlsEdge(direction)?.let { edge ->
                                handCursorOver(filterControlsExit(edge, hasGridItems))
                            } ?: true
                        },
                        onToggleFavorites = onToggleFavorites,
                        onToggleUnwatched = onToggleUnwatched,
                        onSelectQuality = onSelectQuality,
                        onDurationFilterChange = onDurationFilterChange,
                        onOpenPicker = { catalogFilter ->
                            when (catalogFilter) {
                                CatalogFilter.GENRE -> onLoadGenres()
                                CatalogFilter.STUDIO -> onLoadStudios()
                                CatalogFilter.PERFORMER -> onLoadPerformers()
                            }
                            filterPicker = catalogFilter
                        }
                    )
                }
            }
        }
    }
}

/**
 * The option list of one catalog filter, docked beside the grid instead of floating over it.
 *
 * Only the placement changed: the labels, the option values and the immediate-apply behaviour of the
 * window it replaces are untouched.
 */
@Composable
private fun FilterPickerPanel(
    picker: CatalogFilter,
    state: AllItemsTabState,
    onDismiss: () -> Unit,
    onSelectGenre: (TvCategory?) -> Unit,
    onSelectStudio: (TvStudio?) -> Unit,
    onSelectPerformer: (TvPerson?) -> Unit
) {
    val options = when (picker) {
        CatalogFilter.GENRE -> state.genres.map { FilterChoice(it.id, it.name) }
        CatalogFilter.STUDIO -> state.studios.map { FilterChoice(it.id, it.name) }
        CatalogFilter.PERFORMER -> state.performers.map { FilterChoice(it.id, it.name) }
    }
    val selectedId = when (picker) {
        CatalogFilter.GENRE -> state.selectedGenre?.id
        CatalogFilter.STUDIO -> state.selectedStudio?.id
        CatalogFilter.PERFORMER -> state.selectedPerformer?.id
    }
    val isLoading = when (picker) {
        CatalogFilter.GENRE -> state.isLoadingGenres
        CatalogFilter.STUDIO -> state.isLoadingStudios
        CatalogFilter.PERFORMER -> state.isLoadingPerformers
    }
    CatalogFilterPanel(
        title = stringResource(
            when (picker) {
                CatalogFilter.GENRE -> R.string.library_choose_genre
                CatalogFilter.STUDIO -> R.string.library_choose_studio
                CatalogFilter.PERFORMER -> R.string.library_choose_performer
            }
        ),
        options = options,
        selectedId = selectedId,
        isLoading = isLoading,
        onDismiss = onDismiss,
        onSelect = { id ->
            when (picker) {
                CatalogFilter.GENRE -> onSelectGenre(state.genres.firstOrNull { it.id == id })
                CatalogFilter.STUDIO -> onSelectStudio(state.studios.firstOrNull { it.id == id })
                CatalogFilter.PERFORMER -> onSelectPerformer(state.performers.firstOrNull { it.id == id })
            }
            onDismiss()
        },
        modifier = Modifier.fillMaxHeight()
    )
}
