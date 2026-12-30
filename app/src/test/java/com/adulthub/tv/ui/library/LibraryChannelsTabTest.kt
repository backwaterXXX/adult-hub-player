package com.adulthub.tv.ui.library

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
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
class LibraryChannelsTabTest {

    private val testDispatcher = StandardTestDispatcher()
    private val createdViewModels = mutableListOf<LibraryViewModel>()

    private val libraryRepository: LibraryRepository = mockk(relaxed = true)
    private val personRepository: PersonRepository = mockk(relaxed = true)
    private val studioRepository: StudioRepository = mockk(relaxed = true)
    private val fakeChannelRepository = FakeChannelRepository()
    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val context: Application = mockk(relaxed = true)

    private val sampleChannel = TvChannel(id = "c-1", title = "Hot Telegram Channel", slug = "hot_tg", url = "https://t.me/hot")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeChannelRepository.categoriesResult = Result.success(listOf(sampleChannel))
        // The ViewModel eagerly loads the All tab, so the relaxed mock must return a real page.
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

    private fun createViewModel() = LibraryViewModel(
        libraryRepository = libraryRepository,
        personRepository = personRepository,
        studioRepository = studioRepository,
        channelRepository = fakeChannelRepository,
        clientManager = clientManager,
        context = context
    ).also { createdViewModels += it }

    @Test
    fun `selecting channel loads category videos`() = runTest(testDispatcher) {
        val expectedVideo = VideoDto(id = "video-1", title = "Video One")
        fakeChannelRepository.categoryVideosResult = Result.success(listOf(expectedVideo))
        val viewModel = createViewModel()

        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        val channelsState = viewModel.uiState.value.channelsState
        assertEquals(listOf(expectedVideo), channelsState.channelVideos)
        assertEquals(1, fakeChannelRepository.categoryVideoRequests)
        assertEquals(null, channelsState.channelVideosError)
        assertFalse(channelsState.isLoadingVideos)
    }

    @Test
    fun `channel video request failure is shown as error instead of empty results`() = runTest(testDispatcher) {
        fakeChannelRepository.categoryVideosResult = Result.failure(IllegalStateException("HTTP 502"))
        val viewModel = createViewModel()

        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        val channelsState = viewModel.uiState.value.channelsState
        assertTrue(channelsState.channelVideos.isEmpty())
        assertEquals("HTTP 502", channelsState.channelVideosError)
        assertFalse(channelsState.isLoadingVideos)
    }

    @Test
    fun `channel history pagination loads first page and appends subsequent pages`() = runTest(testDispatcher) {
        val video1 = VideoDto(id = "tg-1", title = "Telegram Video 1")
        val video2 = VideoDto(id = "tg-2", title = "Telegram Video 2")
        val video3 = VideoDto(id = "tg-3", title = "Telegram Video 3")

        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(
                videos = listOf(video1, video2),
                nextOffsetId = 500L,
                hasMore = true,
                messageCount = 2
            )
        )

