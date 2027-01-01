package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.TvItemsPage
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RandomTabControllerTest {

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
    fun `initial load requests seeded random page directly without probe`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + req.limit).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    seed = req.seed,
                    hasMore = true
                )
            )
        }

        controller().loadRandom(reset = true)
        advanceUntilIdle()

        assertEquals(listOf(0), repository.requestedOffsets)
        assertEquals(listOf(RANDOM_PAGE_SIZE), repository.requestedLimits)
        assertEquals(listOf("seed-1"), repository.requestedSeeds)
        assertEquals(listOf(false), repository.requestedRefresh)
        val randomState = state.value.randomState
        assertEquals(500, randomState.totalCount)
        assertEquals(RANDOM_PAGE_SIZE, randomState.items.size)
        assertEquals(RANDOM_PAGE_SIZE, randomState.nextStartIndex)
        assertTrue(randomState.hasMore)
    }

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
    fun `duplicates within and across pages are dropped and topped up to a full batch`() = runTest(dispatcher) {
        repository.page = { req ->
            val items = when (req.startIndex) {
                0 -> (0 until 20).map { movie("m-$it") } + (0 until 20).map { movie("m-$it") }
                40 -> (10 until 30).map { movie("m-$it") } + (30 until 50).map { movie("m-$it") }
                else -> (50 until 90).map { movie("m-$it") }
            }
            Result.success(
                TvItemsPage(
                    items = items,
                    totalRecordCount = 200,
                    startIndex = req.startIndex,
                    fetchedItemCount = 40,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()

        assertEquals(listOf(0, 40), repository.requestedOffsets)
        assertEquals(listOf("seed-1", "seed-1"), repository.requestedSeeds)
        val ids = state.value.randomState.items.map { it.id }
        assertEquals(50, ids.size)
        assertEquals(ids.distinct(), ids)
        assertEquals(80, state.value.randomState.nextStartIndex)
        assertTrue(state.value.randomState.hasMore)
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
    fun `excluded tags top up a short initial sample to full page size`() = runTest(dispatcher) {
        state.value = state.value.copy(
            randomState = state.value.randomState.copy(excludedTags = setOf("blocked"))
        )
        repository.page = { req ->
            val items = (req.startIndex until req.startIndex + 40).map { idx ->
                val tags = if (idx % 2 == 0) listOf("blocked") else listOf("ok")
                movie("m-$idx", tags = tags)
            }
            Result.success(
                TvItemsPage(
                    items = items,
                    totalRecordCount = 200,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        controller().loadRandom(reset = true)
        advanceUntilIdle()

        assertEquals(listOf(0, 40), repository.requestedOffsets)
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)
        assertEquals(80, state.value.randomState.rawItems.size)
        assertTrue(state.value.randomState.hasMore)
    }

    @Test
    fun `out of order reset response cannot overwrite newer shuffle state or seed`() = runTest(dispatcher) {
        val firstResponse = CompletableDeferred<Result<TvItemsPage>>()
        val secondResponse = CompletableDeferred<Result<TvItemsPage>>()
        var call = 0
        repository.page = {
            when (++call) {
                1 -> withContext(NonCancellable) { firstResponse.await() }

                2 -> secondResponse.await()

                else -> Result.success(
                    TvItemsPage(
                        items = (40 until 80).map { movie("s2-$it") },
                        totalRecordCount = 120,
                        startIndex = 40,
                        seed = "seed-2"
                    )
                )
            }
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        dispatcher.scheduler.runCurrent()

        controller.shuffle()
        dispatcher.scheduler.runCurrent()

        // Newer shuffle finishes first.
        secondResponse.complete(
            Result.success(
                TvItemsPage(
                    items = (0 until 40).map { movie("s2-$it") },
                    totalRecordCount = 120,
                    startIndex = 0,
                    seed = "seed-2"
                )
            )
        )
        advanceUntilIdle()

        // Stale initial request resolves late.
        firstResponse.complete(
            Result.success(
                TvItemsPage(
                    items = (0 until 40).map { movie("s1-$it") },
                    totalRecordCount = 120,
                    startIndex = 0,
                    seed = "seed-1"
                )
            )
        )
        advanceUntilIdle()

        assertTrue(state.value.randomState.items.all { it.id.startsWith("s2-") })

        // Subsequent pagination continues with seed-2, not stale seed-1.
        controller.loadRandom(reset = false)
        advanceUntilIdle()
        assertEquals("seed-2", repository.requestedSeeds.last())
        assertEquals(40, repository.requestedOffsets.last())
        assertEquals(80, state.value.randomState.items.size)
    }

    @Test
    fun `out of order pagination response cannot leak into newer shuffle`() = runTest(dispatcher) {
        val stalePage2 = CompletableDeferred<Result<TvItemsPage>>()
        val shufflePage1 = CompletableDeferred<Result<TvItemsPage>>()
        var call = 0
        repository.page = { req ->
            when (++call) {
                1 -> Result.success(
                    TvItemsPage(
                        items = (0 until 40).map { movie("old-$it") },
                        totalRecordCount = 120,
                        startIndex = 0,
                        seed = "old-seed"
                    )
                )

                2 -> withContext(NonCancellable) { stalePage2.await() }

                3 -> shufflePage1.await()

                else -> Result.success(
                    TvItemsPage(
                        items = (req.startIndex until req.startIndex + 40).map { movie("new-$it") },
                        totalRecordCount = 120,
                        startIndex = req.startIndex,
                        seed = req.seed
                    )
                )
            }
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()

        controller.loadRandom(reset = false)
        dispatcher.scheduler.runCurrent()

        controller.shuffle()
        dispatcher.scheduler.runCurrent()

        shufflePage1.complete(
            Result.success(
                TvItemsPage(
                    items = (0 until 40).map { movie("new-$it") },
                    totalRecordCount = 120,
                    startIndex = 0,
                    seed = "new-seed"
                )
            )
        )
        advanceUntilIdle()

        stalePage2.complete(
            Result.success(
                TvItemsPage(
                    items = (40 until 80).map { movie("old-$it") },
                    totalRecordCount = 120,
                    startIndex = 40,
                    seed = "old-seed"
                )
            )
        )
        advanceUntilIdle()

        val ids = state.value.randomState.items.map { it.id }
        assertEquals(40, ids.size)
        assertTrue(ids.all { it.startsWith("new-") })
        assertEquals(40, state.value.randomState.nextStartIndex)
    }

    @Test
    fun `double loadRandom false before coroutine runs sends only one request`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + 40).map { movie("m-$it") },
                    totalRecordCount = 160,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()

        controller.loadRandom(reset = false)
        controller.loadRandom(reset = false)
        advanceUntilIdle()

        assertEquals(listOf(0, 40), repository.requestedOffsets)
        assertEquals(80, state.value.randomState.items.size)
    }

    @Test
    fun `cancel ignores late response`() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<TvItemsPage>>()
        repository.page = { withContext(NonCancellable) { pending.await() } }
        val controller = controller()
        controller.loadRandom(reset = true)
        dispatcher.scheduler.runCurrent()

        controller.cancel()
        pending.complete(
            Result.success(
                TvItemsPage(
                    items = (0 until 10).map { movie("stale-$it") },
                    totalRecordCount = 10,
                    startIndex = 0
                )
            )
        )
        advanceUntilIdle()

        assertTrue(state.value.randomState.items.isEmpty())
    }

    @Test
    fun `filters travel to the server and reload from offset zero`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(TvItemsPage((0 until 10).map { movie("m-$it") }, 10, req.startIndex))
        }
        val controller = controller()
        controller.toggleFavoritesOnly()
        advanceUntilIdle()
        controller.setQuality(QualityTier.HIGH)
        advanceUntilIdle()
        controller.selectGenre(TvCategory(id = "g-1", name = "Action"))
        advanceUntilIdle()
        controller.selectStudio(TvStudio(id = "s-1", name = "StudioA"))
        advanceUntilIdle()
        controller.selectPerformer(TvPerson(id = "p-1", name = "PerformerA"))
        advanceUntilIdle()

        assertTrue(ItemFilter.IS_FAVORITE in repository.lastFilters)
        assertEquals("high", repository.lastQuality)
        assertEquals("Action", repository.lastCategory)
        assertEquals("StudioA", repository.lastStudio)
        assertEquals("p-1", repository.lastPerformerId)
        assertEquals(0, repository.requestedOffsets.last())
    }

    @Test
    fun `duration bucket is sent as a server window instead of filtering a sample locally`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(TvItemsPage((0 until 10).map { movie("m-$it") }, 10, req.startIndex))
        }
        controller().setDurationFilter(DurationFilter.SHORT)
        advanceUntilIdle()

        assertEquals(null, repository.lastMinDuration)
        assertEquals(15 * 60 - 1, repository.lastMaxDuration)
        assertEquals(listOf(RANDOM_PAGE_SIZE), repository.requestedLimits)
    }

    @Test
    fun `load more walks the seed until the catalogue is exhausted`() = runTest(dispatcher) {
        repository.page = { req ->
            val remaining = (50 - req.startIndex).coerceAtLeast(0)
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + minOf(remaining, RANDOM_PAGE_SIZE))
                        .map { movie("m-$it") },
                    totalRecordCount = 50,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)
        assertTrue(state.value.randomState.hasMore)

        controller.loadRandom(reset = false)
        advanceUntilIdle()

        assertEquals(listOf(0, RANDOM_PAGE_SIZE), repository.requestedOffsets)
        assertEquals(50, state.value.randomState.items.size)
        assertEquals(50, state.value.randomState.nextStartIndex)
        assertFalse(state.value.randomState.hasMore)
    }

    @Test
    fun `empty server response stops load more immediately`() = runTest(dispatcher) {
        repository.page = { req -> Result.success(TvItemsPage(emptyList(), 0, req.startIndex)) }
        controller().loadRandom(reset = true)
        advanceUntilIdle()

        assertEquals(1, repository.requestedOffsets.size)
        assertFalse(state.value.randomState.hasMore)
    }

    @Test
    fun `small catalogue under page size does not offer load more`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(TvItemsPage((0 until 25).map { movie("m-$it") }, 25, req.startIndex))
        }

        controller().loadRandom(reset = true)
        advanceUntilIdle()

        assertEquals(25, state.value.randomState.items.size)
        assertFalse(state.value.randomState.hasMore)
    }

    @Test
    fun `repeated duplicate samples stop the batch but keep the walk open`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (0 until RANDOM_PAGE_SIZE).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    fetchedItemCount = RANDOM_PAGE_SIZE,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()
        assertTrue(state.value.randomState.hasMore)

        controller.loadRandom(reset = false)
        advanceUntilIdle()

        assertEquals(1 + RANDOM_MAX_EMPTY_SAMPLES, repository.requestedOffsets.size)
        assertEquals(RANDOM_PAGE_SIZE, state.value.randomState.items.size)
        // The catalogue still has records behind the offset, so the tab must not give up on it.
        assertTrue(state.value.randomState.hasMore)
        // Every duplicate window is still walked past, so the next batch continues behind them.
        assertEquals((1 + RANDOM_MAX_EMPTY_SAMPLES) * RANDOM_PAGE_SIZE, state.value.randomState.nextStartIndex)

        controller.loadRandom(reset = false)
        advanceUntilIdle()
        assertEquals(1 + 2 * RANDOM_MAX_EMPTY_SAMPLES, repository.requestedOffsets.size)
        assertTrue(repository.requestedOffsets.all { it % RANDOM_PAGE_SIZE == 0 })
    }

    @Test
    fun `rawItems preserves items filtered out by unwatchedOnly`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = listOf(movie("m-1", played = true), movie("m-2", played = false)),
                    totalRecordCount = 2,
                    startIndex = req.startIndex
                )
            )
        }
        val controller = controller()
        controller.toggleUnwatchedOnly()
        advanceUntilIdle()

        val randomState = state.value.randomState
        assertEquals(listOf("m-2"), randomState.items.map { it.id })
        assertEquals(setOf("m-1", "m-2"), randomState.rawItems.map { it.id }.toSet())
    }

    @Test
    fun `filtered-out initial sample retries up to max empty samples with one seed`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = emptyList(),
                    totalRecordCount = 100,
                    startIndex = req.startIndex,
                    fetchedItemCount = 2,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.toggleUnwatchedOnly()
        advanceUntilIdle()

        val randomState = state.value.randomState
        assertTrue(randomState.items.isEmpty())
        assertTrue(randomState.hasMore)
        assertEquals(RANDOM_MAX_EMPTY_SAMPLES, repository.requestedOffsets.size)
        assertEquals(List(RANDOM_MAX_EMPTY_SAMPLES) { "seed-1" }, repository.requestedSeeds)
    }

    @Test
    fun `failure on first request surfaces error and keeps tab usable`() = runTest(dispatcher) {
        repository.page = { Result.failure(IllegalStateException("boom")) }
        controller().loadRandom(reset = true)
        advanceUntilIdle()

        val randomState = state.value.randomState
        assertFalse(randomState.isLoading)
        assertTrue(randomState.errorMessage != null)
    }

    @Test
    fun `failure on refill keeps already fetched items and reports the error`() = runTest(dispatcher) {
        repository.page = { req ->
            if (req.startIndex == 0) {
                Result.success(
                    TvItemsPage(
                        items = (0 until 20).map { movie("m-$it") },
                        totalRecordCount = 100,
                        startIndex = 0,
                        fetchedItemCount = 40,
                        seed = req.seed
                    )
                )
            } else {
                Result.failure(IllegalStateException("transient"))
            }
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()

        val randomState = state.value.randomState
        assertEquals(20, randomState.items.size)
        assertEquals(40, randomState.nextStartIndex)
        assertTrue(randomState.hasMore)
        assertFalse(randomState.isLoading)
        // The short page has to be visible as a problem, not pass for a complete sample.
        assertTrue(randomState.errorMessage != null)

        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (40 until 80).map { movie("m-$it") },
                    totalRecordCount = 100,
                    startIndex = req.startIndex,
                    fetchedItemCount = 40,
                    seed = req.seed
                )
            )
        }
        controller.loadRandom(reset = false)
        advanceUntilIdle()

        val resumed = state.value.randomState
        assertEquals(null, resumed.errorMessage)
        assertEquals(60, resumed.items.size)
        assertTrue(resumed.hasMore)
        // The retry continues the walk it was on: a new seed would reorder the offsets and show films
        // the viewer already saw, so every request of one session stays on the seed it opened with.
        assertEquals(List(3) { "seed-1" }, repository.requestedSeeds)
        assertEquals(listOf(0, 40, 40), repository.requestedOffsets)
    }

    @Test
    fun `failure on a later batch keeps previous items instead of blanking the tab`() = runTest(dispatcher) {
        repository.page = { req ->
            Result.success(
                TvItemsPage(
                    items = (req.startIndex until req.startIndex + RANDOM_PAGE_SIZE).map { movie("m-$it") },
                    totalRecordCount = 500,
                    startIndex = req.startIndex,
                    seed = req.seed
                )
            )
        }
        val controller = controller()
        controller.loadRandom(reset = true)
        advanceUntilIdle()

        repository.page = { Result.failure(IllegalStateException("offline")) }
        controller.loadRandom(reset = false)
        advanceUntilIdle()

        val randomState = state.value.randomState
        assertEquals(RANDOM_PAGE_SIZE, randomState.items.size)
        assertTrue(randomState.errorMessage != null)
        assertTrue(randomState.hasMore)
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

    private data class RecordedRequest(
        val startIndex: Int,
        val limit: Int,
        val filters: Set<ItemFilter>,
        val category: String?,
        val studio: String?,
        val performerId: String?,
        val minDuration: Int?,
        val maxDuration: Int?,
        val quality: String?,
        val seed: String?,
        val refresh: Boolean
    )

    private class RecordingLibraryRepository :
        LibraryRepository(
            mockk<AdultHubClientManager>(relaxed = true),
            mockk(relaxed = true)
        ) {
        var page: (suspend (RecordedRequest) -> Result<TvItemsPage>)? = null
        val requestedOffsets = mutableListOf<Int>()
        val requestedLimits = mutableListOf<Int>()
        val requestedSeeds = mutableListOf<String?>()
        val requestedRefresh = mutableListOf<Boolean>()
        var lastFilters: Set<ItemFilter> = emptySet()
        var lastCategory: String? = null
        var lastStudio: String? = null
        var lastPerformerId: String? = null
        var lastMinDuration: Int? = null
        var lastMaxDuration: Int? = null
        var lastQuality: String? = null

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
            val req = RecordedRequest(
                startIndex = startIndex,
                limit = limit,
                filters = filters,
                category = category,
                studio = studio,
                performerId = performerId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = quality,
                seed = seed,
                refresh = refresh
            )
            requestedOffsets += startIndex
            requestedLimits += limit
            requestedSeeds += seed
            requestedRefresh += refresh
            lastFilters = filters
            lastCategory = category
            lastStudio = studio
            lastPerformerId = performerId
            lastMinDuration = minDuration
            lastMaxDuration = maxDuration
            lastQuality = quality
            return page?.invoke(req) ?: Result.success(TvItemsPage(emptyList(), 0, startIndex))
        }
    }
}
