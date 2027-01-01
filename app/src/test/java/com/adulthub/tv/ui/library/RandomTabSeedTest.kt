package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.TvItemsPage
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the seed of a random walk owes the viewer: pagination keeps it, a conscious shuffle replaces
 * it, a catalogue edit that lands while the first page is still on its way re-uses it, and an option
 * that was already active is not a new choice at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RandomTabSeedTest {

    private val dispatcher = StandardTestDispatcher()
    private val repository = RecordingLibraryRepository()
    private val context: Application = mockk(relaxed = true)
    private val state = MutableStateFlow(LibraryUiState())
    private var seedCounter = 0

    private fun controller(
        seedFactory: () -> String = { "seed-${++seedCounter}" }
    ) = RandomTabController(
        scope = CoroutineScope(dispatcher),
        uiState = state,
        libraryRepository = repository,
        context = context,
        seedFactory = seedFactory
    )

    private fun movie(
        id: String,
        genres: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        played: Boolean = false
    ) = TvItem(
        id = id,
        title = id,
        genres = genres,
        tags = tags,
        isPlayed = played
    )

    @Test
    fun `pagination keeps server seed stable even if later page returns different seed`() = runTest(dispatcher) {
        repository.page = { req ->
            val returnedSeed = when (req.startIndex) {
                0 -> "server-seed-alpha"
                else -> "server-seed-drift"
            }
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("m-$it") },
                    totalRecordCount = 120,
                    startIndex = req.startIndex,
                    seed = returnedSeed,
                    hasMore = req.startIndex + req.limit < 120
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        controller.loadRandom(reset = false)
        advanceUntilIdle()
        controller.loadRandom(reset = false)
        advanceUntilIdle()

        assertEquals(listOf(0, 40, 80), repository.requestedOffsets)
        assertEquals(
            listOf("seed-1", "server-seed-alpha", "server-seed-alpha"),
            repository.requestedSeeds
        )
        assertEquals(listOf(false, false, false), repository.requestedRefresh)
        val ids = state.value.randomState.items.map { it.id }
        assertEquals(120, ids.size)
        assertEquals(ids.distinct(), ids)
        assertFalse(state.value.randomState.hasMore)
    }

    @Test
    fun `shuffle starts a new session with fresh seed refresh true and clears previous items`() = runTest(dispatcher) {
        repository.page = { req ->
            val prefix = if (req.refresh) "fresh" else "old"
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("$prefix-$it") },
                    totalRecordCount = 120,
                    startIndex = req.startIndex,
                    seed = req.seed,
                    hasMore = true
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        val firstSeed = repository.requestedSeeds.last()

        controller.shuffle()
        advanceUntilIdle()

        val shuffleSeed = repository.requestedSeeds.last()
        assertNotEquals(firstSeed, shuffleSeed)
        assertEquals(0, repository.requestedOffsets.last())
        assertEquals(true, repository.requestedRefresh.last())
        val ids = state.value.randomState.items.map { it.id }
        assertEquals(RANDOM_PAGE_SIZE, ids.size)
        assertTrue(ids.all { it.startsWith("fresh-") })
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.nextStartIndex)
    }

    @Test
    fun `shuffle refill sends refresh only on the first request with the same seed`() = runTest(dispatcher) {
        repository.page = { req ->
            val items = if (req.startIndex == 0) {
                (0 until 15).map { movie("a-$it") }
            } else {
                (15 until 45).map { movie("a-$it") }
            }
            Result.success(
                TvItemsPage(
                    items = items,
                    totalRecordCount = 100,
                    startIndex = req.startIndex,
                    fetchedItemCount = 40,
                    seed = "srv-shuffle"
                )
            )
        }
        controller().shuffle()
        advanceUntilIdle()

        assertEquals(listOf(0, 40), repository.requestedOffsets)
        assertEquals(listOf(true, false), repository.requestedRefresh)
        assertEquals(listOf("seed-1", "srv-shuffle"), repository.requestedSeeds)
        assertEquals(45, state.value.randomState.items.size)
    }

    @Test
    fun `reset with keepSeed replays the previous seed while a plain reset draws a new one`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        assertEquals(listOf("seed-1"), repository.requestedSeeds)
        assertEquals(listOf(false), repository.requestedRefresh)

        // Hiding a film edits the catalogue, it is not a conscious refresh, so the promised order
        // is re-walked from the start with the seed the tab already has.
        controller.loadRandom(reset = true, keepSeed = true)
        advanceUntilIdle()
        assertEquals(listOf("seed-1", "seed-1"), repository.requestedSeeds)
        assertEquals(listOf(0, 0), repository.requestedOffsets)
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)

        controller.loadRandom(reset = true)
        advanceUntilIdle()
        assertEquals("seed-2", repository.requestedSeeds.last())
    }

    @Test
    fun `a catalogue edit that lands during the first page keeps that page seed`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        // Nothing has run yet: the first page of the walk is still queued when the reload arrives.
        controller.loadRandom(reset = true)
        controller.loadRandom(reset = true, keepSeed = true)
        advanceUntilIdle()

        // The walk is already promised under "seed-1", so the edit has to re-walk that ordering instead
        // of drawing a second one that would reshuffle the positions the tab just reported.
        assertEquals(listOf("seed-1"), repository.requestedSeeds)
        assertEquals(listOf(0), repository.requestedOffsets)
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)
    }

    @Test
    fun `confirming the option that is already active does not draw a new sample`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        controller.selectGenre(TvCategory(id = "g-1", name = "Drama"))
        advanceUntilIdle()
        val requests = repository.requestedOffsets.size
        val seed = repository.requestedSeeds.last()

        // Re-selecting what is already chosen is not a filter change: the promised order and the
        // position in it stay, and pressing the same option may not reshuffle the grid.
        controller.selectGenre(TvCategory(id = "g-1", name = "Drama"))
        controller.selectStudio(null)
        controller.setQuality(state.value.randomState.quality)
        advanceUntilIdle()

        assertEquals(requests, repository.requestedOffsets.size)
        assertEquals(seed, repository.requestedSeeds.last())
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)

        controller.selectGenre(TvCategory(id = "g-2", name = "Comedy"))
        advanceUntilIdle()

        // A real change still redraws, because the previous order is no longer over this set.
        assertTrue(repository.requestedOffsets.size > requests)
        assertNotEquals(seed, repository.requestedSeeds.last())
    }
}
