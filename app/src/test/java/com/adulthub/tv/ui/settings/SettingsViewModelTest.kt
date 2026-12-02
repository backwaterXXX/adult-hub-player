package com.adulthub.tv.ui.settings

import android.app.Application
import android.content.Context
import com.adulthub.tv.R
import com.adulthub.tv.data.repository.TvLibrary
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private val fakeAuthRepo = FakeSettingsAuthRepo()
    private val fakeLibraryRepo = FakeSettingsLibraryRepo()
    private val fakeDataStore = FakeSettingsDataStore()
    private val context: Application = mockk(relaxed = true)

    private val testLibrary = TvLibrary(id = "lib-1", name = "Adult Movies")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeLibraryRepo.librariesResult = Result.success(listOf(testLibrary))
        every { context.getString(R.string.settings_connection_connected) } returns "Connected"
        every { context.getString(R.string.settings_connection_unavailable, "Resolver timeout") } returns
            "Unavailable: Resolver timeout"
        every { context.getString(R.string.settings_clear_history_done) } returns "Watch history cleared"
        every { context.getString(R.string.settings_clear_resume_done) } returns "Resume progress cleared"
        every { context.getString(R.string.settings_clear_search_done) } returns "Search history cleared"
        every { context.getString(R.string.settings_buffer_large) } returns "Large buffer (30s / 120s)"
        every {
            context.getString(R.string.settings_buffer_profile_set, "Large buffer (30s / 120s)")
        } returns "Buffer profile set to: Large buffer (30s / 120s)"
    }

    @After
    fun tearDown() {
        testDispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `loadSettings populates authenticated state and preferences`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("https://jf.example.com", state.serverUrl)
        assertEquals("Main Jellyfin", state.serverName)
        assertEquals("admin", state.username)
        assertEquals("user-123", state.userId)
        assertEquals("Adult Movies", state.selectedLibraryName)
        assertEquals("", state.resolverBaseUrl)
        assertEquals(512, state.cacheLimitMb)
        assertEquals(1, state.availableLibraries.size)
        assertEquals("lib-1", state.availableLibraries.first().id)
    }

    @Test
    fun `selectLibrary updates DataStore and state message`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        val newLibrary = TvLibrary(id = "lib-2", name = "New Releases")
        viewModel.selectLibrary(newLibrary)
        advanceUntilIdle()

        assertEquals("lib-2", fakeDataStore.lastSavedLibraryId)
        assertEquals("New Releases", fakeDataStore.lastSavedLibraryName)
        assertEquals("lib-2", viewModel.uiState.value.selectedLibraryId)
        assertEquals("New Releases", viewModel.uiState.value.selectedLibraryName)
        assertNotNull(viewModel.uiState.value.statusMessage)
    }

    @Test
    fun `rapid home category toggles keep both selections`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()
        val saveGate = CompletableDeferred<Unit>()
        fakeDataStore.homeCategorySaveGate = saveGate

        viewModel.toggleHomeCategory("a")
        runCurrent()
        viewModel.toggleHomeCategory("b")
        runCurrent()
        saveGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(setOf("a", "b"), fakeDataStore.selectedHomeCategoryIds.value)
        assertEquals(setOf("a", "b"), viewModel.uiState.value.selectedHomeCategoryIds)
    }

    @Test
    fun `selectLibrary replaces category selections that do not exist in the new library`() = runTest(testDispatcher) {
        fakeDataStore.selectedHomeCategoryIds.value = setOf("old-library-category")
        fakeLibraryRepo.genresResult = Result.success(
            listOf(
                com.adulthub.tv.data.model.TvCategory("new-a", "A"),
                com.adulthub.tv.data.model.TvCategory("new-b", "B"),
                com.adulthub.tv.data.model.TvCategory("new-c", "C")
            )
        )
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.selectLibrary(TvLibrary(id = "lib-2", name = "New Library"))
        advanceUntilIdle()

        assertEquals(setOf("new-a", "new-b"), fakeDataStore.selectedHomeCategoryIds.value)
        assertEquals(setOf("new-a", "new-b"), viewModel.uiState.value.selectedHomeCategoryIds)
    }

    @Test
    fun `setCacheLimit updates DataStore`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setCacheLimit(256)
        advanceUntilIdle()

        assertEquals(256, fakeDataStore.lastSavedCacheLimit)
        assertEquals(256, viewModel.uiState.value.cacheLimitMb)
    }

    @Test
    fun `setResolverUrl sanitizes trailing slash and updates DataStore`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setResolverUrl("https://custom.resolver.com/ ")
        advanceUntilIdle()

        assertEquals("https://custom.resolver.com", fakeDataStore.lastSavedResolverUrl)
        assertEquals("https://custom.resolver.com", viewModel.uiState.value.resolverBaseUrl)
    }

    @Test
    fun `private LAN HTTP resolver requires consent before saving`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setResolverUrl("http://192.168.1.20:8099/")
        advanceUntilIdle()

        assertEquals("", fakeDataStore.lastSavedResolverUrl)
        assertEquals("http://192.168.1.20:8099", viewModel.uiState.value.pendingHttpConsentUrl)

        viewModel.confirmHttpConsent()
        advanceUntilIdle()

        assertEquals("http://192.168.1.20:8099", fakeDataStore.lastSavedResolverUrl)
        assertTrue("http://192.168.1.20:8099" in fakeDataStore.approvedCleartextOrigins.value)
    }

    @Test
    fun `public HTTP resolver is rejected`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setResolverUrl("http://resolver.example.com:8099")
        advanceUntilIdle()

        assertEquals("", fakeDataStore.lastSavedResolverUrl)
        assertEquals(null, viewModel.uiState.value.pendingHttpConsentUrl)
        assertTrue(viewModel.uiState.value.statusMessage.orEmpty().contains("HTTPS"))
    }

    @Test
    fun `setLowRamMode updates DataStore and state`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.lowRamMode)
        viewModel.setLowRamMode(true)
        advanceUntilIdle()

        assertTrue(fakeDataStore.lastSavedLowRamMode)
        assertTrue(viewModel.uiState.value.lowRamMode)
    }

    @Test
    fun `logout clears auth session and marks loggedOut`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.logout()
        advanceUntilIdle()

        assertTrue(fakeAuthRepo.loggedOut)
        assertTrue(viewModel.uiState.value.isLoggedOut)
    }

    @Test
    fun `connection check reports Jellyfin and resolver independently`() = runTest(testDispatcher) {
        val resolverRepository = FakeSettingsChannelRepo().apply {
            categoriesResult = Result.failure(RuntimeException("Resolver timeout"))
        }
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            channelRepository = resolverRepository,
            context = context
        )
        advanceUntilIdle()

        viewModel.checkConnections()
        advanceUntilIdle()

        assertEquals("Connected", viewModel.uiState.value.jellyfinConnectionStatus)
        assertTrue(viewModel.uiState.value.resolverConnectionStatus.contains("Resolver timeout"))
        assertEquals(false, viewModel.uiState.value.isCheckingConnections)
    }

    @Test
    fun `connection check reports an address that does not serve the Resolver`() = runTest(testDispatcher) {
        every { context.getString(R.string.settings_resolver_not_served, any()) } returns
            "No Resolver at this address"
        val notFound = retrofit2.Response.error<Any>(
            404,
            "not found".toResponseBody("text/plain".toMediaType())
        )
        val resolverRepository = FakeSettingsChannelRepo().apply {
            categoriesResult = Result.failure(retrofit2.HttpException(notFound))
        }
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            channelRepository = resolverRepository,
            context = context
        )
        advanceUntilIdle()

        viewModel.checkConnections()
        advanceUntilIdle()

        assertEquals("No Resolver at this address", viewModel.uiState.value.resolverConnectionStatus)
    }

    @Test
    fun `setBufferProfile updates setting and status message`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setBufferProfile(com.adulthub.tv.data.local.BufferProfile.LARGE)
        advanceUntilIdle()

        assertEquals(com.adulthub.tv.data.local.BufferProfile.LARGE, viewModel.uiState.value.bufferProfile)
        assertEquals(com.adulthub.tv.data.local.BufferProfile.LARGE, fakeDataStore.lastSavedBufferProfile)
        assertTrue(viewModel.uiState.value.statusMessage?.contains("Large buffer") == true)
    }

    @Test
    fun `setSeekStepSec updates DataStore and state`() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            authRepository = fakeAuthRepo,
            libraryRepository = fakeLibraryRepo,
            settingsDataStore = fakeDataStore,
            context = context
        )
        advanceUntilIdle()

        viewModel.setSeekStepSec(30)
        advanceUntilIdle()

        assertEquals(30, fakeDataStore.lastSavedSeekStepSec)
        assertEquals(30, viewModel.uiState.value.seekStepSec)
    }
}
