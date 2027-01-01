package com.adulthub.tv.ui.library

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.withArtworkRefresh
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.StudioRepository
import com.adulthub.tv.data.resolver.VideoDto
import com.adulthub.tv.data.resolver.resolveResolverUrl
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * State and actions of the library screen. Each tab with paging or a search of its own
 * is delegated to a controller; this class coordinates shared state, settings observers,
 * and navigation events.
 */
class LibraryViewModel(
    private val libraryRepository: LibraryRepository,
    private val personRepository: PersonRepository,
    private val studioRepository: StudioRepository,
    private val channelRepository: ChannelRepository,
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore? = null,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val context: Application,
    private val accountScope: AccountScope? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val _navEvents = MutableSharedFlow<LibraryNavEvent>()
    val navEvents: SharedFlow<LibraryNavEvent> = _navEvents.asSharedFlow()

    private val allItemsTab = AllItemsTabController(
        scope = viewModelScope,
        uiState = _uiState,
        navEvents = _navEvents,
        libraryRepository = libraryRepository,
        personRepository = personRepository,
        studioRepository = studioRepository,
        context = context
    )
    private val randomTab = RandomTabController(
        scope = viewModelScope,
        uiState = _uiState,
        libraryRepository = libraryRepository,
        context = context
    )
    private val categoriesTab = CategoriesTabController(
        scope = viewModelScope,
        uiState = _uiState,
        libraryRepository = libraryRepository,
        context = context
    )
    private val studiosTab = StudiosTabController(
        scope = viewModelScope,
        uiState = _uiState,
        studioRepository = studioRepository,
        context = context
    )
    private val actorsTab = ActorsTabController(
        scope = viewModelScope,
        uiState = _uiState,
        personRepository = personRepository,
        context = context
    )
    private val channelsTab = ChannelsTabController(
        scope = viewModelScope,
        uiState = _uiState,
        channelRepository = channelRepository,
        settingsDataStore = settingsDataStore,
        context = context
    )
    private val savedFilters = LibrarySavedFilters(savedStateHandle)

    init {
        _uiState.value = savedFilters.restore(_uiState.value)
        loadAllItems(reset = true)
        if (_uiState.value.selectedTab == LibraryTab.RANDOM) {
            randomTab.loadRandom(reset = true)
        }
        viewModelScope.launch {
            // Only a change of the persisted filter fields writes the saved state; item
            // lists and loading flags flow through the uiState without touching it.
            _uiState
                .map(savedFilters::signature)
                .distinctUntilChanged()
                .collect { savedFilters.save(_uiState.value) }
        }
        settingsDataStore?.let(::observeSettings)
        viewModelScope.launch {
            libraryRepository.hiddenVideoChanges.drop(1).collect {
                loadAllItems(reset = true)
                if (uiState.value.selectedTab == LibraryTab.RANDOM) {
                    // A hidden film is not a conscious refresh: the same seed re-walks the promised
                    // order, so only the removed slot changes instead of the whole sample.
                    randomTab.loadRandom(reset = true, keepSeed = true)
                }
            }
        }
        accountScope?.let { scope ->
            viewModelScope.launch {
                scope.sessionMarker.drop(1).collect {
                    // Cancel requests of the previous account and drop their state;
                    // controllers also guard their own generations against late answers.
                    allItemsTab.cancel()
                    randomTab.cancel()
                    categoriesTab.cancel()
                    studiosTab.cancel()
                    actorsTab.cancel()
                    channelsTab.cancel()
                    _uiState.value = LibraryUiState()
                }
            }
        }
    }

    /** Refreshes the visible fragment of the current tab without reloading the whole library. */
    fun refreshVisible() {
        // RANDOM keeps the sampled order/seed; details refresh separately.
        when (_uiState.value.selectedTab) {
            LibraryTab.ALL -> allItemsTab.refreshLoaded()
            LibraryTab.RANDOM -> Unit
            LibraryTab.CATEGORIES -> categoriesTab.refreshVisible()
            LibraryTab.ACTORS -> actorsTab.refreshVisible()
            LibraryTab.STUDIOS -> studiosTab.refreshVisible()
            LibraryTab.CHANNELS -> channelsTab.refreshVisible()
        }
        _uiState.update { it.copy(catalogRevision = it.catalogRevision + 1L) }
    }

    private fun observeSettings(settings: SettingsDataStore) {
        viewModelScope.launch {
            settings.resolverBaseUrl.distinctUntilChanged().collect { url ->
                _uiState.update { state ->
                    state.copy(channelsState = state.channelsState.copy(resolverBaseUrl = url))
                }
            }
        }
        viewModelScope.launch {
            settings.channelSortMode.distinctUntilChanged().collect { mode ->
                // The controller rebuilds the window: a selection the server ordered cannot
                // be re-sorted here without putting a later page's film back in front.
                channelsTab.onChannelSortModeChanged(mode)
            }
        }
        viewModelScope.launch {
            settings.excludedTags.distinctUntilChanged().collect { excluded ->
                _uiState.update { state ->
                    val allState = state.allState
                    val randomState = state.randomState
                    val allFiltered = applyAllItemsFilters(
                        allState.rawItems,
                        allState.durationFilter,
                        if (allState.hiddenOnly) emptySet() else excluded,
                        allState.unwatchedOnly
                    )
                    val randomFiltered = applyAllItemsFilters(randomState.rawItems, randomState.durationFilter, excluded, randomState.unwatchedOnly)
                    state.copy(
                        allState = allState.copy(excludedTags = excluded, items = allFiltered),
                        randomState = randomState.copy(excludedTags = excluded, items = randomFiltered)
                    )
                }
                channelsTab.onChannelExcludedTagsChanged(excluded)
            }
        }
        viewModelScope.launch {
            settings.hiddenChannelIds.distinctUntilChanged().collect { hidden ->
                _uiState.update { state ->
                    val cs = state.channelsState
                    val visible = cs.channels.filter { it.id !in hidden }
                    state.copy(channelsState = cs.copy(hiddenChannelIds = hidden, channels = visible))
                }
            }
        }
    }

    fun loadGenresForFilter() = allItemsTab.loadGenresForFilter()

    fun loadStudiosForFilter() = allItemsTab.loadStudiosForFilter()

    fun loadPerformersForFilter() = allItemsTab.loadPerformersForFilter()

    fun selectTab(tab: LibraryTab) {
        _uiState.update { it.copy(selectedTab = tab) }
        // Every tab reloads only what it never showed. On RANDOM that means the raw page records:
        // records already walked are progress even when a filter empties the grid, and a reset would
        // throw that walk's seed and offset away.
        when (tab) {
            LibraryTab.ALL -> if (_uiState.value.allState.items.isEmpty()) loadAllItems(reset = true)
            LibraryTab.RANDOM -> if (_uiState.value.randomState.rawItems.isEmpty()) randomTab.loadRandom(reset = true)
            LibraryTab.CATEGORIES -> if (_uiState.value.categoriesState.categories.isEmpty()) loadCategories()
            LibraryTab.ACTORS -> if (_uiState.value.actorsState.allPersons.isEmpty()) loadActors()
            LibraryTab.STUDIOS -> if (_uiState.value.studiosState.studios.isEmpty()) loadStudios()
            LibraryTab.CHANNELS -> if (_uiState.value.channelsState.channels.isEmpty()) loadChannels()
        }
    }

    // --- CATEGORIES TAB (see CategoriesTabController) ---

    fun openCategory(categoryId: String) = categoriesTab.openCategory(categoryId)

    fun loadCategories() = categoriesTab.loadCategories()

    fun selectCategory(category: TvCategory?) = categoriesTab.selectCategory(category)

    fun loadMoreCategoryMovies() = categoriesTab.loadMoreCategoryMovies()

    fun retrySelectedCategoryMovies() = categoriesTab.retrySelectedCategoryMovies()

    // --- RANDOM TAB (see RandomTabController) ---

    fun loadRandomItems() = randomTab.loadRandom(reset = false)

    fun shuffleRandom() = randomTab.shuffle()

    fun setRandomDurationFilter(filter: DurationFilter) = randomTab.setDurationFilter(filter)

    fun setRandomQuality(tier: QualityTier) = randomTab.setQuality(tier)

    fun toggleRandomFavoritesOnly() = randomTab.toggleFavoritesOnly()

    fun toggleRandomUnwatchedOnly() = randomTab.toggleUnwatchedOnly()

    fun selectRandomGenre(genre: TvCategory?) = randomTab.selectGenre(genre)

    fun selectRandomStudio(studio: TvStudio?) = randomTab.selectStudio(studio)

    fun selectRandomPerformer(performer: TvPerson?) = randomTab.selectPerformer(performer)

    // --- ALL ITEMS TAB (see AllItemsTabController) ---

    fun loadAllItems(reset: Boolean = false, autoFetchEmptyAttempts: Int = 0) = allItemsTab.loadAllItems(reset, autoFetchEmptyAttempts)

    fun setDurationFilter(filter: DurationFilter) = allItemsTab.setDurationFilter(filter)

    fun setQualityFilter(tier: QualityTier) = allItemsTab.setQualityFilter(tier)

    fun setSort(sortBy: String, sortOrder: SortOrder) = allItemsTab.setSort(sortBy, sortOrder)

    fun toggleFavoritesOnly() = allItemsTab.toggleFavoritesOnly()

    fun toggleUnwatchedOnly() = allItemsTab.toggleUnwatchedOnly()

    fun toggleHiddenOnly() = allItemsTab.toggleHiddenOnly()

    fun playChannelDraw(item: TvItem) {
        viewModelScope.launch { _navEvents.emit(LibraryNavEvent.NavigateToPlayer(item.id)) }
    }

    fun selectGenre(genre: TvCategory?) = allItemsTab.selectGenre(genre)

    fun selectCatalogStudio(studio: TvStudio?) = allItemsTab.selectCatalogStudio(studio)

    fun selectPerformer(performer: TvPerson?) = allItemsTab.selectPerformer(performer)

    fun onSurpriseMeClicked() = allItemsTab.onSurpriseMeClicked()

    // --- ACTORS TAB (see ActorsTabController) ---

    fun loadActors(reset: Boolean = true) = actorsTab.loadActors(reset)

    fun loadMoreActors() = actorsTab.loadMoreActors()

    fun selectAlphabetLetter(letter: Char?) = actorsTab.selectAlphabetLetter(letter)

    fun toggleOnlyWithPhoto() = actorsTab.toggleOnlyWithPhoto()

    fun setActorSort(mode: ActorSort) = actorsTab.setActorSort(mode)

    fun toggleActorFiltersVisible() = actorsTab.toggleActorFiltersVisible()

    fun setActorSearchQuery(query: String) = actorsTab.setActorSearchQuery(query)

    // --- STUDIOS TAB (see StudiosTabController) ---

    fun loadStudios() = studiosTab.loadStudios()

    fun selectStudio(studio: TvStudio?) = studiosTab.selectStudio(studio)

    fun loadMoreStudioMovies() = studiosTab.loadMoreStudioMovies()

    fun retrySelectedStudioMovies() = studiosTab.retrySelectedStudioMovies()

    // --- CHANNELS TAB (see ChannelsTabController) ---

    fun loadChannels() = channelsTab.loadChannels()

    fun hideCurrentChannel() = channelsTab.hideCurrentChannel()

    fun setChannelDurationFilter(filter: DurationFilter) = channelsTab.setChannelDurationFilter(filter)

    fun selectChannel(channel: TvChannel?) = channelsTab.selectChannel(channel)

    fun setChannelSortMode(mode: ChannelSortMode) = channelsTab.setChannelSortMode(mode)

    fun retrySelectedChannelVideos() = channelsTab.retrySelectedChannelVideos()

    fun loadMoreChannelVideos() = channelsTab.loadMoreChannelVideos()

    // --- NAVIGATION & IMAGES ---

    fun getItemImageUrl(item: TvItem): String = withArtworkRefresh(
        clientManager.getItemImageUrl(item),
        _uiState.value.catalogRevision
    )

    fun getPersonImageUrl(person: TvPerson): String = if (!person.photoUrl.isNullOrBlank()) {
        clientManager.getPersonImageUrl(person.id, photoUrl = person.photoUrl, maxWidth = 300)
    } else {
        clientManager.getPersonImageUrl(person.id, maxWidth = 300)
    }

    fun getChannelVideoThumbnailUrl(thumbnail: String?): String = resolveResolverUrl(thumbnail, _uiState.value.channelsState.resolverBaseUrl)

    fun onMovieClicked(item: TvItem) {
        _uiState.update { state ->
            when (state.selectedTab) {
                LibraryTab.ALL -> state.copy(allState = state.allState.copy(lastSelectedItemId = item.id))
                LibraryTab.RANDOM -> state.copy(randomState = state.randomState.copy(lastSelectedItemId = item.id))
                LibraryTab.CATEGORIES -> state.copy(categoriesState = state.categoriesState.copy(lastSelectedMovieId = item.id))
                LibraryTab.STUDIOS -> state.copy(studiosState = state.studiosState.copy(lastSelectedMovieId = item.id))
                else -> state
            }
        }
        viewModelScope.launch {
            _navEvents.emit(LibraryNavEvent.NavigateToItemDetail(item.id))
        }
    }

    fun onPersonClicked(person: TvPerson) {
        _uiState.update {
            it.copy(actorsState = it.actorsState.copy(lastSelectedPersonId = person.id))
        }
        viewModelScope.launch {
            _navEvents.emit(LibraryNavEvent.NavigateToPersonDetail(person.id, person.name))
        }
    }

    fun onChannelVideoClicked(video: VideoDto) {
        _uiState.update { state ->
            state.copy(channelsState = state.channelsState.copy(lastSelectedVideoId = video.id))
        }
        channelRepository.cacheVideo(video)
        val playId = video.providerVideoId.ifBlank { video.id }
        viewModelScope.launch {
            _navEvents.emit(LibraryNavEvent.NavigateToPlayer(playId))
        }
    }
}
