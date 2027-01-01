package com.adulthub.tv.ui.home

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.CatalogDiscoverResponseDto
import com.adulthub.tv.data.api.CatalogDiscoverSectionDto
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class B17StateAndFocusTest {
    private val testDispatcher = StandardTestDispatcher()

    /** One entry per random-row request: the seed the row asked for, so a test can tell a replay from a redraw. */
    private val homeRandomSeeds = mutableListOf<String?>()
    private val homeRandomRefreshes = mutableListOf<Boolean>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    private val createdViewModels = mutableListOf<HomeViewModel>()

    @After
    fun tearDown() {
        createdViewModels.forEach {
            it.resetForAccountChange()
            it.viewModelScope.cancel()
        }
        createdViewModels.clear()
        testDispatcher.scheduler.advanceUntilIdle()
        Dispatchers.resetMain()
    }

    private fun buildHomeViewModel(
        discoverResult: Result<CatalogDiscoverResponseDto>,
        authFlow: MutableStateFlow<AuthState>? = null
    ): HomeViewModel {
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        every { settingsDataStore.excludedTags } returns flowOf(emptySet())
        every { settingsDataStore.selectedHomeCategoryIds } returns flowOf(emptySet())
        every { settingsDataStore.selectedLibraryId } returns flowOf("lib-1")
        coEvery { settingsDataStore.getSavedLibraryName() } returns "Main"

        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        every { clientManager.currentServerUrl } returns "https://hub.example"
        every { clientManager.getApiOrNull() } returns null

        val fakeLibraryRepo = object : LibraryRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore,
            telegramProgressStore = mockk<TelegramProgressStore>(relaxed = true),
            accountKeyProvider = mockk<AccountKeyProvider>(relaxed = true)
        ) {
            override suspend fun getLatestItems(parentId: String?, limit: Int): Result<List<TvItem>> = Result.success(listOf(TvItem(id = "v-latest", title = "Latest")))

            override suspend fun getRandomItems(parentId: String?, limit: Int, filters: Set<ItemFilter>): Result<List<TvItem>> = Result.success(listOf(TvItem(id = "v-rand", title = "Random")))

            override suspend fun getRandomItemsWithSeed(
                parentId: String?,
                limit: Int,
                filters: Set<ItemFilter>,
                seed: String?,
                refresh: Boolean
            ): Result<List<TvItem>> {
                homeRandomSeeds += seed
                homeRandomRefreshes += refresh
                // One seed names one ordering, so replaying a seed must show the same row and a new
                // seed must show another one - exactly what the server-side walk guarantees.
                val draw = homeRandomSeeds.distinct().indexOf(seed) + 1
                return Result.success(listOf(TvItem(id = "rand-$draw", title = "Random $draw")))
            }

            override suspend fun getDiscoverSections(limitPerSection: Int, seed: String?, refresh: Boolean): Result<CatalogDiscoverResponseDto> = discoverResult

            override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> = Result.success(emptyList())
        }

        val fakePersonRepo = object : PersonRepository(clientManager, mockk(relaxed = true), settingsDataStore) {
            override suspend fun getPersons(
                parentId: String?,
                startIndex: Int,
                limit: Int,
                searchTerm: String?,
                nameStartsWith: String?
            ): Result<List<TvPerson>> = Result.success(emptyList())

            override suspend fun getRandomPersonsWithPhotos(limit: Int, random: kotlin.random.Random): Result<List<TvPerson>> = Result.success(emptyList())
        }

        val fakeAuthRepo = authFlow?.let { flow ->
            mockk<AuthRepository>(relaxed = true).also { every { it.authState } returns flow }
        }

        return HomeViewModel(
            libraryRepository = fakeLibraryRepo,
            personRepository = fakePersonRepo,
            settingsDataStore = settingsDataStore,
            clientManager = clientManager,
            authRepository = fakeAuthRepo,
            context = mockk<Application>(relaxed = true)
        ).also { createdViewModels.add(it) }
    }

    @Test
    fun `discover rows are deduplicated against primary rows and empty rows are dropped`() = runTest(testDispatcher) {
        val discover = CatalogDiscoverResponseDto(
            seed = "s1",
            sections = listOf(
                CatalogDiscoverSectionDto(
                    id = "continue_watching",
                    title = "Continue watching",
                    items = listOf(CatalogVideoItemDto(id = "v-cw", title = "CW"))
                ),
                CatalogDiscoverSectionDto(
                    id = "short_films",
                    title = "Shorter films",
                    items = listOf(CatalogVideoItemDto(id = "v-cw", title = "CW"))
                ),
                CatalogDiscoverSectionDto(
                    id = "long_films",
                    title = "Longer films",
                    items = listOf(CatalogVideoItemDto(id = "v-long", title = "Long"))
                )
            )
        )
        val vm = buildHomeViewModel(Result.success(discover))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(listOf("v-cw"), state.watchHistorySection.items.map { it.id })
        assertEquals(listOf("long_films"), state.discoverRows.map { it.categoryId })
        assertEquals("Longer films", state.discoverRows[0].categoryName)
        assertEquals(listOf("v-long"), state.discoverRows[0].items.map { it.id })
    }

    @Test
    fun `resetForAccountChange clears all sections including discoverRows`() = runTest(testDispatcher) {
        val discover = CatalogDiscoverResponseDto(
            seed = "s1",
            sections = listOf(
                CatalogDiscoverSectionDto(
                    id = "long_films",
                    title = "Dłuższe filmy",
                    items = listOf(CatalogVideoItemDto(id = "v-long", title = "Long"))
                )
            )
        )
        val vm = buildHomeViewModel(Result.success(discover))
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.discoverRows.size)
        assertEquals("Longer films", vm.uiState.value.discoverRows[0].categoryName)

        vm.resetForAccountChange()
        val cleared = vm.uiState.value
        assertTrue(cleared.watchHistorySection.items.isEmpty())
        assertTrue(cleared.latestSection.items.isEmpty())
        assertTrue(cleared.randomSection.items.isEmpty())
        assertTrue(cleared.discoverRows.isEmpty())
    }

    @Test
    fun `401 from discover surfaces error instead of being silently swallowed`() = runTest(testDispatcher) {
        val body = """{"error":"unauthorized"}""".toResponseBody("application/json".toMediaType())
        val http401 = HttpException(Response.error<Any>(401, body))
        val vm = buildHomeViewModel(Result.failure(http401))
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.latestSection.errorMessage)
    }

    @Test
    fun `random row keeps one seed across reloads and redraws only on a conscious refresh`() = runTest(testDispatcher) {
        val vm = buildHomeViewModel(Result.failure(IllegalStateException("legacy")))
        advanceUntilIdle()
        val firstSeed = homeRandomSeeds.single()
        // An unseeded request would land in the server's hourly bucket, which is not a uniform draw.
        assertNotNull(firstSeed)
        assertTrue("the client owns its seed, so the server never rewrites the walk", homeRandomRefreshes.none { it })
        assertEquals(listOf("rand-1"), vm.uiState.value.randomSection.items.map { it.id })

        // Changing a filter is not a new draw: the same seed re-reads the same ordering.
        vm.toggleRandomUnwatchedOnly()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.randomUnwatchedOnly)
        assertEquals(firstSeed, homeRandomSeeds.last())
        assertEquals(listOf("rand-1"), vm.uiState.value.randomSection.items.map { it.id })

        // Only a conscious refresh draws an independent ordering.
        vm.loadRandom(refresh = true)
        advanceUntilIdle()
        val secondSeed = homeRandomSeeds.last()
        assertNotEquals(firstSeed, secondSeed)
        assertEquals(listOf("rand-2"), vm.uiState.value.randomSection.items.map { it.id })

        // Returning to Home afterwards replays it instead of reshuffling the row.
        vm.loadRandom()
        advanceUntilIdle()
        assertEquals(secondSeed, homeRandomSeeds.last())
        assertEquals(listOf("rand-2"), vm.uiState.value.randomSection.items.map { it.id })
    }

    @Test
    fun `late response from previous account cannot restore stale data after logout or account switch`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Result<CatalogDiscoverResponseDto>>()
        val authFlow = MutableStateFlow<AuthState>(
            AuthState.Authenticated(
                serverUrl = "https://hub.example",
                serverName = "Hub",
                accessToken = "tok-a",
                username = "userA",
                userId = "uA"
            )
        )
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        every { settingsDataStore.excludedTags } returns flowOf(emptySet())
        every { settingsDataStore.selectedHomeCategoryIds } returns flowOf(emptySet())
        every { settingsDataStore.selectedLibraryId } returns flowOf("lib-1")
        coEvery { settingsDataStore.getSavedLibraryName() } returns "Main"

        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        every { clientManager.currentServerUrl } returns "https://hub.example"
        every { clientManager.getApiOrNull() } returns null

        val fakeLibraryRepo = object : LibraryRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore,
            telegramProgressStore = mockk<TelegramProgressStore>(relaxed = true),
            accountKeyProvider = mockk<AccountKeyProvider>(relaxed = true)
        ) {
            override suspend fun getLatestItems(parentId: String?, limit: Int): Result<List<TvItem>> = Result.success(emptyList())

            override suspend fun getRandomItems(parentId: String?, limit: Int, filters: Set<ItemFilter>): Result<List<TvItem>> = Result.success(listOf(TvItem(id = "v-rand", title = "Random")))

            override suspend fun getRandomItemsWithSeed(
                parentId: String?,
                limit: Int,
                filters: Set<ItemFilter>,
                seed: String?,
                refresh: Boolean
            ): Result<List<TvItem>> = Result.success(emptyList())

            override suspend fun getDiscoverSections(limitPerSection: Int, seed: String?, refresh: Boolean): Result<CatalogDiscoverResponseDto> = gate.await()

            override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> = Result.success(emptyList())
        }
        val fakePersonRepo = object : PersonRepository(clientManager, mockk(relaxed = true), settingsDataStore) {
            override suspend fun getPersons(parentId: String?, startIndex: Int, limit: Int, searchTerm: String?, nameStartsWith: String?): Result<List<TvPerson>> = Result.success(emptyList())

            override suspend fun getRandomPersonsWithPhotos(limit: Int, random: kotlin.random.Random): Result<List<TvPerson>> = Result.success(emptyList())
        }
        val fakeAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { fakeAuthRepo.authState } returns authFlow

        val vm = HomeViewModel(
            libraryRepository = fakeLibraryRepo,
            personRepository = fakePersonRepo,
            settingsDataStore = settingsDataStore,
            clientManager = clientManager,
            authRepository = fakeAuthRepo,
            context = mockk<Application>(relaxed = true)
        ).also { createdViewModels.add(it) }

        testDispatcher.scheduler.runCurrent()

        authFlow.value = AuthState.NotAuthenticated
        testDispatcher.scheduler.runCurrent()

        gate.complete(
            Result.success(
                CatalogDiscoverResponseDto(
                    seed = "stale",
                    sections = listOf(
                        CatalogDiscoverSectionDto(
                            id = "long_films",
                            title = "Stale Row",
                            items = listOf(CatalogVideoItemDto(id = "stale-1", title = "Stale Video"))
                        )
                    )
                )
            )
        )
        advanceUntilIdle()

        assertTrue("Stale discoverRows must not reappear after logout", vm.uiState.value.discoverRows.isEmpty())
    }

    @Test
    fun `re-login after NotAuthenticated reloads Home sections instead of staying empty`() = runTest(testDispatcher) {
        val authFlow = MutableStateFlow<AuthState>(AuthState.NotAuthenticated)
        val vm = buildHomeViewModel(
            authFlow = authFlow,
            discoverResult = Result.success(
                CatalogDiscoverResponseDto(
                    seed = "login-seed",
                    sections = listOf(
                        CatalogDiscoverSectionDto(
                            id = "long_films",
                            title = "Long Films",
                            items = listOf(CatalogVideoItemDto(id = "long-1", title = "Long Movie"))
                        )
                    )
                )
            )
        )
        advanceUntilIdle()
        assertTrue("Logged-out state should start empty", vm.uiState.value.latestSection.items.isEmpty())

        authFlow.value = AuthState.Authenticated(
            serverUrl = "https://hub.example",
            serverName = "Hub",
            accessToken = "tok-login",
            username = "userA",
            userId = "uA"
        )
        advanceUntilIdle()

        assertEquals(listOf("v-latest"), vm.uiState.value.latestSection.items.map { it.id })
        assertEquals(listOf("long-1"), vm.uiState.value.discoverRows.first().items.map { it.id })
    }

    @Test
    fun `late discover_new does not overwrite filtered randomSection when randomUnwatchedOnly is active`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Result<CatalogDiscoverResponseDto>>()
        val authFlow = MutableStateFlow<AuthState>(
            AuthState.Authenticated(
                serverUrl = "https://hub.example",
                serverName = "Hub",
                accessToken = "tok-a",
                username = "userA",
                userId = "uA"
            )
        )
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        every { settingsDataStore.excludedTags } returns flowOf(emptySet())
        every { settingsDataStore.selectedHomeCategoryIds } returns flowOf(emptySet())
        every { settingsDataStore.selectedLibraryId } returns flowOf("lib-1")
        coEvery { settingsDataStore.getSavedLibraryName() } returns "Main"

        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        every { clientManager.currentServerUrl } returns "https://hub.example"
        every { clientManager.getApiOrNull() } returns null

        val fakeLibraryRepo = object : LibraryRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore,
            telegramProgressStore = mockk<TelegramProgressStore>(relaxed = true),
            accountKeyProvider = mockk<AccountKeyProvider>(relaxed = true)
        ) {
            override suspend fun getLatestItems(parentId: String?, limit: Int): Result<List<TvItem>> = Result.success(emptyList())

            override suspend fun getRandomItems(parentId: String?, limit: Int, filters: Set<ItemFilter>): Result<List<TvItem>> = Result.success(listOf(TvItem(id = "unwatched-1", title = "Unwatched", isPlayed = false)))

            override suspend fun getRandomItemsWithSeed(
                parentId: String?,
                limit: Int,
                filters: Set<ItemFilter>,
                seed: String?,
                refresh: Boolean
            ): Result<List<TvItem>> = Result.success(listOf(TvItem(id = "unwatched-1", title = "Unwatched", isPlayed = false)))

            override suspend fun getDiscoverSections(limitPerSection: Int, seed: String?, refresh: Boolean): Result<CatalogDiscoverResponseDto> = gate.await()

            override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> = Result.success(emptyList())
        }
        val fakePersonRepo = object : PersonRepository(clientManager, mockk(relaxed = true), settingsDataStore) {
            override suspend fun getPersons(parentId: String?, startIndex: Int, limit: Int, searchTerm: String?, nameStartsWith: String?): Result<List<TvPerson>> = Result.success(emptyList())

            override suspend fun getRandomPersonsWithPhotos(limit: Int, random: kotlin.random.Random): Result<List<TvPerson>> = Result.success(emptyList())
        }
        val fakeAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { fakeAuthRepo.authState } returns authFlow

        val vm = HomeViewModel(
            libraryRepository = fakeLibraryRepo,
            personRepository = fakePersonRepo,
            settingsDataStore = settingsDataStore,
            clientManager = clientManager,
            authRepository = fakeAuthRepo,
            context = mockk<Application>(relaxed = true)
        ).also { createdViewModels.add(it) }

        testDispatcher.scheduler.runCurrent()
        vm.toggleRandomUnwatchedOnly()
        testDispatcher.scheduler.runCurrent()

        gate.complete(
            Result.success(
                CatalogDiscoverResponseDto(
                    seed = "late",
                    sections = listOf(
                        CatalogDiscoverSectionDto(
                            id = "discover_new",
                            title = "Discover New",
                            items = listOf(CatalogVideoItemDto(id = "watched-overwrite", title = "Watched"))
                        )
                    )
                )
            )
        )
        advanceUntilIdle()

        assertTrue(vm.uiState.value.randomUnwatchedOnly)
        assertEquals(listOf("unwatched-1"), vm.uiState.value.randomSection.items.map { it.id })
        // The heuristic list is not a draw: it gets its own row instead of replacing the sample.
        assertEquals(listOf("discover_new"), vm.uiState.value.discoverRows.map { it.categoryId })
    }
}
