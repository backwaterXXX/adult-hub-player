package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.StudioRepository
import com.adulthub.tv.ui.components.userFacingMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns paging, sorting, and taxonomy filter loading for the All Items tab.
 */
internal class AllItemsTabController(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<LibraryUiState>,
    private val navEvents: MutableSharedFlow<LibraryNavEvent>,
    private val libraryRepository: LibraryRepository,
    private val personRepository: PersonRepository,
    private val studioRepository: StudioRepository,
    private val context: Application
) {
    private var allItemsLoadJob: Job? = null
    private var allItemsGeneration = 0L

    // The taxonomy lists belong to the catalogue as a whole, not to one walk through it: they are only
    // invalid once the state itself is thrown away, so paging or refreshing the items must not drop a
    // list that is on its way, while signing out must not leave the previous account's options behind.
    private var taxonomyGeneration = 0L
    private var allItemsRequestInFlight = false

    fun loadGenresForFilter() {
        if (uiState.value.allState.areGenresLoaded || uiState.value.allState.isLoadingGenres) return
        // The lists feed the Random tab's filter panel too, so an answer that started before the
        // state was thrown away (signing out) may not populate the one that replaced it.
        val generation = taxonomyGeneration
        scope.launch {
            uiState.update {
                it.copy(
                    allState = it.allState.copy(isLoadingGenres = true),
                    randomState = it.randomState.copy(isLoadingGenres = true)
                )
            }
            val result = libraryRepository.getGenres()
            if (generation != taxonomyGeneration) {
                // A new session owns the state by now: drop the payload and clear the spinner.
                uiState.update { state ->
                    state.copy(
                        allState = state.allState.copy(isLoadingGenres = false),
                        randomState = state.randomState.copy(isLoadingGenres = false)
                    )
                }
                return@launch
            }
            uiState.update { state ->
                val genres = result.getOrDefault(emptyList()).sortedBy { it.name.lowercase() }
                state.copy(
                    allState = state.allState.copy(
                        genres = genres,
                        areGenresLoaded = result.isSuccess,
                        isLoadingGenres = false
                    ),
                    randomState = state.randomState.copy(
                        genres = genres,
                        areGenresLoaded = result.isSuccess,
                        isLoadingGenres = false
                    )
                )
            }
        }
    }

    fun loadStudiosForFilter() {
        if (uiState.value.allState.areStudiosLoaded || uiState.value.allState.isLoadingStudios) return
        val generation = taxonomyGeneration
        scope.launch {
            uiState.update {
                it.copy(
                    allState = it.allState.copy(isLoadingStudios = true),
                    randomState = it.randomState.copy(isLoadingStudios = true)
                )
            }
            // The filter panel only needs the names; counting every studio would
            // add one request per studio to a list of several hundred entries.
            val result = studioRepository.getStudios(limit = 500)
            if (generation != taxonomyGeneration) {
                uiState.update { state ->
                    state.copy(
                        allState = state.allState.copy(isLoadingStudios = false),
                        randomState = state.randomState.copy(isLoadingStudios = false)
                    )
                }
                return@launch
            }
            uiState.update { state ->
                val studios = result.getOrDefault(emptyList()).sortedBy { it.name.lowercase() }
                state.copy(
                    allState = state.allState.copy(
                        studios = studios,
                        areStudiosLoaded = result.isSuccess,
                        isLoadingStudios = false
                    ),
                    randomState = state.randomState.copy(
                        studios = studios,
                        areStudiosLoaded = result.isSuccess,
                        isLoadingStudios = false
                    )
                )
            }
        }
    }

    fun loadPerformersForFilter() {
        if (uiState.value.allState.arePerformersLoaded || uiState.value.allState.isLoadingPerformers) return
        val generation = taxonomyGeneration
        scope.launch {
            uiState.update {
                it.copy(
                    allState = it.allState.copy(isLoadingPerformers = true),
                    randomState = it.randomState.copy(isLoadingPerformers = true)
                )
            }
            val result = personRepository.getPersons(limit = 100)
            if (generation != taxonomyGeneration) {
                uiState.update { state ->
                    state.copy(
                        allState = state.allState.copy(isLoadingPerformers = false),
                        randomState = state.randomState.copy(isLoadingPerformers = false)
                    )
                }
                return@launch
            }
            uiState.update { state ->
                val performers = result.getOrDefault(emptyList()).sortedBy { it.name.lowercase() }
                state.copy(
                    allState = state.allState.copy(
                        performers = performers,
                        arePerformersLoaded = result.isSuccess,
                        isLoadingPerformers = false
                    ),
                    randomState = state.randomState.copy(
                        performers = performers,
                        arePerformersLoaded = result.isSuccess,
                        isLoadingPerformers = false
                    )
                )
            }
        }
    }

    fun loadAllItems(reset: Boolean = false, autoFetchEmptyAttempts: Int = 0) {
        if (reset) {
            allItemsGeneration += 1
            allItemsLoadJob?.cancel()
            allItemsRequestInFlight = false
        } else if (allItemsRequestInFlight) {
            return
        }

        val generation = allItemsGeneration
        val currentState = uiState.value.allState
        // The offset follows the records the server returned, not the ones that
        // survived the filters: a page the "unwatched" filter emptied still has to
        // move the window forward.
        val startIndex = if (reset) 0 else currentState.nextStartIndex
        if (!reset && (!currentState.hasMore || currentState.isLoadingMore)) return
        allItemsRequestInFlight = true
        allItemsLoadJob = scope.launch {
            uiState.update { state ->
                state.copy(
                    allState = if (reset) {
                        state.allState.copy(isLoading = true, errorMessage = null, items = emptyList(), rawItems = emptyList())
                    } else {
                        state.allState.copy(isLoadingMore = true)
                    }
                )
            }

            val filters = buildSet {
                if (currentState.hiddenOnly) add(ItemFilter.IS_HIDDEN)
                if (currentState.favoritesOnly) add(ItemFilter.IS_FAVORITE)
                if (currentState.unwatchedOnly) add(ItemFilter.IS_UNPLAYED)
            }
            // Send the whole range to the backend so "under 15 minutes" is not
            // filtered down to whatever the first page happened to contain.
            val (minDuration, maxDuration) = currentState.durationFilter.serverWindow()
            val result = libraryRepository.getItems(
                startIndex = startIndex,
                limit = currentState.pageSize,
                sortBy = currentState.sortBy,
                sortOrder = currentState.sortOrder,
                filters = filters,
                genreIds = listOfNotNull(currentState.selectedGenre?.id?.toUuidOrNull()),
                studioIds = listOfNotNull(currentState.selectedStudio?.id?.toUuidOrNull()),
                personIds = listOfNotNull(currentState.selectedPerformer?.id?.toUuidOrNull()),
                category = currentState.selectedGenre?.name,
                studio = currentState.selectedStudio?.name,
                performerId = currentState.selectedPerformer?.id,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = currentState.quality.queryValue
            )

            if (generation != allItemsGeneration) return@launch
            allItemsRequestInFlight = false

            var shouldAutoFetch = false
            uiState.update { state ->
                result.fold(
                    onSuccess = { page ->
                        val rawCombined = if (reset) page.items else state.allState.rawItems + page.items
                        val filtered = applyAllItemsFilters(
                            rawCombined,
                            state.allState.durationFilter,
                            if (state.allState.hiddenOnly) emptySet() else state.allState.excludedTags,
                            state.allState.unwatchedOnly
                        )
                        val nextStartIndex = page.nextStartIndex
                        val hasMore = nextStartIndex < page.totalRecordCount
                        if (filtered.isEmpty() && hasMore && autoFetchEmptyAttempts < 3) {
                            shouldAutoFetch = true
                        }
                        state.copy(
                            allState = state.allState.copy(
                                rawItems = rawCombined,
                                items = filtered,
                                totalCount = page.totalRecordCount,
                                startIndex = startIndex,
                                nextStartIndex = nextStartIndex,
                                isLoading = false,
                                isLoadingMore = false,
                                hasMore = hasMore
                            )
                        )
                    },
                    onFailure = { error ->
                        state.copy(
                            allState = state.allState.copy(
                                isLoading = false,
                                isLoadingMore = false,
                                errorMessage = error.userFacingMessage(context, R.string.library_error_movies)
                            )
                        )
                    }
                )
            }
            if (shouldAutoFetch) {
                loadAllItems(reset = false, autoFetchEmptyAttempts = autoFetchEmptyAttempts + 1)
            }
        }
    }

    fun cancel() {
        allItemsGeneration += 1
        taxonomyGeneration += 1
        allItemsLoadJob?.cancel()
        allItemsLoadJob = null
        allItemsRequestInFlight = false
    }

    /**
     * Refreshes only the already loaded range of the current view, keeping the
     * visible items on screen until the answer arrives so focus and scroll survive.
     */
    fun refreshLoaded() {
        val snapshot = uiState.value.allState
        if (snapshot.items.isEmpty() || snapshot.isLoading) return
        allItemsGeneration += 1
        allItemsLoadJob?.cancel()
        allItemsRequestInFlight = false
        val generation = allItemsGeneration
        // The number of server records already consumed. The old single request capped its limit at
        // 100, so refreshing a longer list silently truncated it; paging refills every loaded record
        // without pulling the whole catalogue. nextStartIndex is the offset the loader advanced to.
        val loadedRecords = maxOf(snapshot.nextStartIndex, snapshot.rawItems.size)
        val filters = allItemsFilterSet(snapshot)
        val (minDuration, maxDuration) = snapshot.durationFilter.serverWindow()
        allItemsRequestInFlight = true
        allItemsLoadJob = scope.launch {
            val refreshedRaw = ArrayList<TvItem>(loadedRecords)
            var offset = 0
            var total = snapshot.totalCount
            while (offset < loadedRecords) {
                val pageLimit = minOf(loadedRecords - offset, MAX_REFRESH_PAGE)
                val result = libraryRepository.getItems(
                    startIndex = offset,
                    limit = pageLimit,
                    sortBy = snapshot.sortBy,
                    sortOrder = snapshot.sortOrder,
                    filters = filters,
                    genreIds = listOfNotNull(snapshot.selectedGenre?.id?.toUuidOrNull()),
                    studioIds = listOfNotNull(snapshot.selectedStudio?.id?.toUuidOrNull()),
                    personIds = listOfNotNull(snapshot.selectedPerformer?.id?.toUuidOrNull()),
                    category = snapshot.selectedGenre?.name,
                    studio = snapshot.selectedStudio?.name,
                    performerId = snapshot.selectedPerformer?.id,
                    minDuration = minDuration,
                    maxDuration = maxDuration,
                    quality = snapshot.quality.queryValue
                )
                if (generation != allItemsGeneration) {
                    allItemsRequestInFlight = false
                    return@launch
                }
                // Any failure leaves the already-shown list untouched rather than truncating it.
                val page = result.getOrElse {
                    allItemsRequestInFlight = false
                    return@launch
                }
                refreshedRaw += page.items
                total = page.totalRecordCount
                val consumed = page.fetchedItemCount
                offset += consumed
                if (consumed == 0 || consumed < pageLimit) break
            }
            applyRefreshedPage(refreshedRaw, total, offset, snapshot)
            allItemsRequestInFlight = false
        }
    }

    private fun applyRefreshedPage(refreshedRaw: List<TvItem>, total: Int, nextStart: Int, snapshot: AllItemsTabState) {
        uiState.update { state ->
            if (!state.allState.matchesRefreshSnapshot(snapshot)) {
                state
            } else {
                val filtered = applyAllItemsFilters(
                    refreshedRaw,
                    state.allState.durationFilter,
                    if (state.allState.hiddenOnly) emptySet() else state.allState.excludedTags,
                    state.allState.unwatchedOnly
                )
                state.copy(
                    allState = state.allState.copy(
                        rawItems = refreshedRaw,
                        items = filtered,
                        totalCount = total,
                        startIndex = 0,
                        nextStartIndex = nextStart,
                        hasMore = nextStart < total,
                        isLoading = false,
                        isLoadingMore = false,
                        errorMessage = null
                    )
                )
            }
        }
    }

    fun setDurationFilter(filter: DurationFilter) {
        if (uiState.value.allState.durationFilter == filter) return
        // Duration bounds are applied by the backend, so the page has to be
        // refetched instead of narrowing whatever page happens to be loaded.
        uiState.update { state -> state.copy(allState = state.allState.copy(durationFilter = filter)) }
        loadAllItems(reset = true)
    }

    fun setQualityFilter(tier: QualityTier) {
        if (uiState.value.allState.quality == tier) return
        // The tier is decided and applied by the backend, so the page has to be
        // refetched instead of narrowing whatever page happens to be loaded.
        uiState.update { state -> state.copy(allState = state.allState.copy(quality = tier)) }
        loadAllItems(reset = true)
    }

    fun setSort(sortBy: String, sortOrder: SortOrder) {
        uiState.update { state ->
            state.copy(allState = state.allState.copy(sortBy = sortBy, sortOrder = sortOrder))
        }
        loadAllItems(reset = true)
    }

    fun toggleFavoritesOnly() {
        uiState.update { state ->
            state.copy(allState = state.allState.copy(favoritesOnly = !state.allState.favoritesOnly))
        }
        loadAllItems(reset = true)
    }

    fun toggleUnwatchedOnly() {
        uiState.update { state ->
            state.copy(allState = state.allState.copy(unwatchedOnly = !state.allState.unwatchedOnly))
        }
        loadAllItems(reset = true)
    }

    fun selectGenre(genre: TvCategory?) {
        uiState.update { state -> state.copy(allState = state.allState.copy(selectedGenre = genre)) }
        loadAllItems(reset = true)
    }

    fun selectCatalogStudio(studio: TvStudio?) {
        uiState.update { state -> state.copy(allState = state.allState.copy(selectedStudio = studio)) }
        loadAllItems(reset = true)
    }

    fun selectPerformer(performer: TvPerson?) {
        uiState.update { state -> state.copy(allState = state.allState.copy(selectedPerformer = performer)) }
        loadAllItems(reset = true)
    }

    fun toggleHiddenOnly() {
        uiState.update { state ->
            state.copy(allState = state.allState.copy(hiddenOnly = !state.allState.hiddenOnly))
        }
        loadAllItems(reset = true)
    }

    /**
     * `Surprise me` draws with the filters the viewer is looking at. Once the Random tab is open those
     * are the random sample's own filters: the tabs filter the same catalogue separately, so drawing
     * with the All tab's filters could play a film the visible sample excludes.
     */
    fun onSurpriseMeClicked() {
        scope.launch {
            val state = uiState.value
            val filters = if (state.selectedTab == LibraryTab.RANDOM) state.randomState else state.allState
            if (filters.hiddenOnly) return@launch
            val generation = allItemsGeneration
            val (minDuration, maxDuration) = filters.durationFilter.serverWindow()
            val item = libraryRepository.getRandomItemFiltered(
                genres = listOfNotNull(filters.selectedGenre?.name),
                studios = listOfNotNull(filters.selectedStudio?.name),
                performerId = filters.selectedPerformer?.id,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = filters.quality.queryValue,
                excludedTags = filters.excludedTags,
                filters = buildSet {
                    if (filters.favoritesOnly) add(ItemFilter.IS_FAVORITE)
                    if (filters.unwatchedOnly) add(ItemFilter.IS_UNPLAYED)
                }
            ).getOrElse {
                applyAllItemsFilters(filters.items, filters.durationFilter, filters.excludedTags, filters.unwatchedOnly)
                    .filter { filters.quality.queryValue == null || it.quality == filters.quality.queryValue }
                    .randomOrNull()
            }
            if (generation == allItemsGeneration) {
                item?.let { navEvents.emit(LibraryNavEvent.NavigateToItemDetail(it.id)) }
            }
        }
    }
}

/** Largest `limit` a single refresh request sends; longer loaded windows are refilled page by page. */
private const val MAX_REFRESH_PAGE = 100

private fun allItemsFilterSet(state: AllItemsTabState): Set<ItemFilter> = buildSet {
    if (state.hiddenOnly) add(ItemFilter.IS_HIDDEN)
    if (state.favoritesOnly) add(ItemFilter.IS_FAVORITE)
    if (state.unwatchedOnly) add(ItemFilter.IS_UNPLAYED)
}

private fun AllItemsTabState.matchesRefreshSnapshot(snapshot: AllItemsTabState): Boolean {
    val sameSelection = sortBy == snapshot.sortBy && sortOrder == snapshot.sortOrder &&
        selectedGenre == snapshot.selectedGenre && selectedStudio == snapshot.selectedStudio
    val sameNarrowing = selectedPerformer == snapshot.selectedPerformer &&
        quality == snapshot.quality && durationFilter == snapshot.durationFilter
    return sameSelection && sameNarrowing
}