        val viewModel = createViewModel()

        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        val stateFirstPage = viewModel.uiState.value.channelsState
        assertEquals(listOf(video1, video2), stateFirstPage.channelVideos)
        assertTrue(stateFirstPage.hasMoreVideos)
        assertEquals(500L, stateFirstPage.nextOffsetId)
        assertFalse(stateFirstPage.isLoadingVideos)
        assertFalse(stateFirstPage.isLoadingMoreVideos)
        assertEquals(null, fakeChannelRepository.lastRequestedOffsetId)

        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(
                videos = listOf(video3),
                nextOffsetId = 200L,
                hasMore = false,
                messageCount = 1
            )
        )

        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()

        val stateSecondPage = viewModel.uiState.value.channelsState
        assertEquals(listOf(video1, video2, video3), stateSecondPage.channelVideos)
        assertFalse(stateSecondPage.hasMoreVideos)
        assertEquals(200L, stateSecondPage.nextOffsetId)
        assertFalse(stateSecondPage.isLoadingMoreVideos)
        assertEquals(500L, fakeChannelRepository.lastRequestedOffsetId)
    }

    @Test
    fun `channel filtering automatically advances when a page has no visible videos`() = runTest(testDispatcher) {
        val shortVideo = VideoDto(id = "short", title = "Short video", duration = 30.0)
        val longVideo = VideoDto(id = "long", title = "Long video", duration = 4_200.0)
        fakeChannelRepository.channelHistoryResults[null] = Result.success(
            ChannelHistoryPage(listOf(shortVideo), 500L, true, 2)
        )
        fakeChannelRepository.channelHistoryResults[500L] = Result.success(
            ChannelHistoryPage(listOf(longVideo), null, false, 1)
        )
        val viewModel = createViewModel()
        viewModel.setChannelDurationFilter(DurationFilter.LONG)

        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        assertEquals(2, fakeChannelRepository.channelHistoryRequests)
        assertEquals(listOf(longVideo), viewModel.uiState.value.channelsState.channelVideos)
    }

    @Test
    fun `loadMoreChannelVideos failure preserves existing videos and sets error`() = runTest(testDispatcher) {
        val video1 = VideoDto(id = "tg-1", title = "Telegram Video 1")

        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(
                videos = listOf(video1),
                nextOffsetId = 500L,
                hasMore = true,
                messageCount = 1
            )
        )

        val viewModel = createViewModel()

        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.channelsState.channelVideos.size)

        fakeChannelRepository.channelHistoryResult = Result.failure(IllegalStateException("Network timeout"))

        viewModel.loadMoreChannelVideos()
        advanceUntilIdle()

        val stateAfterFailure = viewModel.uiState.value.channelsState
        assertEquals(listOf(video1), stateAfterFailure.channelVideos)
        assertEquals("Network timeout", stateAfterFailure.channelVideosError)
        assertFalse(stateAfterFailure.isLoadingMoreVideos)
    }

    @Test
    fun `setChannelSortMode sorts rawChannelVideos properly`() = runTest(testDispatcher) {
        val shortVideo = VideoDto(id = "tg-1", title = "Short", duration = 60.0)
        val longVideo = VideoDto(id = "tg-2", title = "Long", duration = 3600.0)
        val midVideo = VideoDto(id = "tg-3", title = "Mid", duration = 600.0)

        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(
                videos = listOf(shortVideo, longVideo, midVideo),
                nextOffsetId = null,
                hasMore = false,
                messageCount = 3
            )
        )

        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        // Default LATEST keeps insertion order
        assertEquals(listOf(shortVideo, longVideo, midVideo), viewModel.uiState.value.channelsState.channelVideos)

        viewModel.setChannelSortMode(ChannelSortMode.LONGEST)
        // A duration order is served by the catalogue, so the window is re-read; this fake has no
        // catalogue session and falls back to the newest-first window sorted as it used to be.
        advanceUntilIdle()
        assertEquals(listOf(longVideo, midVideo, shortVideo), viewModel.uiState.value.channelsState.channelVideos)

        viewModel.setChannelSortMode(ChannelSortMode.SHORTEST)
        advanceUntilIdle()
        assertEquals(listOf(shortVideo, midVideo, longVideo), viewModel.uiState.value.channelsState.channelVideos)
    }

    @Test
    fun `channel history deduplicates videos by providerVideoId`() = runTest(testDispatcher) {
        val video1 = VideoDto(id = "tg-1", title = "Video 1", providerVideoId = "pv-100")
        val video2Dup = VideoDto(id = "tg-2", title = "Video 1 Dup", providerVideoId = "pv-100")
        val video3 = VideoDto(id = "tg-3", title = "Video 3", providerVideoId = "pv-200")

        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(
                videos = listOf(video1, video2Dup, video3),
                nextOffsetId = null,
                hasMore = false,
                messageCount = 3
            )
        )

        val viewModel = createViewModel()
        advanceUntilIdle()
        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        val videos = viewModel.uiState.value.channelsState.channelVideos
        assertEquals(2, videos.size)
        assertEquals("tg-1", videos[0].id)
        assertEquals("tg-3", videos[1].id)
    }

    @Test
    fun `channel duration filtering filters channelVideos`() = runTest(testDispatcher) {
        val shortVideo = VideoDto(id = "v-1", title = "Short Clip", duration = 300.0)
        val longVideo = VideoDto(id = "v-2", title = "Long Scene", duration = 4200.0)
        fakeChannelRepository.channelHistoryResult = Result.success(
            ChannelHistoryPage(videos = listOf(shortVideo, longVideo), nextOffsetId = null, hasMore = false, messageCount = 2)
        )
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.selectChannel(sampleChannel)
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.channelsState.channelVideos.size)

        viewModel.setChannelDurationFilter(DurationFilter.SHORT)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.channelsState.channelVideos.size)
        assertEquals("v-1", viewModel.uiState.value.channelsState.channelVideos.first().id)

        viewModel.setChannelDurationFilter(DurationFilter.LONG)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.channelsState.channelVideos.size)
        assertEquals("v-2", viewModel.uiState.value.channelsState.channelVideos.first().id)
    }

    private class FakeChannelRepository : ChannelRepository(mockk(relaxed = true)) {
        var categoriesResult: Result<List<TvChannel>> = Result.success(emptyList())
        var categoryVideosResult: Result<List<VideoDto>> = Result.success(emptyList())
        var categoryVideoRequests = 0
        var channelHistoryResult: Result<ChannelHistoryPage>? = null
        val channelHistoryResults = mutableMapOf<Long?, Result<ChannelHistoryPage>>()
        var channelHistoryRequests = 0
        var lastRequestedOffsetId: Long? = null

        override suspend fun getCategories(): Result<List<TvChannel>> = categoriesResult

        override suspend fun getChannelHistory(channelId: String, offsetId: Long?, limit: Int): Result<ChannelHistoryPage> {
            channelHistoryRequests++
            lastRequestedOffsetId = offsetId
            return channelHistoryResults[offsetId]
                ?: channelHistoryResult
                ?: Result.failure(UnsupportedOperationException("Fallback to categoryVideos"))
        }

        override suspend fun getCategoryVideos(channelId: String, page: Int, sort: String, minDuration: Int?): Result<List<VideoDto>> {
            categoryVideoRequests++
            return categoryVideosResult
        }

        // A duration filter or order asks the catalogue first. This fake has no catalogue client,
        // so the answer is the failure the controller falls back from, on the test dispatcher.
        override suspend fun getChannelCatalogPage(
            channelId: String,
            offset: Int,
            limit: Int,
            sort: String,
            direction: String,
            minDurationSeconds: Int?,
            maxDurationSeconds: Int?
        ): Result<ChannelCatalogPage> = Result.failure(UnsupportedOperationException("no catalogue client in this fake"))
    }
}
