package com.adulthub.tv.ui.settings

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.repository.TvLibrary
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
class SettingsDataAndPrivacyTest {

    private val testDispatcher = StandardTestDispatcher()

    private val fakeAuthRepo = FakeSettingsAuthRepo()
    private val fakeLibraryRepo = FakeSettingsLibraryRepo()
    private val fakeDataStore = FakeSettingsDataStore()
    private val context: Application = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeLibraryRepo.librariesResult = Result.success(listOf(TvLibrary(id = "lib-1", name = "Adult Movies")))
        every { context.getString(R.string.settings_clear_history_done) } returns "Watch history cleared"
        every { context.getString(R.string.settings_clear_resume_done) } returns "Resume progress cleared"
        every { context.getString(R.string.settings_clear_search_done) } returns "Search history cleared"
    }

    @After
    fun tearDown() {
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `clearWatchHistory delegates to store and updates statusMessage`() = runTest(testDispatcher) {
        val fakeWatchHistoryStore = FakeWatchHistoryStore()
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            watchHistoryStore = fakeWatchHistoryStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.clearWatchHistory()
        advanceUntilIdle()

        assertEquals(1, fakeWatchHistoryStore.clearCount)
        assertEquals("Watch history cleared", viewModel.uiState.value.statusMessage)
    }

    @Test
    fun `clearResumeProgress delegates to store and updates statusMessage`() = runTest(testDispatcher) {
        val fakeProgressStore = FakeTelegramProgressStore()
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            telegramProgressStore = fakeProgressStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.clearResumeProgress()
        advanceUntilIdle()

        assertEquals(1, fakeProgressStore.clearCount)
        assertEquals("Resume progress cleared", viewModel.uiState.value.statusMessage)
    }

    @Test
    fun `clearSearchHistory delegates to store and updates statusMessage`() = runTest(testDispatcher) {
        val fakeSearchStore = FakeSearchHistoryStore()
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            searchHistoryStore = fakeSearchStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.clearSearchHistory()
        advanceUntilIdle()

        assertEquals(1, fakeSearchStore.clearCount)
        assertEquals("Search history cleared", viewModel.uiState.value.statusMessage)
    }

    @Test
    fun `excludeTag and removeExcludedTag update dataStore and state`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.excludeTag("pov")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.excludedTags.contains("pov"))

        viewModel.removeExcludedTag("pov")
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.excludedTags.contains("pov"))
    }

    @Test
    fun `unhideChannel removes channel from hiddenChannelIds`() = runTest(testDispatcher) {
        fakeDataStore.hiddenChannelIds.value = setOf("channel-1", "channel-2")
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.hiddenChannelIds.contains("channel-1"))
        viewModel.unhideChannel("channel-1")
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.hiddenChannelIds.contains("channel-1"))
        assertTrue(viewModel.uiState.value.hiddenChannelIds.contains("channel-2"))
    }
}
