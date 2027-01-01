package com.adulthub.tv.ui.home

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.toTvItem
import com.adulthub.tv.data.api.withArtworkRefresh
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.local.WatchHistoryStore
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.diagnostics.AppLog as Log
import com.adulthub.tv.ui.components.userFacingMessage
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import retrofit2.HttpException

@Immutable
data class SectionState<T>(
    val items: List<T> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null
) {
    val isEmpty: Boolean get() = !isLoading && errorMessage == null && items.isEmpty()
}

@Immutable
data class HomeCategoryRow(
    val categoryId: String,
    val categoryName: String,
    val items: List<TvItem>
)

@Immutable
data class HomeUiState(
    val libraryName: String = "",
    val catalogRevision: Long = 0L,
    val watchHistorySection: SectionState<TvItem> = SectionState(isLoading = true),
    val latestSection: SectionState<TvItem> = SectionState(isLoading = true),
    val randomSection: SectionState<TvItem> = SectionState(isLoading = true),
    val randomUnwatchedOnly: Boolean = false,
    val performersSection: SectionState<TvPerson> = SectionState(isLoading = true),
    val discoverRows: List<HomeCategoryRow> = emptyList(),
    val categoryRows: List<HomeCategoryRow> = emptyList(),
    val categoryRowsLoading: Boolean = true,
    val categoryRowsErrorMessage: String? = null,
    val excludedTags: Set<String> = emptySet()
)

sealed interface HomeNavEvent {
    data class NavigateToItemDetail(val itemId: String) : HomeNavEvent
    data class NavigateToPlayer(val itemId: String) : HomeNavEvent
    data class NavigateToPersonDetail(val personId: String, val personName: String) : HomeNavEvent
    data class NavigateToLibraryCategory(val categoryId: String) : HomeNavEvent
    data object NavigateToLibrary : HomeNavEvent
    data object NavigateToSearch : HomeNavEvent
    data object NavigateToSettings : HomeNavEvent
}

