package com.adulthub.tv.ui.library

import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.repository.LibraryRepository
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The taxonomy lists feed the filter panels of both catalogue tabs, so they belong to the session
 * rather than to one walk through the items. An answer that comes back after the state was thrown
 * away (signing out) describes the previous account and may not repopulate the new one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AllItemsTabTaxonomyTest {

    private val dispatcher = StandardTestDispatcher()

    private class GatedGenresRepository : LibraryRepository(mockk(relaxed = true), mockk(relaxed = true)) {
        val gate = CompletableDeferred<Result<List<TvCategory>>>()

        override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> = gate.await()
    }

    private fun controller(repository: LibraryRepository, state: MutableStateFlow<LibraryUiState>) = AllItemsTabController(
        scope = CoroutineScope(dispatcher),
        uiState = state,
        navEvents = MutableSharedFlow(),
        libraryRepository = repository,
        personRepository = mockk(relaxed = true),
        studioRepository = mockk(relaxed = true),
        context = mockk(relaxed = true)
    )

    @Test
    fun `a taxonomy answer that lands after the state was thrown away does not repopulate it`() = runTest(dispatcher) {
        val repository = GatedGenresRepository()
        val uiState = MutableStateFlow(LibraryUiState())
        val controller = controller(repository, uiState)

        controller.loadGenresForFilter()
        advanceUntilIdle()
        assertTrue(uiState.value.allState.isLoadingGenres)

        // Signing out throws the state away while the request of the previous session is still running.
        controller.cancel()
        uiState.value = LibraryUiState()
        repository.gate.complete(Result.success(listOf(TvCategory(id = "g-1", name = "Action"))))
        advanceUntilIdle()

        assertTrue(uiState.value.allState.genres.isEmpty())
        assertTrue(uiState.value.randomState.genres.isEmpty())
        assertFalse(uiState.value.allState.areGenresLoaded)
        assertFalse(uiState.value.allState.isLoadingGenres)
        assertFalse(uiState.value.randomState.isLoadingGenres)
    }

    @Test
    fun `a taxonomy answer for the session that asked populates both filter panels`() = runTest(dispatcher) {
        val repository = GatedGenresRepository()
        val uiState = MutableStateFlow(LibraryUiState())
        val controller = controller(repository, uiState)

        controller.loadGenresForFilter()
        repository.gate.complete(Result.success(listOf(TvCategory(id = "g-2", name = "Drama"))))
        advanceUntilIdle()

        assertTrue(uiState.value.allState.areGenresLoaded)
        assertTrue(uiState.value.randomState.areGenresLoaded)
        assertFalse(uiState.value.allState.isLoadingGenres)
        assertFalse(uiState.value.randomState.isLoadingGenres)
    }
}
