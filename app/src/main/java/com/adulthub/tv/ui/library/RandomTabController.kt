package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.TvItemsPage
import com.adulthub.tv.ui.components.userFacingMessage
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How many movies one random sample returns. */
internal const val RANDOM_PAGE_SIZE = 40

/** Empty samples in a row before this batch stops requesting; a later batch may continue the walk. */
internal const val RANDOM_MAX_EMPTY_SAMPLES = 3

/** Upper bound on sequential refill requests for a single page draw. */
internal const val RANDOM_MAX_FETCH_ATTEMPTS = 8

/**
 * Owns the Random tab: every session uses the server's seeded random ordering
 * (`sort=random`) and advances sequentially with that same seed across pages so
 * items do not duplicate or shrink the grid. An explicit shuffle starts a new
 * session with a fresh seed and `refresh=true`.
 *
 * Filters behave like the All tab (duration bounds and the favorite/unplayed
 * flags travel to the server, the rest is applied locally), and any duplicates
 * or filtered-out entries are topped up within a bounded refill loop.
 */
internal class RandomTabController(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<LibraryUiState>,
    private val libraryRepository: LibraryRepository,
    private val context: Application,
    private val seedFactory: () -> String = { UUID.randomUUID().toString() }
) {

    private var loadJob: Job? = null
    private var generation = 0L
    private var requestInFlight = false
    private var currentSeed: String? = null

    fun loadRandom(reset: Boolean, refresh: Boolean = false, keepSeed: Boolean = false) {
        val state = uiState.value.randomState
        val busy = requestInFlight || state.isLoading || state.isLoadingMore
        if (!reset && (busy || !state.hasMore)) return
        val previousSeed = currentSeed
        if (reset) {
            generation += 1
            loadJob?.cancel()
            requestInFlight = false
            currentSeed = null
        }
        val currentGeneration = generation
        val requestedSeed = when {
            // Re-selecting the tab or a catalog edit must not be a new draw: the same seed keeps the
            // promised order, so the grid returns to the same position instead of reshuffling.
            reset && keepSeed && previousSeed != null -> previousSeed

            reset -> nextSeed(previousSeed)

            else -> currentSeed ?: nextSeed(null)
        }
        val startOffset = if (reset) 0 else state.nextStartIndex
        val requestRefresh = reset && refresh
        // The seed of a walk is known before its first page answers, so a catalogue edit that arrives
        // while that page is still in flight re-uses it instead of drawing a different ordering.
        if (reset) currentSeed = requestedSeed
        requestInFlight = true
        loadJob = scope.launch {
            try {
                executeLoad(
                    currentGeneration = currentGeneration,
                    reset = reset,
                    startOffset = startOffset,
                    requestedSeed = requestedSeed,
                    requestRefresh = requestRefresh
                )
            } finally {
                if (currentGeneration == generation) {
                    requestInFlight = false
                }
            }
        }
    }

    fun cancel() {
        generation += 1
        loadJob?.cancel()
        loadJob = null
        requestInFlight = false
        currentSeed = null
    }

    fun shuffle() = loadRandom(reset = true, refresh = true)

    private suspend fun executeLoad(
        currentGeneration: Long,
        reset: Boolean,
        startOffset: Int,
        requestedSeed: String,
        requestRefresh: Boolean
    ) {
        markLoading(reset)
        val snapshot = uiState.value.randomState
        val baseRaw = if (reset) emptyList() else snapshot.rawItems
        val outcome = fetchBatch(
            state = snapshot,
            baseRaw = baseRaw,
            startOffset = startOffset,
            requestedSeed = requestedSeed,
            requestRefresh = requestRefresh,
            isReset = reset,
            currentGeneration = currentGeneration
        )
        if (currentGeneration != generation || outcome == null) return
        applyBatchOutcome(reset, startOffset, outcome)
    }

    private suspend fun fetchBatch(
        state: AllItemsTabState,
        baseRaw: List<TvItem>,
        startOffset: Int,
        requestedSeed: String,
        requestRefresh: Boolean,
        isReset: Boolean,
        currentGeneration: Long
    ): RandomBatchOutcome? {
        val knownIds = baseRaw.mapTo(mutableSetOf()) { it.id }
        val accumulatedRaw = baseRaw.toMutableList()
        var currentVisibleCount = applyAllItemsFilters(
            baseRaw,
            state.durationFilter,
            state.excludedTags,
            state.unwatchedOnly
        ).size
        val targetVisible = if (isReset) RANDOM_PAGE_SIZE else currentVisibleCount + RANDOM_PAGE_SIZE
        val cursor = BatchCursor(
            offset = startOffset,
            seed = requestedSeed,
            totalCount = if (isReset) 0 else state.totalCount,
            emptyFetches = 0
        )
        var requestError: Throwable? = null
        while (canFetchMore(currentVisibleCount, targetVisible, cursor)) {
            val isFirst = cursor.attempts == 0
            cursor.attempts += 1
            val pageResult = requestRandomPage(
                state = state,
                offset = cursor.offset,
                limit = RANDOM_PAGE_SIZE,
                seed = cursor.seed,
                refresh = isFirst && requestRefresh
            )
            if (currentGeneration != generation) return null
            val page = pageResult.getOrElse { error ->
                if (error is CancellationException) throw error
                requestError = error
                break
            }
            val addedVisible = advanceCursor(cursor, page, knownIds, accumulatedRaw, state, isFirst, isReset)
            currentVisibleCount += addedVisible
        }
        // A refill that fails half way leaves a short page: the items already fetched stay visible,
        // the error is reported and the walk stays open so the next attempt continues where it stopped.
        val failure = requestError
        return if (failure != null && accumulatedRaw.isEmpty()) {
            RandomBatchOutcome.Failed(failure)
        } else {
            RandomBatchOutcome.Loaded(
                rawItems = accumulatedRaw,
                totalCount = cursor.totalCount,
                nextOffset = cursor.offset,
                hasMore = cursor.hasMore,
                seed = cursor.seed,
                partialError = failure
            )
        }
    }

    private fun canFetchMore(currentVisible: Int, targetVisible: Int, cursor: BatchCursor): Boolean = currentVisible < targetVisible &&
        cursor.hasMore &&
        cursor.emptyFetches < RANDOM_MAX_EMPTY_SAMPLES &&
        cursor.attempts < RANDOM_MAX_FETCH_ATTEMPTS

    private fun advanceCursor(
        cursor: BatchCursor,
        page: TvItemsPage,
        knownIds: MutableSet<String>,
        accumulatedRaw: MutableList<TvItem>,
        state: AllItemsTabState,
        isFirst: Boolean,
        isReset: Boolean
    ): Int {
        if (isFirst && isReset) {
            cursor.seed = page.seed?.takeIf { it.isNotBlank() } ?: cursor.seed
        }
        if (page.totalRecordCount > 0 || (isFirst && isReset)) {
            cursor.totalCount = page.totalRecordCount
        }
        val newUnique = page.items.filter { knownIds.add(it.id) }
        accumulatedRaw.addAll(newUnique)
        val addedVisible = applyAllItemsFilters(
            newUnique,
            state.durationFilter,
            state.excludedTags,
            state.unwatchedOnly
        ).size
        cursor.emptyFetches = if (addedVisible == 0) cursor.emptyFetches + 1 else 0
        val nextOffset = maxOf(cursor.offset + page.fetchedItemCount, page.nextStartIndex)
        cursor.hasMore = resolveHasMore(page, nextOffset, cursor.offset, cursor.totalCount)
        cursor.offset = nextOffset
        return addedVisible
    }

    /**
     * Whether the server walk itself continues. Locally filtered-away samples are not part of this
     * verdict: they stop the current batch from requesting more, but as long as records remain the
     * next "Load more" resumes the same seeded walk at the advanced offset.
     */
    private fun resolveHasMore(
        page: TvItemsPage,
        nextOffset: Int,
        previousOffset: Int,
        totalCount: Int
    ): Boolean = when {
        page.fetchedItemCount <= 0 -> false
        nextOffset <= previousOffset -> false
        page.hasMore != null -> page.hasMore
        totalCount > 0 -> nextOffset < totalCount
        else -> false
    }

    private suspend fun requestRandomPage(
        state: AllItemsTabState,
        offset: Int,
        limit: Int,
        seed: String,
        refresh: Boolean
    ): Result<TvItemsPage> = libraryRepository.getRandomItemsPage(
        startIndex = offset,
        limit = limit,
        filters = filtersOf(state),
        category = state.selectedGenre?.name,
        studio = state.selectedStudio?.name,
        performerId = state.selectedPerformer?.id,
        minDuration = state.durationFilter.minDurationSeconds,
        maxDuration = state.durationFilter.maxDurationSeconds,
        quality = state.quality.queryValue,
        seed = seed,
        refresh = refresh
    )

    private fun nextSeed(previousSeed: String?): String {
        var candidate = seedFactory()
        if (candidate.isBlank()) candidate = UUID.randomUUID().toString()
        if (candidate == previousSeed) {
            val retry = seedFactory()
            if (retry.isNotBlank()) candidate = retry
        }
        return candidate
    }

    private fun filtersOf(state: AllItemsTabState): Set<ItemFilter> = buildSet {
        if (state.favoritesOnly) add(ItemFilter.IS_FAVORITE)
        if (state.unwatchedOnly) add(ItemFilter.IS_UNPLAYED)
    }

    private fun markLoading(reset: Boolean) {
        uiState.update { current ->
            val randomState = current.randomState
            current.copy(randomState = if (reset) randomState.startingOver() else randomState.appending())
        }
    }

    private fun applyBatchOutcome(reset: Boolean, startOffset: Int, outcome: RandomBatchOutcome) {
        when (outcome) {
            is RandomBatchOutcome.Failed -> {
                val message = outcome.error.userFacingMessage(context, R.string.library_error_movies)
                uiState.update { current ->
                    current.copy(
                        randomState = current.randomState.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = message
                        )
                    )
                }
            }

            is RandomBatchOutcome.Loaded -> {
                currentSeed = outcome.seed
                uiState.update { current ->
                    val state = current.randomState
                    val filtered = applyAllItemsFilters(
                        outcome.rawItems,
                        state.durationFilter,
                        state.excludedTags,
                        state.unwatchedOnly
                    )
                    val total = if (reset || outcome.totalCount > 0) outcome.totalCount else state.totalCount
                    current.copy(
                        randomState = state.copy(
                            rawItems = outcome.rawItems,
                            items = filtered,
                            totalCount = total,
                            startIndex = startOffset,
                            nextStartIndex = outcome.nextOffset,
                            isLoading = false,
                            isLoadingMore = false,
                            hasMore = outcome.hasMore,
                            errorMessage = outcome.partialError?.userFacingMessage(context, R.string.library_error_movies)
                        )
                    )
                }
            }
        }
    }

    private fun AllItemsTabState.startingOver(): AllItemsTabState = copy(
        rawItems = emptyList(),
        items = emptyList(),
        isLoading = true,
        isLoadingMore = false,
        errorMessage = null,
        hasMore = true,
        totalCount = 0,
        startIndex = 0,
        nextStartIndex = 0
    )

    private fun AllItemsTabState.appending(): AllItemsTabState = copy(isLoadingMore = true, errorMessage = null)

    // --- Filters: a new sample, because the previous order is no longer valid. ---

    fun setDurationFilter(filter: DurationFilter) {
        if (uiState.value.randomState.durationFilter == filter) return
        update { it.copy(durationFilter = filter) }
        loadRandom(reset = true)
    }

    fun setQuality(tier: QualityTier) {
        if (uiState.value.randomState.quality == tier) return
        update { it.copy(quality = tier) }
        loadRandom(reset = true)
    }

    fun toggleFavoritesOnly() {
        update { it.copy(favoritesOnly = !it.favoritesOnly) }
        loadRandom(reset = true)
    }

    fun toggleUnwatchedOnly() {
        update { it.copy(unwatchedOnly = !it.unwatchedOnly) }
        loadRandom(reset = true)
    }

    fun selectGenre(genre: TvCategory?) {
        // Confirming the option that is already active is not a filter change: the promised walk and
        // its position stay, instead of the grid being cleared for a fresh draw of the same set.
        if (uiState.value.randomState.selectedGenre?.id == genre?.id) return
        update { it.copy(selectedGenre = genre) }
        loadRandom(reset = true)
    }

    fun selectStudio(studio: TvStudio?) {
        if (uiState.value.randomState.selectedStudio?.id == studio?.id) return
        update { it.copy(selectedStudio = studio) }
        loadRandom(reset = true)
    }

    fun selectPerformer(performer: TvPerson?) {
        if (uiState.value.randomState.selectedPerformer?.id == performer?.id) return
        update { it.copy(selectedPerformer = performer) }
        loadRandom(reset = true)
    }

    private fun update(transform: (AllItemsTabState) -> AllItemsTabState) {
        uiState.update { state -> state.copy(randomState = transform(state.randomState)) }
    }
}

private class BatchCursor(
    var offset: Int,
    var seed: String,
    var totalCount: Int,
    var emptyFetches: Int,
    var hasMore: Boolean = true,
    var attempts: Int = 0
)

private sealed interface RandomBatchOutcome {
    data class Loaded(
        val rawItems: List<TvItem>,
        val totalCount: Int,
        val nextOffset: Int,
        val hasMore: Boolean,
        val seed: String,
        val partialError: Throwable?
    ) : RandomBatchOutcome

    data class Failed(val error: Throwable) : RandomBatchOutcome
}
