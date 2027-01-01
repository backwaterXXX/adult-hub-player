package com.adulthub.tv.ui.library

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.ItemFilter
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
import com.adulthub.tv.data.repository.TvItemsPage
import com.adulthub.tv.data.repository.TvPersonPage
import com.adulthub.tv.data.resolver.VideoDto
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val createdViewModels = mutableListOf<LibraryViewModel>()

    private val fakeLibraryRepository = FakeLibraryRepository()
    private val fakePersonRepository = FakePersonRepository()
    private val fakeStudioRepository = FakeStudioRepository()
    private val fakeChannelRepository = FakeChannelRepository()
    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val context: Application = mockk(relaxed = true)

    private val sampleMovie1 = TvItem(id = "movie-1", title = "Alpha Movie", isFavorite = true)
    private val sampleMovie2 = TvItem(id = "movie-2", title = "Beta Movie", isFavorite = false)

    private val personA = TvPerson(id = "p-1", name = "Angela White", primaryImageTag = "tag-1")
    private val personB = TvPerson(id = "p-2", name = "Blake Blossom", primaryImageTag = null)

    private val sampleStudio = TvStudio(id = "s-1", name = "Brazzers", movieCount = 50)
    private val sampleChannel = TvChannel(id = "c-1", title = "Hot Telegram Channel", slug = "hot_tg", url = "https://t.me/hot")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(items = listOf(sampleMovie1, sampleMovie2), totalRecordCount = 10, startIndex = 0)
        )
        fakePersonRepository.personsResult = Result.success(listOf(personA, personB))
        fakeStudioRepository.studiosResult = Result.success(listOf(sampleStudio))
        fakeChannelRepository.categoriesResult = Result.success(listOf(sampleChannel))
    }

    @After
    fun tearDown() = runTest(testDispatcher) {
        createdViewModels.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        createdViewModels.clear()
        // A cancelled coroutine still resumes on its dispatcher, which is Main here.
        // Run those already-due continuations before resetMain, otherwise one of them
        // resumes after the platform dispatcher is gone and fails whichever test runs
        // next in this JVM with "Dispatchers.Main was accessed ... after resetMain()".
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun createViewModel(
        settingsDataStore: SettingsDataStore? = null,
        savedStateHandle: SavedStateHandle = SavedStateHandle()
    ) = LibraryViewModel(
        libraryRepository = fakeLibraryRepository,
        personRepository = fakePersonRepository,
        studioRepository = fakeStudioRepository,
        channelRepository = fakeChannelRepository,
        clientManager = clientManager,
        settingsDataStore = settingsDataStore,
        savedStateHandle = savedStateHandle,
        context = context
    ).also { createdViewModels += it }

    @Test
    fun `init loads All Movies tab items and total count`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(LibraryTab.ALL, state.selectedTab)
        assertFalse(state.allState.isLoading)
        assertEquals(2, state.allState.items.size)
        assertEquals(10, state.allState.totalCount)
        assertTrue(state.allState.hasMore)
    }

    @Test
    fun `selectTab switches tab and lazily loads tab data`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        advanceUntilIdle()

        viewModel.selectTab(LibraryTab.ACTORS)
        advanceUntilIdle()

        val actorsState = viewModel.uiState.value.actorsState
        assertFalse(actorsState.isLoading)
        assertEquals(2, actorsState.allPersons.size)
        assertEquals(2, actorsState.filteredPersons.size)

        viewModel.selectTab(LibraryTab.STUDIOS)
        advanceUntilIdle()

        val studiosState = viewModel.uiState.value.studiosState
        assertFalse(studiosState.isLoading)
        assertEquals(1, studiosState.studios.size)
        assertEquals("Brazzers", studiosState.studios.first().name)

        viewModel.selectTab(LibraryTab.CHANNELS)
        advanceUntilIdle()

        val channelsState = viewModel.uiState.value.channelsState
        assertFalse(channelsState.isLoading)
        assertEquals(1, channelsState.channels.size)
        assertEquals("Hot Telegram Channel", channelsState.channels.first().title)
    }

    @Test
    fun `all items tab pagination appends items`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.allState.items.size)

        val movie3 = TvItem(id = "movie-3", title = "Gamma Movie")
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(items = listOf(movie3), totalRecordCount = 10, startIndex = 2)
        )

        viewModel.loadAllItems(reset = false)
        advanceUntilIdle()

        assertEquals(3, viewModel.uiState.value.allState.items.size)
        assertEquals("movie-3", viewModel.uiState.value.allState.items.last().id)
    }

    @Test
    fun `unwatched filter pages past a fully watched page`() = runTest(testDispatcher) {
        // Every page of the catalogue is watched, so the filter hides all of them.
        val playedItems = listOf(
            TvItem(id = "played-1", title = "Played One", isPlayed = true),
            TvItem(id = "played-2", title = "Played Two", isPlayed = true)
        )
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(items = playedItems, totalRecordCount = 10, startIndex = 0, fetchedItemCount = 2)
        )
        fakeLibraryRepository.itemsPages = (2..6 step 2).associateWith { offset ->
            Result.success(
                TvItemsPage(items = playedItems, totalRecordCount = 10, startIndex = offset, fetchedItemCount = 2)
            )
        }
        val viewModel = createViewModel()
        advanceUntilIdle()
        fakeLibraryRepository.requestedStartIndexes.clear()

        viewModel.toggleUnwatchedOnly()
        advanceUntilIdle()

        val state = viewModel.uiState.value.allState
        // Each attempt moved the server window forward instead of repeating the same range.
        assertEquals(listOf(0, 2, 4, 6), fakeLibraryRepository.requestedStartIndexes)
        assertEquals(8, state.nextStartIndex)
        // Later pages may still match, so the grid keeps a way forward.
        assertTrue(state.hasMore)
        assertTrue(state.items.isEmpty())
    }

    @Test
    fun `setSort resets pagination and updates sort parameters`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        advanceUntilIdle()

        viewModel.setSort(sortBy = "SortName", sortOrder = SortOrder.ASCENDING)
        advanceUntilIdle()

        assertEquals("SortName", viewModel.uiState.value.allState.sortBy)
        assertEquals(SortOrder.ASCENDING, viewModel.uiState.value.allState.sortOrder)
    }

    @Test
    fun `catalog filters are loaded on demand and passed to the item query`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        assertEquals(0, fakeLibraryRepository.genreRequestCount)
        viewModel.loadGenresForFilter()
        advanceUntilIdle()
        assertEquals(1, fakeLibraryRepository.genreRequestCount)

        val genreId = "00000000-0000-0000-0000-000000000001"
        viewModel.selectGenre(TvCategory(id = genreId, name = "Action"))
        viewModel.toggleFavoritesOnly()
        viewModel.toggleUnwatchedOnly()
        advanceUntilIdle()

        assertEquals(listOf(UUID.fromString(genreId)), fakeLibraryRepository.lastGenreIds)
        assertTrue(ItemFilter.IS_FAVORITE in fakeLibraryRepository.lastFilters)
        assertTrue(ItemFilter.IS_UNPLAYED in fakeLibraryRepository.lastFilters)

        fakeLibraryRepository.randomResult = Result.success(sampleMovie1)
        viewModel.onSurpriseMeClicked()
        advanceUntilIdle()
        // The draw has to follow the filter the viewer set. A UUID list reached nothing on the wire,
        // so the surprise used to answer from the whole catalogue.
        assertEquals(listOf("Action"), fakeLibraryRepository.randomGenres)
        assertTrue(ItemFilter.IS_FAVORITE in fakeLibraryRepository.randomFilters)
        assertTrue(ItemFilter.IS_UNPLAYED in fakeLibraryRepository.randomFilters)
    }

    @Test
    fun `focus tracking stores clicked IDs across tabs`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onMovieClicked(sampleMovie1)
        assertEquals("movie-1", viewModel.uiState.value.allState.lastSelectedItemId)

        viewModel.selectChannel(sampleChannel)
        assertEquals("c-1", viewModel.uiState.value.channelsState.lastSelectedChannelId)

        val video = VideoDto(id = "tg-10", title = "Video 10")
        viewModel.onChannelVideoClicked(video)
        assertEquals("tg-10", viewModel.uiState.value.channelsState.lastSelectedVideoId)
    }

    @Test
    fun `duration and quality filters go to the backend`() = runTest(testDispatcher) {
        val shortMovie = TvItem(id = "m-short", title = "Short", runtimeTicks = 10L * 60L * 10_000_000L)
        val longMovie = TvItem(id = "m-long", title = "Long", runtimeTicks = 50L * 60L * 10_000_000L)
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(items = listOf(shortMovie, longMovie), totalRecordCount = 2, startIndex = 0)
        )
        val viewModel = createViewModel()
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.allState.items.size)

        viewModel.setDurationFilter(DurationFilter.SHORT)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.allState.items.size)
        assertEquals("m-short", viewModel.uiState.value.allState.items.first().id)

        viewModel.setDurationFilter(DurationFilter.ALL)
        advanceUntilIdle()
        assertNull(fakeLibraryRepository.lastQuality)

        val requestsBefore = fakeLibraryRepository.itemsRequestCount
        viewModel.setQualityFilter(QualityTier.HIGH)
        advanceUntilIdle()
        assertEquals("high", fakeLibraryRepository.lastQuality)
        assertEquals(requestsBefore + 1, fakeLibraryRepository.itemsRequestCount)
        assertEquals(2, viewModel.uiState.value.allState.items.size)

        viewModel.setQualityFilter(QualityTier.HIGH)
        advanceUntilIdle()
        assertEquals(requestsBefore + 1, fakeLibraryRepository.itemsRequestCount)
    }

    @Test
    fun `duration filter sends the whole range to the backend`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.setDurationFilter(DurationFilter.SHORT)
        advanceUntilIdle()
        // "<15m": every positive second below 15:00, so the sub-minute films the old lower bound
        // hid are back; only the upper bound is sent and it stops at 899, not the 900 MEDIUM edge.
        assertNull(fakeLibraryRepository.lastMinDuration)
        assertEquals(899, fakeLibraryRepository.lastMaxDuration)

        viewModel.setDurationFilter(DurationFilter.MEDIUM)
        advanceUntilIdle()
        // "15–60m": 900 through 60:59 (3659). The whole 60th minute is MEDIUM, so the window ends at
        // 3659 and does not overlap LONG's floor of 3660.
        assertEquals(900, fakeLibraryRepository.lastMinDuration)
        assertEquals(3659, fakeLibraryRepository.lastMaxDuration)

        viewModel.setDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()
        // "60m+" begins at 61:00, matching the label predicate and Desktop's "over 60".
        assertEquals(3660, fakeLibraryRepository.lastMinDuration)
        assertNull(fakeLibraryRepository.lastMaxDuration)
    }

    @Test
    fun `library filters survive a process death through the saved state handle`() = runTest(testDispatcher) {
        val handle = SavedStateHandle()
        val viewModel = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()

        viewModel.setDurationFilter(DurationFilter.SHORT)
        viewModel.setQualityFilter(QualityTier.HIGH)
        viewModel.toggleFavoritesOnly()
        viewModel.selectAlphabetLetter('A')
        viewModel.selectTab(LibraryTab.ACTORS)
        advanceUntilIdle()

        val restored = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()

        val state = restored.uiState.value
        assertEquals(DurationFilter.SHORT, state.allState.durationFilter)
        assertEquals(QualityTier.HIGH, state.allState.quality)
        assertTrue(state.allState.favoritesOnly)
        assertEquals(LibraryTab.ACTORS, state.selectedTab)
        assertEquals('A', state.actorsState.selectedLetter)
    }

    @Test
    fun `restoring RANDOM tab on init loads random items`() = runTest(testDispatcher) {
        val handle = SavedStateHandle()
        val initial = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()
        initial.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()

        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(listOf(sampleMovie1), totalRecordCount = 1, startIndex = 0)
        )

        val restored = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()

        assertEquals(LibraryTab.RANDOM, restored.uiState.value.selectedTab)
        assertEquals(listOf(sampleMovie1.id), restored.uiState.value.randomState.items.map { it.id })
    }

    @Test
    fun `excludedTags updates randomState items from rawItems`() = runTest(testDispatcher) {
        val taggedItem = sampleMovie1.copy(id = "tagged", tags = listOf("blocked"))
        val cleanItem = sampleMovie1.copy(id = "clean", tags = listOf("ok"))
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(listOf(taggedItem, cleanItem), totalRecordCount = 2, startIndex = 0)
        )
        val excludedTagsFlow = MutableStateFlow(emptySet<String>())
        val settings = mockk<SettingsDataStore>(relaxed = true)
        every { settings.excludedTags } returns excludedTagsFlow
        every { settings.resolverBaseUrl } returns flowOf("")
        every { settings.channelSortMode } returns flowOf(ChannelSortMode.entries.first())
        every { settings.hiddenChannelIds } returns flowOf(emptySet())

        val viewModel = createViewModel(settingsDataStore = settings)
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.randomState.items.size)

        excludedTagsFlow.value = setOf("blocked")
        advanceUntilIdle()
        assertEquals(listOf("clean"), viewModel.uiState.value.randomState.items.map { it.id })

        excludedTagsFlow.value = emptySet()
        advanceUntilIdle()
        assertEquals(setOf("tagged", "clean"), viewModel.uiState.value.randomState.items.map { it.id }.toSet())
    }

    @Test
    fun `onSurpriseMeClicked forwards non-UUID performerId to repository`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.selectPerformer(TvPerson(id = "performer-slug-99", name = "Performer"))
        advanceUntilIdle()
        fakeLibraryRepository.randomResult = Result.success(sampleMovie1)
        viewModel.onSurpriseMeClicked()
        advanceUntilIdle()

        assertEquals("performer-slug-99", fakeLibraryRepository.randomPerformerId)
    }

    @Test
    fun `refreshVisible refreshes the loaded range in place and bumps artwork revision`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()
        val requestsBefore = fakeLibraryRepository.itemsRequestCount
        val revisionBefore = viewModel.uiState.value.catalogRevision

        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(
                items = listOf(sampleMovie1.copy(title = "Corrected title")),
                totalRecordCount = 10,
                startIndex = 0
            )
        )
        viewModel.refreshVisible()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(requestsBefore + 1, fakeLibraryRepository.itemsRequestCount)
        assertEquals(0, fakeLibraryRepository.requestedStartIndexes.last())
        assertEquals("Corrected title", state.allState.items.first().title)
        assertEquals(10, state.allState.totalCount)
        assertTrue(state.allState.hasMore)
        assertFalse(state.allState.isLoading)
        assertEquals(revisionBefore + 1L, state.catalogRevision)
    }

    @Test
    fun `refreshLoaded refills a window longer than one page without cutting it to the cap`() = runTest(testDispatcher) {
        // A 150-record window over a 1000-record catalogue: a 100-record page, then a 50-record append.
        val page0 = (0 until 100).map { TvItem(id = "m-$it", title = "Movie $it") }
        val page1 = (100 until 150).map { TvItem(id = "m-$it", title = "Movie $it") }
        fakeLibraryRepository.itemsPages = mapOf(
            0 to Result.success(TvItemsPage(page0, totalRecordCount = 1000, startIndex = 0)),
            100 to Result.success(TvItemsPage(page1, totalRecordCount = 1000, startIndex = 100))
        )
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.loadAllItems(reset = false)
        advanceUntilIdle()
        assertEquals(150, viewModel.uiState.value.allState.rawItems.size)

        val requestsBefore = fakeLibraryRepository.itemsRequestCount
        val startsBefore = fakeLibraryRepository.requestedStartIndexes.size
        viewModel.refreshVisible()
        advanceUntilIdle()

        val refreshed = viewModel.uiState.value.allState
        val refreshStarts = fakeLibraryRepository.requestedStartIndexes.drop(startsBefore)
        // Two paged requests refill the whole loaded 150 (a 100 page then a 50 page); the old single
        // request capped at 100 truncated the list. Every offset stays inside the loaded window, so
        // the refresh never walks the 1000-record catalogue.
        assertEquals(listOf(0, 100), refreshStarts)
        assertEquals(requestsBefore + 2, fakeLibraryRepository.itemsRequestCount)
        assertTrue(refreshStarts.all { it < 150 })
        assertEquals(150, refreshed.rawItems.size)
        assertEquals(150, refreshed.items.size)
        assertEquals(1000, refreshed.totalCount)
        assertTrue(refreshed.hasMore)
    }

    @Test
    fun `a refresh request that fails leaves the loaded window in place`() = runTest(testDispatcher) {
        val page0 = (0 until 100).map { TvItem(id = "m-$it", title = "Movie $it") }
        fakeLibraryRepository.itemsPages = mapOf(
            0 to Result.success(TvItemsPage(page0, totalRecordCount = 1000, startIndex = 0))
        )
        val viewModel = createViewModel()
        advanceUntilIdle()
        assertEquals(100, viewModel.uiState.value.allState.rawItems.size)

        // The refresh fails on its first request; the visible list must survive instead of being emptied.
        fakeLibraryRepository.itemsPages = mapOf(0 to Result.failure(IllegalStateException("boom")))
        viewModel.refreshVisible()
        advanceUntilIdle()

        val refreshed = viewModel.uiState.value.allState
        assertEquals(100, refreshed.rawItems.size)
        assertEquals(100, refreshed.items.size)
        assertFalse(refreshed.isLoading)
    }

    @Test
    fun `re-entering the random tab keeps the loaded sample instead of drawing again`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()
        val requestsAfterOpen = fakeLibraryRepository.randomRequests
        assertTrue("opening the tab must draw", requestsAfterOpen > 0)
        assertEquals(listOf(sampleMovie1.id, sampleMovie2.id), viewModel.uiState.value.randomState.items.map { it.id })

        viewModel.selectTab(LibraryTab.ACTORS)
        advanceUntilIdle()
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()

        // Visiting another tab is not a conscious refresh: the promised walk and its position stay.
        assertEquals(requestsAfterOpen, fakeLibraryRepository.randomRequests)
        assertEquals(listOf(sampleMovie1.id, sampleMovie2.id), viewModel.uiState.value.randomState.items.map { it.id })
    }

    @Test
    fun `hiding a film re-walks the same seed instead of drawing a new sample`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()
        val seed = fakeLibraryRepository.randomSeeds.first()
        assertNotNull(seed)
        assertEquals("one walk is one seed", listOf(seed), fakeLibraryRepository.randomSeeds.distinct())
        val requestsBeforeHide = fakeLibraryRepository.randomRequests

        fakeLibraryRepository.setVideoHidden(sampleMovie1.id, hidden = true)
        advanceUntilIdle()

        assertTrue("the removed slot has to be refilled", fakeLibraryRepository.randomRequests > requestsBeforeHide)
        assertEquals(seed, fakeLibraryRepository.randomSeeds.last())
        // The client owns the ordering, so a catalogue edit must not make the server mint another one.
        assertTrue(fakeLibraryRepository.randomRefreshes.none { it })
    }

    @Test
    fun `onMovieClicked records lastSelectedItemId on RANDOM tab`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()

        viewModel.onMovieClicked(sampleMovie1)
        assertEquals(sampleMovie1.id, viewModel.uiState.value.randomState.lastSelectedItemId)
    }

    @Test
    fun `returning to RANDOM keeps a walk whose loaded pages are emptied by the labels`() = runTest(testDispatcher) {
        val hidden = listOf(
            sampleMovie1.copy(id = "tagged", tags = listOf("blocked")),
            sampleMovie2.copy(id = "tagged-2", tags = listOf("blocked"))
        )
        fakeLibraryRepository.itemsPageResult = Result.success(TvItemsPage(hidden, totalRecordCount = 5, startIndex = 0))
        val settings = mockk<SettingsDataStore>(relaxed = true)
        every { settings.excludedTags } returns MutableStateFlow(setOf("blocked"))
        every { settings.resolverBaseUrl } returns flowOf("")
        every { settings.channelSortMode } returns flowOf(ChannelSortMode.entries.first())
        every { settings.hiddenChannelIds } returns flowOf(emptySet())

        val viewModel = createViewModel(settingsDataStore = settings)
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()

        val walked = viewModel.uiState.value.randomState
        assertTrue("the walk has to have read records", walked.rawItems.isNotEmpty())
        assertTrue("the hidden labels empty every one of them", walked.items.isEmpty())
        val requests = fakeLibraryRepository.randomRequests
        val seeds = fakeLibraryRepository.randomSeeds.toList()

        viewModel.selectTab(LibraryTab.ACTORS)
        advanceUntilIdle()
        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()

        // An empty grid is not an empty walk: the seed and the offset are the order the tab promised,
        // so coming back has to restore the same position instead of drawing over it.
        assertEquals("re-entering the tab may not draw again", requests, fakeLibraryRepository.randomRequests)
        assertEquals(seeds, fakeLibraryRepository.randomSeeds.toList())
        assertEquals(listOf("tagged", "tagged-2"), viewModel.uiState.value.randomState.rawItems.map { it.id })
    }

    @Test
    fun `surprise me draws with the filters of the tab it was pressed on`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.selectTab(LibraryTab.RANDOM)
        advanceUntilIdle()
        viewModel.selectRandomGenre(TvCategory(id = "g-random", name = "RandomGenre"))
        advanceUntilIdle()
        // The All tab keeps its own selection while it is not visible; that one must not be drawn from.
        viewModel.selectGenre(TvCategory(id = "g-all", name = "AllGenre"))
        advanceUntilIdle()
        fakeLibraryRepository.randomResult = Result.success(sampleMovie1)

        viewModel.onSurpriseMeClicked()
        advanceUntilIdle()

        assertEquals(listOf("RandomGenre"), fakeLibraryRepository.randomGenres)
        assertEquals(1, fakeLibraryRepository.randomDraws)
    }

    @Test
    fun `surprise me does not draw from the hidden catalogue`() = runTest(testDispatcher) {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.toggleHiddenOnly()
        advanceUntilIdle()
        viewModel.onSurpriseMeClicked()
        advanceUntilIdle()

        // A surprise out of the visible library would put a film back on screen that was just hidden.
        assertEquals(0, fakeLibraryRepository.randomDraws)
    }

    private class FakeLibraryRepository : LibraryRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        var itemsPageResult: Result<TvItemsPage> = Result.success(TvItemsPage(emptyList(), 0, 0))
        var itemsPages: Map<Int, Result<TvItemsPage>> = emptyMap()
        val requestedStartIndexes: MutableList<Int> = mutableListOf()
        var genreRequestCount = 0
        var lastGenreIds: List<UUID> = emptyList()
        var lastFilters: Set<ItemFilter> = emptySet()
        var lastMinDuration: Int? = null
        var lastMaxDuration: Int? = null
        var lastQuality: String? = null
        var itemsRequestCount = 0
        var randomRequests = 0
        val randomSeeds = mutableListOf<String?>()
        val randomRefreshes = mutableListOf<Boolean>()
        var randomGenres: List<String> = emptyList()
        var randomExcludedTags: Set<String> = emptySet()
        var randomDraws = 0
        var randomFilters: Set<ItemFilter> = emptySet()
        var randomResult: Result<TvItem?> = Result.success(null)
        var randomPerformerId: String? = null

        override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> {
            genreRequestCount += 1
            return Result.success(emptyList())
        }

        override suspend fun getItems(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            sortBy: String,
            sortOrder: SortOrder,
            filters: Set<ItemFilter>,
            searchTerm: String?,
            genreIds: List<UUID>,
            studioIds: List<UUID>,
            personIds: List<UUID>,
            category: String?,
            tag: String?,
            studio: String?,
            performer: String?,
            performerId: String?,
            minDuration: Int?,
            maxDuration: Int?,
            quality: String?
        ): Result<TvItemsPage> {
            lastGenreIds = genreIds
            lastFilters = filters
            lastMinDuration = minDuration
            lastMaxDuration = maxDuration
            lastQuality = quality
            itemsRequestCount += 1
            requestedStartIndexes += startIndex
            return itemsPages[startIndex] ?: itemsPageResult
        }

        override suspend fun getRandomItemsPage(
            startIndex: Int,
            limit: Int,
            filters: Set<ItemFilter>,
            category: String?,
            studio: String?,
            performerId: String?,
            minDuration: Int?,
            maxDuration: Int?,
            quality: String?,
            seed: String?,
            refresh: Boolean
        ): Result<TvItemsPage> {
            lastFilters = filters
            lastMinDuration = minDuration
            lastMaxDuration = maxDuration
            lastQuality = quality
            itemsRequestCount += 1
            randomRequests += 1
            requestedStartIndexes += startIndex
            randomSeeds += seed
            randomRefreshes += refresh
            return itemsPages[startIndex] ?: itemsPageResult
        }

        override suspend fun getRandomItemFiltered(
            parentId: String?,
            excludeItemId: String?,
            filters: Set<ItemFilter>,
            genres: List<String>,
            studios: List<String>,
            performerId: String?,
            minDuration: Int?,
            maxDuration: Int?,
            quality: String?,
            excludedTags: Set<String>
        ): Result<TvItem?> {
            randomGenres = genres
            randomFilters = filters
            randomPerformerId = performerId
            randomExcludedTags = excludedTags
            randomDraws += 1
            return randomResult
        }
    }

    private class FakePersonRepository : PersonRepository(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)) {
        var personsResult: Result<List<TvPerson>> = Result.success(emptyList())

        override suspend fun getPersonsPage(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            searchTerm: String?,
            nameStartsWith: String?,
            photoOnly: Boolean,
            sort: String?,
            direction: String?
        ): Result<TvPersonPage> = personsResult.map { persons ->
            TvPersonPage(persons = persons, totalRecordCount = persons.size)
        }
    }

    private class FakeStudioRepository : StudioRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        var studiosResult: Result<List<TvStudio>> = Result.success(emptyList())

        override suspend fun getStudios(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            includeMovieCounts: Boolean
        ): Result<List<TvStudio>> = studiosResult
    }

    private class FakeChannelRepository : ChannelRepository(mockk(relaxed = true)) {
        var categoriesResult: Result<List<TvChannel>> = Result.success(emptyList())

        override suspend fun getCategories(): Result<List<TvChannel>> = categoriesResult
    }
}