class HomeViewModel(
    private val libraryRepository: LibraryRepository,
    private val personRepository: PersonRepository,
    private val settingsDataStore: SettingsDataStore,
    private val clientManager: AdultHubClientManager,
    private val telegramProgressStore: TelegramProgressStore? = null,
    private val watchHistoryStore: WatchHistoryStore? = null,
    private val authRepository: AuthRepository? = null,
    private val context: Application
) : ViewModel() {

    companion object {
        private const val TAG = "HomeViewModel"
    }

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _navEvents = MutableSharedFlow<HomeNavEvent>()
    val navEvents: SharedFlow<HomeNavEvent> = _navEvents.asSharedFlow()
    private var libraryNameJob: kotlinx.coroutines.Job? = null
    private var watchHistoryJob: kotlinx.coroutines.Job? = null
    private var latestJob: kotlinx.coroutines.Job? = null
    private var randomJob: kotlinx.coroutines.Job? = null
    private var performersJob: kotlinx.coroutines.Job? = null
    private var discoverJob: kotlinx.coroutines.Job? = null
    private var categoryRowsJob: kotlinx.coroutines.Job? = null
    private var surpriseMeInFlight = false

    @Volatile
    private var loadEpoch: Long = 0L

    @Volatile
    private var watchHistoryEpoch: Long = 0L

    @Volatile
    private var latestEpoch: Long = 0L

    @Volatile
    private var randomEpoch: Long = 0L

    @Volatile
    private var discoverEpoch: Long = 0L
    private var activeAccountKey: Pair<String, String>? = null
    private var sawUnauthenticated: Boolean = false
    private var discoverSeed: String? = null

    /**
     * Seed of the Home random row for this session. The same seed is a promise about the ordering,
     * so re-entering Home or coming back from a film shows the same picks; a conscious refresh
     * replaces it with a fresh, independent draw.
     */
    private var randomSeed: String? = null

    init {
        viewModelScope.launch {
            settingsDataStore.excludedTags.distinctUntilChanged().collect { excluded ->
                _uiState.update { state ->
                    state.copy(
                        excludedTags = excluded,
                        watchHistorySection = state.watchHistorySection.copy(items = filterExcluded(state.watchHistorySection.items, excluded)),
                        latestSection = state.latestSection.copy(items = filterExcluded(state.latestSection.items, excluded)),
                        randomSection = state.randomSection.copy(items = filterExcluded(state.randomSection.items, excluded)),
                        discoverRows = state.discoverRows.mapNotNull { row ->
                            val items = filterExcluded(row.items, excluded)
                            if (items.isEmpty()) null else row.copy(items = items)
                        },
                        categoryRows = state.categoryRows.mapNotNull { row ->
                            val items = filterExcluded(row.items, excluded)
                            if (items.isEmpty()) null else row.copy(items = items)
                        }
                    )
                }
            }
        }
        viewModelScope.launch {
            settingsDataStore.selectedHomeCategoryIds
                .distinctUntilChanged()
                .collectLatest { selectedIds ->
                    requestCategoryRows(selectedIds)
                }
        }
        viewModelScope.launch {
            settingsDataStore.selectedLibraryId
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    loadEpoch++
                    _uiState.update {
                        it.copy(
                            watchHistorySection = SectionState(isLoading = true),
                            latestSection = SectionState(isLoading = true),
                            randomSection = SectionState(isLoading = true),
                            discoverRows = emptyList()
                        )
                    }
                    loadAll()
                    requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull())
                }
        }
        authRepository?.let { repo ->
            viewModelScope.launch {
                repo.authState.distinctUntilChanged().collect { auth ->
                    when (auth) {
                        is AuthState.NotAuthenticated -> {
                            activeAccountKey = null
                            sawUnauthenticated = true
                            resetForAccountChange()
                        }

                        is AuthState.Authenticated -> {
                            val key = auth.userId to auth.serverUrl
                            val needsReload = sawUnauthenticated || (activeAccountKey != null && activeAccountKey != key)
                            sawUnauthenticated = false
                            activeAccountKey = key
                            if (needsReload) {
                                resetForAccountChange()
                                loadAll()
                                requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull())
                            }
                        }

                        else -> Unit
                    }
                }
            }
        }
        loadAll()
    }

    private fun filterExcluded(items: List<TvItem>, excluded: Set<String> = _uiState.value.excludedTags): List<TvItem> {
        if (excluded.isEmpty()) return items
        return items.filter { item ->
            val hasExcludedGenre = item.genres.any { g -> excluded.any { it.equals(g, ignoreCase = true) } }
            val hasExcludedTag = item.tags.any { t -> excluded.any { it.equals(t, ignoreCase = true) } }
            !hasExcludedGenre && !hasExcludedTag
        }
    }

    fun loadAll() {
        libraryNameJob?.cancel()
        libraryNameJob = viewModelScope.launch {
            val libName = settingsDataStore.getSavedLibraryName().orEmpty()
            _uiState.update { it.copy(libraryName = libName) }
        }
        loadWatchHistory()
        loadLatest()
        loadRandom()
        loadDiscoverSections()
        loadPerformers()
    }

    /**
     * Refreshes the visible home sections in place, preserving the discover seed
     * and leaving the current cards/focus on screen while the requests run.
     */
    fun refreshVisible() {
        loadWatchHistoryInternal(showLoading = false)
        loadLatestInternal(showLoading = false)
        loadDiscoverSections()
        loadPerformersInternal(showLoading = false)
        viewModelScope.launch {
            requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull(), showLoading = false)
        }
        _uiState.update { it.copy(catalogRevision = it.catalogRevision + 1L) }
    }

    private fun loadDiscoverSections() {
        discoverJob?.cancel()
        val epoch = loadEpoch
        val dEpoch = ++discoverEpoch
        val historyAtStart = watchHistoryEpoch
        val latestAtStart = latestEpoch
        val seedForRequest = discoverSeed
        discoverJob = viewModelScope.launch {
            val baseUrl = clientManager.currentServerUrl.orEmpty()
            val discoverResult = libraryRepository.getDiscoverSections(
                limitPerSection = 12,
                seed = seedForRequest,
                refresh = false
            )
            ensureActive()
            if (epoch != loadEpoch || dEpoch != discoverEpoch) return@launch
            val err = discoverResult.exceptionOrNull()
            if (err is HttpException && (err.code() == 401 || err.code() == 403)) {
                _uiState.update { state ->
                    if (latestEpoch != latestAtStart || state.latestSection.errorMessage != null) {
                        state
                    } else {
                        state.copy(
                            latestSection = state.latestSection.copy(
                                errorMessage = err.userFacingMessage(context, R.string.home_error_latest),
                                isLoading = false
                            )
                        )
                    }
                }
                return@launch
            }
            val discover = discoverResult.getOrNull() ?: return@launch
            discover.seed?.takeIf { it.isNotBlank() }?.let { discoverSeed = it }
            if (discover.sections.isNotEmpty()) {
                applyDiscoverSections(
                    sections = discover.sections,
                    baseUrl = baseUrl,
                    allowHistoryOverwrite = historyAtStart == watchHistoryEpoch,
                    allowLatestOverwrite = latestAtStart == latestEpoch
                )
            }
        }
    }

    private fun applyDiscoverSections(
        sections: List<com.adulthub.tv.data.api.CatalogDiscoverSectionDto>,
        baseUrl: String,
        allowHistoryOverwrite: Boolean,
        allowLatestOverwrite: Boolean
    ) {
        val extraRows = mutableListOf<HomeCategoryRow>()
        var continueWatching: List<TvItem>? = null
        var recentlyAdded: List<TvItem>? = null
        val seenIds = mutableSetOf<String>()

        for (sec in sections) {
            val mapped = filterExcluded(sec.items.map { it.toTvItem(baseUrl) })
                .filter { seenIds.add(it.id) }
            when (sec.id) {
                "continue_watching" -> continueWatching = mapped

                "recently_added" -> recentlyAdded = mapped

                // `discover_new` is a heuristic list, not a draw: it gets its own row instead of
                // replacing the random picks, which would hide the sample and its seed.
                else -> if (mapped.isNotEmpty()) {
                    extraRows.add(HomeCategoryRow(sec.id, englishDiscoveryTitle(sec.id, sec.kind, sec.title), mapped))
                }
            }
        }

        _uiState.update { state ->
            mergeDiscoverState(
                state = state,
                continueWatching = continueWatching.takeIf { allowHistoryOverwrite },
                recentlyAdded = recentlyAdded.takeIf { allowLatestOverwrite },
                extraRows = extraRows
            )
        }
    }

    private fun englishDiscoveryTitle(id: String, kind: String, serverTitle: String): String = when (kind.ifBlank { id }) {
        "from_library" -> "From your library"
        "favorites" -> "Return to favorites"
        "short_films" -> "Shorter films"
        "long_films" -> "Longer films"
        else -> serverTitle
    }

    private fun mergeDiscoverState(
        state: HomeUiState,
        continueWatching: List<TvItem>?,
        recentlyAdded: List<TvItem>?,
        extraRows: List<HomeCategoryRow>
    ): HomeUiState {
        val resolvedHistory = continueWatching?.takeIf { it.isNotEmpty() } ?: state.watchHistorySection.items
        val resolvedLatest = recentlyAdded?.takeIf { it.isNotEmpty() } ?: state.latestSection.items
        val resolvedRandom = state.randomSection.items
        val primaryIds = (resolvedHistory + resolvedLatest + resolvedRandom).mapTo(mutableSetOf()) { it.id }
        val dedupedExtraRows = extraRows.mapNotNull { row ->
            val filtered = row.items.filter { it.id !in primaryIds }
            if (filtered.isEmpty()) null else row.copy(items = filtered)
        }
        return state.copy(
            watchHistorySection = continueWatching?.takeIf { it.isNotEmpty() }
                ?.let { SectionState(items = it, isLoading = false) } ?: state.watchHistorySection,
            latestSection = recentlyAdded?.takeIf { it.isNotEmpty() }
                ?.let { SectionState(items = it, isLoading = false) } ?: state.latestSection,
            discoverRows = dedupedExtraRows
        )
    }

    fun resetForAccountChange() {
        loadEpoch++
        watchHistoryEpoch++
        latestEpoch++
        randomEpoch++
        discoverEpoch++
        watchHistoryJob?.cancel()
        latestJob?.cancel()
        randomJob?.cancel()
        discoverJob?.cancel()
        performersJob?.cancel()
        categoryRowsJob?.cancel()
        discoverSeed = null
        randomSeed = null
        _uiState.value = HomeUiState(
            watchHistorySection = SectionState(isLoading = false),
            latestSection = SectionState(isLoading = false),
            randomSection = SectionState(isLoading = false),
            performersSection = SectionState(isLoading = false),
            categoryRowsLoading = false
        )
    }

    fun loadWatchHistory() = loadWatchHistoryInternal(showLoading = true)

    private fun loadWatchHistoryInternal(showLoading: Boolean) {
        watchHistoryJob?.cancel()
        val epoch = loadEpoch
        val sectionEpoch = ++watchHistoryEpoch
        watchHistoryJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    watchHistorySection = it.watchHistorySection.copy(
                        isLoading = showLoading || it.watchHistorySection.items.isEmpty(),
                        errorMessage = null
                    )
                )
            }
            val api = clientManager.getApiOrNull()
            val baseUrl = clientManager.currentServerUrl.orEmpty()
            val sharedHistory = runCatching {
                api?.getVideos(limit = WatchHistoryStore.MAX_HISTORY_ENTRIES, sort = "last_watched")
            }.getOrNull()
            ensureActive()
            if (epoch != loadEpoch || sectionEpoch != watchHistoryEpoch) return@launch
            if (sharedHistory != null) {
                val items = filterExcluded(sharedHistory.items.map { it.toTvItem(baseUrl) })
                _uiState.update { it.copy(watchHistorySection = SectionState(items = items)) }
                return@launch
            }
            val records = watchHistoryStore?.history?.firstOrNull().orEmpty()
            if (epoch != loadEpoch || sectionEpoch != watchHistoryEpoch) return@launch
            // The local record already carries every field the row shows (position from
            // progressFraction, played flag, poster, runtime), so it maps without a
            // per-record server round-trip. Syncing progress made by other clients is the
            // job of the shared "last_watched" request above.
            val items = records.filter { it.itemId.isNotBlank() }.map { it.toTvItem() }
            val filtered = filterExcluded(items).distinctBy { it.id }
            _uiState.update { it.copy(watchHistorySection = SectionState(items = filtered, isLoading = false)) }
        }
    }

    fun loadLatest() = loadLatestInternal(showLoading = true)

    private fun loadLatestInternal(showLoading: Boolean) {
        latestJob?.cancel()
        val epoch = loadEpoch
        val sectionEpoch = ++latestEpoch
        latestJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    latestSection = it.latestSection.copy(
                        isLoading = showLoading || it.latestSection.items.isEmpty(),
                        errorMessage = null
                    )
                )
            }
            val result = libraryRepository.getLatestItems(limit = 20)
            if (epoch != loadEpoch || sectionEpoch != latestEpoch) return@launch
            _uiState.update { state ->
                result.fold(
                    onSuccess = { items ->
                        val filtered = filterExcluded(items)
                        state.copy(latestSection = SectionState(items = filtered, isLoading = false))
                    },
                    onFailure = { err ->
                        if (!showLoading && state.latestSection.items.isNotEmpty()) {
                            state.copy(latestSection = state.latestSection.copy(isLoading = false))
                        } else {
                            state.copy(latestSection = SectionState(errorMessage = err.userFacingMessage(context, R.string.home_error_latest), isLoading = false))
                        }
                    }
                )
            }
        }
    }

    fun loadRandom(refresh: Boolean = false) {
        randomJob?.cancel()
        val epoch = loadEpoch
        val sectionEpoch = ++randomEpoch
        // An explicit refresh draws a new seed, which is itself a new uniform permutation; keeping
        // `refresh` off means the seed the row came from stays the one this session can re-read.
        if (refresh || randomSeed == null) randomSeed = UUID.randomUUID().toString()
        val seed = randomSeed
        randomJob = viewModelScope.launch {
            _uiState.update { it.copy(randomSection = it.randomSection.copy(isLoading = true, errorMessage = null)) }
            val filters = if (_uiState.value.randomUnwatchedOnly) setOf(ItemFilter.IS_UNPLAYED) else emptySet()
            val result = libraryRepository.getRandomItemsWithSeed(limit = 20, filters = filters, seed = seed)
            if (epoch != loadEpoch || sectionEpoch != randomEpoch) return@launch
            _uiState.update { state ->
                result.fold(
                    onSuccess = { items ->
                        val filtered = filterExcluded(items)
                        state.copy(randomSection = SectionState(items = filtered, isLoading = false))
                    },
                    onFailure = { err ->
                        state.copy(randomSection = SectionState(errorMessage = err.userFacingMessage(context, R.string.home_error_random), isLoading = false))
                    }
                )
            }
        }
    }

    fun toggleRandomUnwatchedOnly() {
        _uiState.update { it.copy(randomUnwatchedOnly = !it.randomUnwatchedOnly) }
        loadRandom()
    }

    private fun requestCategoryRows(selectedIds: Set<String>?, showLoading: Boolean = true) {
        categoryRowsJob?.cancel()
        categoryRowsJob = viewModelScope.launch { loadCategoryRows(selectedIds, showLoading) }
    }

    fun reloadCategoryRows() {
        viewModelScope.launch {
            requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull())
        }
    }

    private suspend fun loadCategoryRows(selectedIds: Set<String>?, showLoading: Boolean = true) {
        _uiState.update {
            it.copy(
                categoryRowsLoading = showLoading || it.categoryRows.isEmpty(),
                categoryRowsErrorMessage = null
            )
        }
        val genresResult = libraryRepository.getGenres(limit = 200)
        val genres = genresResult.getOrElse { error ->
            _uiState.update {
                it.copy(
                    categoryRowsLoading = false,
                    categoryRowsErrorMessage = error.userFacingMessage(context, R.string.home_error_categories)
                )
            }
            return
        }
        val categoryIds = selectedIds ?: genres.take(2).map { it.id }.toSet()
        val selectedGenres = genres.filter { it.id in categoryIds }
        val semaphore = Semaphore(4)
        val results = coroutineScope {
            selectedGenres.map { genre ->
                async {
                    genre to semaphore.withPermit {
                        libraryRepository.getGenreMovies(genreName = genre.name, genreId = genre.id, limit = 10)
                    }
                }
            }.awaitAll()
        }
        val rows = results.mapNotNull { (genre, moviesResult) ->
            val movies = moviesResult.getOrNull() ?: return@mapNotNull null
            val filtered = filterExcluded(movies).distinctBy { it.providerVideoId?.ifBlank { null } ?: it.id }
            if (filtered.isNotEmpty()) {
                HomeCategoryRow(categoryId = genre.id, categoryName = genre.name, items = filtered)
            } else {
                null
            }
        }
        val firstFailure = results.firstNotNullOfOrNull { (_, result) -> result.exceptionOrNull() }
        _uiState.update {
            it.copy(
                categoryRows = rows,
                categoryRowsLoading = false,
                categoryRowsErrorMessage = firstFailure?.userFacingMessage(context, R.string.home_error_categories)
            )
        }
    }

    fun onCategorySeeAllClicked(categoryId: String) {
        viewModelScope.launch {
            _navEvents.emit(HomeNavEvent.NavigateToLibraryCategory(categoryId))
        }
    }

    fun loadPerformers() = loadPerformersInternal(showLoading = true)

    private fun loadPerformersInternal(showLoading: Boolean) {
        performersJob?.cancel()
        performersJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    performersSection = it.performersSection.copy(
                        isLoading = showLoading || it.performersSection.items.isEmpty(),
                        errorMessage = null
                    )
                )
            }
            val result = personRepository.getRandomPersonsWithPhotos(limit = 20)
            _uiState.update { state ->
                result.fold(
                    onSuccess = { items ->
                        state.copy(performersSection = SectionState(items = items, isLoading = false))
                    },
                    onFailure = { err ->
                        if (!showLoading && state.performersSection.items.isNotEmpty()) {
                            state.copy(performersSection = state.performersSection.copy(isLoading = false))
                        } else {
                            state.copy(performersSection = SectionState(errorMessage = err.userFacingMessage(context, R.string.home_error_performers), isLoading = false))
                        }
                    }
                )
            }
        }
    }

    fun getItemImageUrl(item: TvItem): String = withArtworkRefresh(
        clientManager.getItemImageUrl(item),
        _uiState.value.catalogRevision
    )

    fun getPersonImageUrl(person: TvPerson): String = clientManager.getPersonImageUrl(person.id, photoUrl = person.photoUrl)

    fun onMovieClicked(item: TvItem) {
        viewModelScope.launch {
            if (item.providerVideoId != null || item.id.startsWith("telegram:")) {
                _navEvents.emit(HomeNavEvent.NavigateToPlayer(item.id))
            } else {
                _navEvents.emit(HomeNavEvent.NavigateToItemDetail(item.id))
            }
        }
    }

    fun onPersonClicked(person: TvPerson) {
        viewModelScope.launch {
            _navEvents.emit(HomeNavEvent.NavigateToPersonDetail(person.id, person.name))
        }
    }

    fun onSurpriseMeClicked() {
        if (surpriseMeInFlight) return
        surpriseMeInFlight = true
        viewModelScope.launch {
            try {
                val randomItem = libraryRepository.getRandomItem().getOrNull()
                if (randomItem != null) {
                    _navEvents.emit(HomeNavEvent.NavigateToItemDetail(randomItem.id))
                } else {
                    val candidate = _uiState.value.randomSection.items.shuffled().firstOrNull()
                        ?: _uiState.value.latestSection.items.shuffled().firstOrNull()
                    if (candidate != null) {
                        _navEvents.emit(HomeNavEvent.NavigateToItemDetail(candidate.id))
                    }
                }
            } finally {
                surpriseMeInFlight = false
            }
        }
    }

    fun onLibraryClicked() {
        viewModelScope.launch {
            _navEvents.emit(HomeNavEvent.NavigateToLibrary)
        }
    }

    fun onSearchClicked() {
        viewModelScope.launch {
            _navEvents.emit(HomeNavEvent.NavigateToSearch)
        }
    }

    fun onSettingsClicked() {
        viewModelScope.launch {
            _navEvents.emit(HomeNavEvent.NavigateToSettings)
        }
    }
}
