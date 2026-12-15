package com.adulthub.tv.ui.home

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.toTvItem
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
    private var activeAccountKey: Pair<String, String>? = null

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
                            resetForAccountChange()
                        }
                        is AuthState.Authenticated -> {
                            val key = auth.userId to auth.serverUrl
                            if (activeAccountKey != null && activeAccountKey != key) {
                                activeAccountKey = key
                                resetForAccountChange()
                                loadAll()
                                requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull())
                            } else {
                                activeAccountKey = key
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

    private fun loadDiscoverSections() {
        discoverJob?.cancel()
        val epoch = loadEpoch
        discoverJob = viewModelScope.launch {
            val baseUrl = clientManager.currentServerUrl.orEmpty()
            val discoverResult = libraryRepository.getDiscoverSections(limitPerSection = 12)
            ensureActive()
            if (epoch != loadEpoch) return@launch
            val err = discoverResult.exceptionOrNull()
            if (err is HttpException && (err.code() == 401 || err.code() == 403)) {
                _uiState.update { state ->
                    state.copy(
                        latestSection = state.latestSection.copy(
                            errorMessage = err.userFacingMessage(context, R.string.home_error_latest),
                            isLoading = false
                        )
                    )
                }
                return@launch
            }
            val discover = discoverResult.getOrNull() ?: return@launch
            if (discover.sections.isEmpty()) return@launch

            val extraRows = mutableListOf<HomeCategoryRow>()
            var continueWatching: List<TvItem>? = null
            var recentlyAdded: List<TvItem>? = null
            var discoverNew: List<TvItem>? = null
            val seenIds = mutableSetOf<String>()

            for (sec in discover.sections) {
                val mapped = filterExcluded(sec.items.map { it.toTvItem(baseUrl) })
                    .filter { seenIds.add(it.id) }
                when (sec.id) {
                    "continue_watching" -> continueWatching = mapped
                    "recently_added" -> recentlyAdded = mapped
                    "discover_new" -> discoverNew = mapped
                    else -> if (mapped.isNotEmpty()) {
                        extraRows.add(
                            HomeCategoryRow(
                                categoryId = sec.id,
                                categoryName = sec.title,
                                items = mapped
                            )
                        )
                    }
                }
            }

            _uiState.update { state ->
                val resolvedHistory = if (!continueWatching.isNullOrEmpty()) continueWatching else state.watchHistorySection.items
                val resolvedLatest = if (!recentlyAdded.isNullOrEmpty()) recentlyAdded else state.latestSection.items
                val resolvedRandom = if (!discoverNew.isNullOrEmpty()) discoverNew else state.randomSection.items
                val primaryIds = (resolvedHistory + resolvedLatest + resolvedRandom).mapTo(mutableSetOf()) { it.id }
                val dedupedExtraRows = extraRows.mapNotNull { row ->
                    val filtered = row.items.filter { it.id !in primaryIds }
                    if (filtered.isEmpty()) null else row.copy(items = filtered)
                }
                state.copy(
                    watchHistorySection = if (!continueWatching.isNullOrEmpty()) {
                        SectionState(items = continueWatching, isLoading = false)
                    } else {
                        state.watchHistorySection
                    },
                    latestSection = if (!recentlyAdded.isNullOrEmpty()) {
                        SectionState(items = recentlyAdded, isLoading = false)
                    } else {
                        state.latestSection
                    },
                    randomSection = if (!discoverNew.isNullOrEmpty()) {
                        SectionState(items = discoverNew, isLoading = false)
                    } else {
                        state.randomSection
                    },
                    discoverRows = dedupedExtraRows
                )
            }
        }
    }

    fun resetForAccountChange() {
        loadEpoch++
        watchHistoryJob?.cancel()
        latestJob?.cancel()
        randomJob?.cancel()
        discoverJob?.cancel()
        performersJob?.cancel()
        categoryRowsJob?.cancel()
        _uiState.value = HomeUiState(
            watchHistorySection = SectionState(isLoading = false),
            latestSection = SectionState(isLoading = false),
            randomSection = SectionState(isLoading = false),
            performersSection = SectionState(isLoading = false),
            categoryRowsLoading = false
        )
    }

    fun loadWatchHistory() {
        watchHistoryJob?.cancel()
        val epoch = loadEpoch
        watchHistoryJob = viewModelScope.launch {
            _uiState.update { it.copy(watchHistorySection = it.watchHistorySection.copy(isLoading = true, errorMessage = null)) }
            val api = clientManager.getApiOrNull()
            val baseUrl = clientManager.currentServerUrl.orEmpty()
            val sharedHistory = runCatching {
                api?.getVideos(limit = WatchHistoryStore.MAX_HISTORY_ENTRIES, sort = "last_watched")
            }.getOrNull()
            ensureActive()
            if (epoch != loadEpoch) return@launch
            if (sharedHistory != null) {
                val items = filterExcluded(sharedHistory.items.map { it.toTvItem(baseUrl) })
                _uiState.update { it.copy(watchHistorySection = SectionState(items = items)) }
                return@launch
            }
            val records = watchHistoryStore?.history?.firstOrNull().orEmpty()
            if (epoch != loadEpoch) return@launch
            // The local record already carries every field the row shows (position from
            // progressFraction, played flag, poster, runtime), so it maps without a
            // per-record server round-trip. Syncing progress made by other clients is the
            // job of the shared "last_watched" request above.
            val items = records.filter { it.itemId.isNotBlank() }.map { it.toTvItem() }
            val filtered = filterExcluded(items).distinctBy { it.id }
            _uiState.update { it.copy(watchHistorySection = SectionState(items = filtered, isLoading = false)) }
        }
    }

    fun loadLatest() {
        latestJob?.cancel()
        val epoch = loadEpoch
        latestJob = viewModelScope.launch {
            _uiState.update { it.copy(latestSection = it.latestSection.copy(isLoading = true, errorMessage = null)) }
            val result = libraryRepository.getLatestItems(limit = 20)
            if (epoch != loadEpoch) return@launch
            _uiState.update { state ->
                result.fold(
                    onSuccess = { items ->
                        val filtered = filterExcluded(items)
                        state.copy(latestSection = SectionState(items = filtered, isLoading = false))
                    },
                    onFailure = { err ->
                        state.copy(latestSection = SectionState(errorMessage = err.userFacingMessage(context, R.string.home_error_latest), isLoading = false))
                    }
                )
            }
        }
    }

    fun loadRandom(refresh: Boolean = false) {
        randomJob?.cancel()
        val epoch = loadEpoch
        randomJob = viewModelScope.launch {
            _uiState.update { it.copy(randomSection = it.randomSection.copy(isLoading = true, errorMessage = null)) }
            val filters = if (_uiState.value.randomUnwatchedOnly) setOf(ItemFilter.IS_UNPLAYED) else emptySet()
            val result = if (refresh) {
                libraryRepository.getRandomItemsWithSeed(limit = 20, filters = filters, refresh = true)
            } else {
                libraryRepository.getRandomItems(limit = 20, filters = filters)
            }
            if (epoch != loadEpoch) return@launch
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

    private fun requestCategoryRows(selectedIds: Set<String>?) {
        categoryRowsJob?.cancel()
        categoryRowsJob = viewModelScope.launch { loadCategoryRows(selectedIds) }
    }

    fun reloadCategoryRows() {
        viewModelScope.launch {
            requestCategoryRows(settingsDataStore.selectedHomeCategoryIds.firstOrNull())
        }
    }

    private suspend fun loadCategoryRows(selectedIds: Set<String>?) {
        _uiState.update { it.copy(categoryRowsLoading = true, categoryRowsErrorMessage = null) }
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

    fun loadPerformers() {
        performersJob?.cancel()
        performersJob = viewModelScope.launch {
            _uiState.update { it.copy(performersSection = it.performersSection.copy(isLoading = true, errorMessage = null)) }
            val result = personRepository.getRandomPersonsWithPhotos(limit = 20)
            _uiState.update { state ->
                result.fold(
                    onSuccess = { items ->
                        state.copy(performersSection = SectionState(items = items, isLoading = false))
                    },
                    onFailure = { err ->
                        state.copy(performersSection = SectionState(errorMessage = err.userFacingMessage(context, R.string.home_error_performers), isLoading = false))
                    }
                )
            }
        }
    }

    fun getItemImageUrl(item: TvItem): String = clientManager.getItemImageUrl(item)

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
