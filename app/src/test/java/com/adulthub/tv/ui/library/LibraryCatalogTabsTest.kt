package com.adulthub.tv.ui.library

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.StudioRepository
import com.adulthub.tv.data.repository.TvItemsPage
import com.adulthub.tv.data.repository.TvPersonPage
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryCatalogTabsTest {

    private val testDispatcher = StandardTestDispatcher()
    private val createdViewModels = mutableListOf<LibraryViewModel>()

    private val fakeLibraryRepository = FakeLibraryRepository()
    private val fakePersonRepository = FakePersonRepository()
    private val fakeStudioRepository = FakeStudioRepository()
    private val channelRepository: ChannelRepository = mockk(relaxed = true)
    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val context: Application = mockk(relaxed = true)

    private val sampleMovie1 = TvItem(id = "movie-1", title = "Alpha Movie", isFavorite = true)
    private val personA = TvPerson(id = "p-1", name = "Angela White", primaryImageTag = "tag-1")
    private val personB = TvPerson(id = "p-2", name = "Blake Blossom", primaryImageTag = null)
    private val sampleStudio = TvStudio(id = "s-1", name = "Brazzers", movieCount = 50)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeLibraryRepository.itemsPageResult = Result.success(
            TvItemsPage(items = listOf(sampleMovie1), totalRecordCount = 1, startIndex = 0)
        )
        fakePersonRepository.personsResult = Result.success(listOf(personA, personB))
        fakeStudioRepository.studiosResult = Result.success(listOf(sampleStudio))
        fakeStudioRepository.studioMoviesResult = Result.success(listOf(sampleMovie1))
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun createViewModel() = LibraryViewModel(
        libraryRepository = fakeLibraryRepository,
        personRepository = fakePersonRepository,
        studioRepository = fakeStudioRepository,
        channelRepository = channelRepository,
        clientManager = clientManager,
        context = context
    ).also { createdViewModels += it }

    @Test
    fun `actor filtering by alphabet letter and photo works correctly`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        viewModel.selectTab(LibraryTab.ACTORS)
        advanceUntilIdle()

        // Filter by 'A'
        viewModel.selectAlphabetLetter('A')
        assertEquals(1, viewModel.uiState.value.actorsState.filteredPersons.size)
        assertEquals("Angela White", viewModel.uiState.value.actorsState.filteredPersons.first().name)

        // Toggling 'A' again resets to all
        viewModel.selectAlphabetLetter('A')
        assertEquals(2, viewModel.uiState.value.actorsState.filteredPersons.size)

        // Filter only with photo
        viewModel.toggleOnlyWithPhoto()
        assertEquals(1, viewModel.uiState.value.actorsState.filteredPersons.size)
        assertEquals("Angela White", viewModel.uiState.value.actorsState.filteredPersons.first().name)
    }

    @Test
    fun `selectStudio loads studio movies`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        viewModel.selectTab(LibraryTab.STUDIOS)
        advanceUntilIdle()

        viewModel.selectStudio(sampleStudio)
        advanceUntilIdle()

        val studioState = viewModel.uiState.value.studiosState
        assertEquals(sampleStudio, studioState.selectedStudio)
        assertEquals(1, studioState.studioMovies.size)
        assertEquals("movie-1", studioState.studioMovies.first().id)
    }

    @Test
    fun `selectCategory loads first page and supports pagination`() = runTest(testDispatcher) {
        val category = TvCategory(id = "cat-1", name = "POV", movieCount = 100)
        val catMovie1 = TvItem(id = "cm-1", title = "Category Movie 1")
        val catMovie2 = TvItem(id = "cm-2", title = "Category Movie 2")
        val catMovie3 = TvItem(id = "cm-3", title = "Category Movie 3")

        fakeLibraryRepository.genreMoviesPageResult = Result.success(
            TvItemsPage(items = listOf(catMovie1, catMovie2), totalRecordCount = 3, startIndex = 0)
        )

        val viewModel = createViewModel()

        viewModel.selectCategory(category)
        advanceUntilIdle()

        val stateFirstPage = viewModel.uiState.value.categoriesState
        assertEquals(category, stateFirstPage.selectedCategory)
        assertEquals(2, stateFirstPage.categoryMovies.size)
        assertEquals(3, stateFirstPage.totalCount)
        assertTrue(stateFirstPage.hasMoreCategoryMovies)
        assertFalse(stateFirstPage.isLoadingCategoryMovies)
        assertFalse(stateFirstPage.isLoadingMoreCategoryMovies)

        fakeLibraryRepository.genreMoviesPageResult = Result.success(
            TvItemsPage(items = listOf(catMovie3), totalRecordCount = 3, startIndex = 2)
        )

        viewModel.loadMoreCategoryMovies()
        advanceUntilIdle()

        val stateSecondPage = viewModel.uiState.value.categoriesState
        assertEquals(3, stateSecondPage.categoryMovies.size)
        assertEquals("cm-3", stateSecondPage.categoryMovies.last().id)
        assertFalse(stateSecondPage.hasMoreCategoryMovies)
        assertFalse(stateSecondPage.isLoadingMoreCategoryMovies)
    }

    @Test
    fun `category pagination advances by server records after removing duplicates`() = runTest(testDispatcher) {
        val category = TvCategory(id = "cat-duplicates", name = "Drama")
        val firstPage = listOf(
            TvItem(id = "same-a", title = "Same A", providerVideoId = "provider-1"),
            TvItem(id = "same-b", title = "Same B", providerVideoId = "provider-1")
        )
        fakeLibraryRepository.genreMoviesPageResult = Result.success(
            TvItemsPage(items = firstPage, totalRecordCount = 4, startIndex = 0)
        )
        val viewModel = createViewModel()

        viewModel.selectCategory(category)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.categoriesState.categoryMovies.size)

        fakeLibraryRepository.genreMoviesPageResult = Result.success(
            TvItemsPage(
                items = listOf(TvItem(id = "page-two", title = "Page Two"), TvItem(id = "page-three", title = "Page Three")),
                totalRecordCount = 4,
                startIndex = 2
            )
        )
        viewModel.loadMoreCategoryMovies()
        advanceUntilIdle()

        assertEquals(listOf(0, 2), fakeLibraryRepository.genreMoviesStartIndexes)
        assertEquals(3, viewModel.uiState.value.categoriesState.categoryMovies.size)
    }

    @Test
    fun `selectStudio supports pagination and load more`() = runTest(testDispatcher) {
        val stdMovie1 = TvItem(id = "sm-1", title = "Studio Movie 1")
        val stdMovie2 = TvItem(id = "sm-2", title = "Studio Movie 2")
        val stdMovie3 = TvItem(id = "sm-3", title = "Studio Movie 3")

        fakeStudioRepository.studioMoviesPageResult = Result.success(
            TvItemsPage(items = listOf(stdMovie1, stdMovie2), totalRecordCount = 3, startIndex = 0)
        )

        val viewModel = createViewModel()

        viewModel.selectStudio(sampleStudio)
        advanceUntilIdle()

        val stateFirstPage = viewModel.uiState.value.studiosState
        assertEquals(sampleStudio, stateFirstPage.selectedStudio)
        assertEquals(2, stateFirstPage.studioMovies.size)
        assertEquals(3, stateFirstPage.totalCount)
        assertTrue(stateFirstPage.hasMoreStudioMovies)
        assertFalse(stateFirstPage.isLoadingStudioMovies)
        assertFalse(stateFirstPage.isLoadingMoreStudioMovies)

        fakeStudioRepository.studioMoviesPageResult = Result.success(
            TvItemsPage(items = listOf(stdMovie3), totalRecordCount = 3, startIndex = 2)
        )

        viewModel.loadMoreStudioMovies()
        advanceUntilIdle()

        val stateSecondPage = viewModel.uiState.value.studiosState
        assertEquals(3, stateSecondPage.studioMovies.size)
        assertEquals("sm-3", stateSecondPage.studioMovies.last().id)
        assertFalse(stateSecondPage.hasMoreStudioMovies)
        assertFalse(stateSecondPage.isLoadingMoreStudioMovies)
    }

    private class FakeLibraryRepository : LibraryRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        var itemsPageResult: Result<TvItemsPage> = Result.success(TvItemsPage(emptyList(), 0, 0))
        var genreMoviesPageResult: Result<TvItemsPage>? = null
        var genreMoviesResult: Result<List<TvItem>> = Result.success(emptyList())
        val genreMoviesStartIndexes = mutableListOf<Int>()

        override suspend fun getItems(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            sortBy: String,
            sortOrder: com.adulthub.tv.data.model.SortOrder,
            filters: Set<com.adulthub.tv.data.model.ItemFilter>,
            searchTerm: String?,
            genreIds: List<java.util.UUID>,
            studioIds: List<java.util.UUID>,
            personIds: List<java.util.UUID>,
            category: String?,
            tag: String?,
            studio: String?,
            performer: String?,
            performerId: String?,
            minDuration: Int?,
            maxDuration: Int?,
            quality: String?
        ): Result<TvItemsPage> = itemsPageResult

        override suspend fun getGenreMovies(
            genreName: String,
            genreId: String?,
            parentId: String?,
            startIndex: Int,
            limit: Int
        ): Result<List<TvItem>> = genreMoviesResult

        override suspend fun getGenreMoviesPage(
            genreName: String,
            genreId: String?,
            parentId: String?,
            startIndex: Int,
            limit: Int
        ): Result<TvItemsPage> {
            genreMoviesStartIndexes += startIndex
            val pageRes = genreMoviesPageResult
            if (pageRes != null) return pageRes
            return genreMoviesResult.map { items ->
                val slice = items.drop(startIndex).take(limit)
                TvItemsPage(items = slice, totalRecordCount = items.size, startIndex = startIndex)
            }
        }
    }

    private class FakePersonRepository : PersonRepository(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)) {
        var personsResult: Result<List<TvPerson>> = Result.success(emptyList())

        override suspend fun getPersons(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            searchTerm: String?,
            nameStartsWith: String?
        ): Result<List<TvPerson>> = personsResult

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
            val page = persons.drop(startIndex).take(limit)
            TvPersonPage(persons = page, totalRecordCount = persons.size)
        }
    }

    private class FakeStudioRepository : StudioRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        var studiosResult: Result<List<TvStudio>> = Result.success(emptyList())
        var studioMoviesResult: Result<List<TvItem>> = Result.success(emptyList())
        var studioMoviesPageResult: Result<TvItemsPage>? = null

        override suspend fun getStudios(
            parentId: String?,
            startIndex: Int,
            limit: Int,
            includeMovieCounts: Boolean
        ): Result<List<TvStudio>> = studiosResult

        override suspend fun getStudioMovies(studioName: String, parentId: String?, startIndex: Int, limit: Int): Result<List<TvItem>> = studioMoviesResult

        override suspend fun getStudioMoviesPage(
            studioName: String,
            parentId: String?,
            startIndex: Int,
            limit: Int
        ): Result<TvItemsPage> {
            val pageResult = studioMoviesPageResult
            if (pageResult != null) return pageResult
            return studioMoviesResult.map { items ->
                val slice = items.drop(startIndex).take(limit)
                TvItemsPage(items = slice, totalRecordCount = items.size, startIndex = startIndex)
            }
        }
    }
}
