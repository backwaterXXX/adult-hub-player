package com.adulthub.tv.ui.library

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.repository.ChannelCatalogPage
import com.adulthub.tv.data.repository.ChannelHistoryPage
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.StudioRepository
import com.adulthub.tv.data.repository.TvItemsPage
import com.adulthub.tv.data.resolver.VideoDto
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression coverage for the Channels grid while a duration filter or a duration sort is on.
 *
 * The synthetic store is several times larger than one history page and the film of interest sits
 * in the oldest messages, so a window that is filtered and sorted only after it was fetched can
 * never place it on the page the whole collection gives it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryChannelsCatalogPagingTest {

    private val testDispatcher = StandardTestDispatcher()
    private val createdViewModels = mutableListOf<LibraryViewModel>()

    private val libraryRepository: LibraryRepository = mockk(relaxed = true)
    private val personRepository: PersonRepository = mockk(relaxed = true)
    private val studioRepository: StudioRepository = mockk(relaxed = true)
    private val fakeRepository = FakeCatalogChannelRepository()
    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val context: Application = mockk(relaxed = true)

    private val channel = TvChannel(id = "1001", title = "Synthetic Channel", slug = "synthetic", url = "")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeRepository.categoriesResult = Result.success(listOf(channel))
        coEvery {
            libraryRepository.getItems(
                parentId = any(),
                startIndex = any(),
                limit = any(),
                sortBy = any(),
                sortOrder = any(),
                filters = any(),
                searchTerm = any(),
                genreIds = any(),
                studioIds = any(),
                personIds = any(),
                category = any(),
                tag = any(),
                studio = any(),
                performer = any(),
                performerId = any(),
                minDuration = any(),
                maxDuration = any(),
                quality = any()
            )
        } returns Result.success(TvItemsPage(items = emptyList(), totalRecordCount = 0, startIndex = 0))
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun createViewModel(settings: SettingsDataStore? = null) = LibraryViewModel(
        libraryRepository = libraryRepository,
        personRepository = personRepository,
        studioRepository = studioRepository,
        channelRepository = fakeRepository,
        clientManager = clientManager,
        settingsDataStore = settings,
        context = context
    ).also { createdViewModels += it }

    /**
     * Newest-first message history of 260 films, so six and a half history pages wide.
     * Message identifiers fall along the list, and the oldest message is the longest film.
     */
    private fun longStore(): List<VideoDto> = (0 until 260).map { index ->
        video(messageId = FIRST_MESSAGE_ID - index, durationSeconds = 3600 + index)
    }

    private fun video(messageId: Long, durationSeconds: Int, title: String = "Film $messageId"): VideoDto = VideoDto(
        id = "telegram:${channel.id}:$messageId:u",
        provider = "telegram",
        providerVideoId = ref(messageId),
        title = title,
        duration = durationSeconds.toDouble()
    )

    private fun ref(messageId: Long): String = "${channel.id}:$messageId:u"

    private fun channelsState() = createdViewModels.last().uiState.value.channelsState

    @Test
    fun `a duration sort pages the whole selection instead of the fetched window`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        // Plain entry still walks the newest-first history, which cannot reach the oldest film.
        assertEquals(40, channelsState().channelVideos.size)
        assertFalse(channelsState().serverOrderedVideos)
        assertEquals(0, fakeRepository.catalogRequests.size)

        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        advanceUntilIdle()

        val request = fakeRepository.catalogRequests.single()
        assertEquals(channel.id, request.channelId)
        assertEquals(0, request.offset)
        assertEquals(100, request.limit)
        assertEquals("duration", request.sort)
        assertEquals("desc", request.direction)
        assertNull(request.minDurationSeconds)
        assertNull(request.maxDurationSeconds)

        val visible = channelsState().channelVideos
        assertEquals(100, visible.size)
        // Longest-first over all 260 films puts the oldest message in the first row.
        assertEquals(ref(FIRST_MESSAGE_ID - 259), visible.first().providerVideoId)
        assertTrue(channelsState().serverOrderedVideos)
        assertEquals(100, channelsState().nextCatalogOffset)
        assertTrue(channelsState().hasMoreVideos)
        assertEquals(1, fakeRepository.historyRequests)
    }

    @Test
    fun `duration filter and duration sort together skip messages that cannot match`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()
        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        advanceUntilIdle()

        val request = fakeRepository.catalogRequests.last()
        // The "60+" label means more than sixty whole minutes, so 61:00 is the first second in.
        assertEquals(3660, request.minDurationSeconds)
        assertNull(request.maxDurationSeconds)
        assertEquals("duration", request.sort)
        assertEquals("desc", request.direction)

        val visible = channelsState().channelVideos.map { it.providerVideoId }
        assertEquals(100, visible.size)
        assertEquals((259 downTo 160).map { ref(FIRST_MESSAGE_ID - it) }, visible)
        assertEquals(1, fakeRepository.historyRequests)
    }

    @Test
    fun `pages continue from the served records and never repeat or drop a film`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()
        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        advanceUntilIdle()

        // 260 films, 200 of them 60+: exactly two full pages of the longest-first selection.
        assertEquals(listOf(0), fakeRepository.catalogRequests.map { it.offset })
        assertEquals(100, channelsState().channelVideos.size)

        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()
        assertEquals(listOf(0, 100), fakeRepository.catalogRequests.map { it.offset })

        val state = channelsState()
        assertEquals(200, state.channelVideos.size)
        assertFalse(state.hasMoreVideos)
        assertNull(state.nextCatalogOffset)
        assertFalse(state.isLoadingMoreVideos)

        val ids = state.channelVideos.map { it.providerVideoId }
        assertEquals(ids.distinct(), ids)
        assertEquals((259 downTo 60).map { ref(FIRST_MESSAGE_ID - it) }, ids)

        // Nothing is left to ask for, so a further request must not be made.
        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()
        assertEquals(2, fakeRepository.catalogRequests.size)
        assertEquals(1, fakeRepository.historyRequests)
    }

    @Test
    fun `equal durations keep the tie-breaker the server ordered them by`() = runTest(testDispatcher) {
        fakeRepository.store = (0 until 120).map { index ->
            video(messageId = FIRST_MESSAGE_ID - index, durationSeconds = 3700)
        }
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()
        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        advanceUntilIdle()

        // Every film ties on duration, so the whole order is the identifier tie-break the
        // server applies, and a tie split across a page boundary loses and duplicates nothing.
        val expected = fakeRepository.store.sortedBy { it.id }.map { it.providerVideoId }
        assertEquals(expected.take(100), channelsState().channelVideos.map { it.providerVideoId })

        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()
        val all = channelsState().channelVideos.map { it.providerVideoId }
        assertEquals(120, all.size)
        assertEquals(expected, all)
        assertEquals(all.distinct(), all)
        assertFalse(channelsState().hasMoreVideos)
    }

    @Test
    fun `the sixty minute labels keep their boundary seconds`() = runTest(testDispatcher) {
        val boundarySeconds = listOf(0, 59, 60, 899, 900, 3599, 3600, 3601, 3659, 3660, 3661)
        fakeRepository.store = boundarySeconds.map { video(messageId = FIRST_MESSAGE_ID - it, durationSeconds = it) }
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()
        assertEquals(3660, fakeRepository.catalogRequests.last().minDurationSeconds)
        assertNull(fakeRepository.catalogRequests.last().maxDurationSeconds)
        // 59:59, 60:00 and 60:01 stay out; 61:00 is the first film that counts as 60+.
        assertEquals(listOf(3660.0, 3661.0), channelsState().channelVideos.map { it.duration })

        viewModel.setChannelDurationFilter(DurationFilter.MEDIUM)
        advanceUntilIdle()
        // The window is exactly the label range: 900 through 60:59 (3659). It stops at 3659 so it no
        // longer overlaps LONG's floor, and the server cannot return a 61:00 film for the label to drop.
        assertEquals(900, fakeRepository.catalogRequests.last().minDurationSeconds)
        assertEquals(3659, fakeRepository.catalogRequests.last().maxDurationSeconds)
        assertEquals(listOf(900.0, 3599.0, 3600.0, 3601.0, 3659.0), channelsState().channelVideos.map { it.duration })

        viewModel.setChannelDurationFilter(DurationFilter.SHORT)
        advanceUntilIdle()
        // "<15m" has no lower bound, so the 1..59 second films the old min=60 hid are now visible, and
        // the window stops at 899 instead of reaching into MEDIUM's 900.
        assertNull(fakeRepository.catalogRequests.last().minDurationSeconds)
        assertEquals(899, fakeRepository.catalogRequests.last().maxDurationSeconds)
        assertEquals(listOf(59.0, 60.0, 899.0), channelsState().channelVideos.map { it.duration })
    }

    @Test
    fun `a shortest first list leaves films without a known length out`() = runTest(testDispatcher) {
        fakeRepository.store = listOf(
            video(messageId = FIRST_MESSAGE_ID, durationSeconds = 5000),
            video(messageId = FIRST_MESSAGE_ID - 1, durationSeconds = 0),
            video(messageId = FIRST_MESSAGE_ID - 2, durationSeconds = 700)
        )
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        viewModel.setChannelSortMode(ChannelSortMode.SHORTEST)
        advanceUntilIdle()

        val request = fakeRepository.catalogRequests.single()
        assertEquals("asc", request.direction)
        // A positive floor is what keeps an unknown length from heading a shortest-first list.
        assertEquals(1, request.minDurationSeconds)
        assertEquals(
            listOf(ref(FIRST_MESSAGE_ID - 2), ref(FIRST_MESSAGE_ID)),
            channelsState().channelVideos.map { it.providerVideoId }
        )
    }

    @Test
    fun `an answer that arrives after the filter changed is dropped`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        fakeRepository.holdCatalogRequests = true
        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()
        assertEquals(1, fakeRepository.catalogRequests.size)

        // The viewer moves on to another label while the first answer is still on the wire.
        viewModel.setChannelDurationFilter(DurationFilter.MEDIUM)
        advanceUntilIdle()
        assertEquals(2, fakeRepository.catalogRequests.size)
        assertTrue(channelsState().channelVideos.isEmpty())

        fakeRepository.catalogRelease.complete(Unit)
        advanceUntilIdle()

        val visible = channelsState().channelVideos.map { it.duration }
        assertTrue(visible.isNotEmpty())
        // Only the medium selection survives; nothing of the abandoned 60+ page leaked into it.
        assertTrue(visible.all { it >= 900.0 && it < 3660.0 })
        assertEquals(900, fakeRepository.catalogRequests.last().minDurationSeconds)
        assertNull(channelsState().nextCatalogOffset)
        assertEquals(1, fakeRepository.historyRequests)
        assertFalse(channelsState().isLoadingVideos)
        assertFalse(channelsState().isLoadingMoreVideos)
        assertNull(channelsState().channelVideosError)
    }

    @Test
    fun `a failing catalogue falls back to the history window`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        fakeRepository.catalogFailures = 1
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()

        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()

        assertEquals(1, fakeRepository.catalogRequests.size)
        val state = channelsState()
        assertFalse(state.serverOrderedVideos)
        assertNull(state.nextCatalogOffset)
        assertNull(state.channelVideosError)
        // The channel stays watchable: the newest-first window is refilled and filtered locally.
        assertTrue(state.channelVideos.isNotEmpty())
        assertTrue(state.channelVideos.all { it.duration >= 3660.0 })
        assertEquals(3, fakeRepository.historyRequests)
    }

    @Test
    fun `a page the tag exclusions empty advances instead of stalling`() = runTest(testDispatcher) {
        // Every film is mid-length so the medium window serves all of them. The hundred that head the
        // channel are excluded by tag, so the first catalogue page comes back with nothing visible in
        // it; paging has to move on instead of stalling on an empty result.
        fakeRepository.store = (0 until 100).map {
            video(messageId = FIRST_MESSAGE_ID - it, durationSeconds = 1500, title = "Film block $it")
        } + (100 until 200).map {
            video(messageId = FIRST_MESSAGE_ID - it, durationSeconds = 1500, title = "Film keep $it")
        }
        val excludedTags = MutableStateFlow<Set<String>>(emptySet())
        val settings = mockk<SettingsDataStore>(relaxed = true)
        every { settings.excludedTags } returns excludedTags
        every { settings.resolverBaseUrl } returns flowOf("")
        every { settings.channelSortMode } returns flowOf(ChannelSortMode.entries.first())
        every { settings.hiddenChannelIds } returns flowOf(emptySet())
        val viewModel = createViewModel(settings)
        advanceUntilIdle()
        excludedTags.value = setOf("block")
        advanceUntilIdle()

        viewModel.selectChannel(channel)
        advanceUntilIdle()
        viewModel.setChannelDurationFilter(DurationFilter.MEDIUM)
        advanceUntilIdle()

        // The server served a hundred records the grid shows none of, so paging moved on itself.
        assertEquals(listOf(0, 100), fakeRepository.catalogRequests.map { it.offset })
        assertEquals(
            (100 until 200).map { ref(FIRST_MESSAGE_ID - it) },
            channelsState().channelVideos.map { it.providerVideoId }
        )
        assertFalse(channelsState().isLoadingVideos)
    }

    @Test
    fun `returning to the plain view goes back to the newest first history`() = runTest(testDispatcher) {
        fakeRepository.store = longStore()
        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(channel)
        advanceUntilIdle()
        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        advanceUntilIdle()
        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()
        assertEquals(200, channelsState().channelVideos.size)

        viewModel.setChannelSortMode(ChannelSortMode.LATEST)
        advanceUntilIdle()
        // The 60+ label still holds, so the catalogue keeps serving the selection.
        assertTrue(channelsState().serverOrderedVideos)
        val catalogRequestsBefore = fakeRepository.catalogRequests.size

        viewModel.setChannelDurationFilter(DurationFilter.ALL)
        advanceUntilIdle()

        val state = channelsState()
        assertFalse(state.serverOrderedVideos)
        assertNull(state.nextCatalogOffset)
        assertEquals(40, state.channelVideos.size)
        // The plain view is the newest forty messages again, in message order.
        assertEquals((0 until 40).map { ref(FIRST_MESSAGE_ID - it) }, state.channelVideos.map { it.providerVideoId })
        assertTrue(state.hasMoreVideos)
        assertEquals(2, fakeRepository.historyRequests)
        assertEquals(catalogRequestsBefore, fakeRepository.catalogRequests.size)
    }

    private class FakeCatalogChannelRepository : ChannelRepository(mockk(relaxed = true)) {
        var categoriesResult: Result<List<TvChannel>> = Result.success(emptyList())
        var store: List<VideoDto> = emptyList()
        var historyRequests = 0
        val catalogRequests = mutableListOf<CatalogRequest>()
        var catalogFailures = 0
        var holdCatalogRequests = false
        var catalogRelease = CompletableDeferred<Unit>()

        override suspend fun getCategories(): Result<List<TvChannel>> = categoriesResult

        override suspend fun getChannelHistory(
            channelId: String,
            offsetId: Long?,
            limit: Int
        ): Result<ChannelHistoryPage> {
            historyRequests++
            val startIndex = offsetId?.let { cursor ->
                store.indexOfFirst { messageIdOf(it) < cursor }.coerceAtLeast(0)
            } ?: 0
            val served = store.drop(startIndex).take(limit)
            val moreMessagesLeft = startIndex + served.size < store.size
            return Result.success(
                ChannelHistoryPage(
                    videos = served,
                    nextOffsetId = if (moreMessagesLeft) served.minOfOrNull { messageIdOf(it) } else null,
                    hasMore = moreMessagesLeft,
                    messageCount = served.size
                )
            )
        }

        override suspend fun getCategoryVideos(
            channelId: String,
            page: Int,
            sort: String,
            minDuration: Int?
        ): Result<List<VideoDto>> = Result.failure(UnsupportedOperationException("the category listing is not used here"))

        /** Mirrors the catalogue endpoint of the backend: select, order, and only then page. */
        override suspend fun getChannelCatalogPage(
            channelId: String,
            offset: Int,
            limit: Int,
            sort: String,
            direction: String,
            minDurationSeconds: Int?,
            maxDurationSeconds: Int?
        ): Result<ChannelCatalogPage> {
            catalogRequests += CatalogRequest(channelId, offset, limit, sort, direction, minDurationSeconds, maxDurationSeconds)
            if (catalogFailures > 0) {
                catalogFailures--
                return Result.failure(IllegalStateException("catalogue endpoint failed"))
            }
            if (holdCatalogRequests) {
                catalogRelease.await()
                holdCatalogRequests = false
                catalogRelease = CompletableDeferred()
            }
            // Rows are picked by the channel identifier alone, and both bounds are inclusive.
            val selected = store
                .filter { it.providerVideoId.startsWith("$channelId:") }
                .filter { video ->
                    val seconds = video.duration.toInt()
                    (minDurationSeconds == null || minDurationSeconds <= 0 || seconds >= minDurationSeconds) &&
                        (maxDurationSeconds == null || maxDurationSeconds <= 0 || seconds <= maxDurationSeconds)
                }
            // A duration tie always breaks on the identifier, whichever way the sort runs.
            val ordered = when {
                sort != "duration" -> selected
                direction == "asc" -> selected.sortedWith(compareBy<VideoDto> { it.duration }.thenBy { it.id })
                else -> selected.sortedWith(compareByDescending<VideoDto> { it.duration }.thenBy { it.id })
            }
            val served = ordered.drop(offset).take(limit + 1)
            val fetched = served.take(limit)
            return Result.success(
                ChannelCatalogPage(
                    videos = fetched,
                    fetchedCount = fetched.size,
                    hasMore = served.size > limit,
                    totalCount = ordered.size
                )
            )
        }

        private fun messageIdOf(video: VideoDto): Long = video.providerVideoId.substringAfter(':').substringBefore(':').toLong()
    }

    private data class CatalogRequest(
        val channelId: String,
        val offset: Int,
        val limit: Int,
        val sort: String,
        val direction: String,
        val minDurationSeconds: Int?,
        val maxDurationSeconds: Int?
    )

    companion object {
        private const val FIRST_MESSAGE_ID = 900_000L
    }
}
