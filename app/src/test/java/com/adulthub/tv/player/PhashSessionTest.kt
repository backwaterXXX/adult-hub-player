package com.adulthub.tv.player

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.VersionDiscoveryDto
import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.AuthDataStore
import com.adulthub.tv.data.local.PersistedSession
import com.adulthub.tv.data.local.PhashJobStore
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.network.ServiceUrl
import com.adulthub.tv.data.resolver.PhashGenerationDto
import com.adulthub.tv.data.resolver.PhashJobDto
import com.adulthub.tv.data.resolver.PhashJobStatusDto
import com.adulthub.tv.data.resolver.ResolverApi
import com.adulthub.tv.data.resolver.ResolverApiClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A resolver task belongs to the session that started it.
 *
 * The task must not continue with the token or the Resolver of a newer session,
 * and its state must not be written into the account of the newer session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhashSessionTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var jobStore: PhashJobStore
    private lateinit var authState: MutableStateFlow<AuthState>
    private lateinit var accountScope: AccountScope

    private val firstSession = AuthState.Authenticated(
        serverUrl = "https://jellyfin.example.org",
        userId = "user-1",
        accessToken = "token-one",
        username = "user",
        serverName = "Jellyfin"
    )

    @Before
    fun setUp() {
        authState = MutableStateFlow(firstSession)
        accountScope = AccountScope(authDataStore(authState))
        every { context.getString(R.string.phash_timeout) } returns "Video matching timed out"
    }

    private fun createJobStore(scope: kotlinx.coroutines.CoroutineScope): PhashJobStore {
        val testFile = tmpFolder.newFile("phash_jobs.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { testFile }
        )
        jobStore = PhashJobStore(context, accountScope, dataStore)
        return jobStore
    }

    private fun authDataStore(state: MutableStateFlow<AuthState>): AuthDataStore {
        val store = mockk<AuthDataStore>()
        val marker = "sign-in-marker"
        every { store.authState } returns state
        every { store.sessionSnapshot } returns state.map { PersistedSession(it, marker) }
        coEvery { store.getAuthState() } coAnswers { state.value }
        coEvery { store.getSessionSnapshot() } coAnswers { PersistedSession(state.value, marker) }
        return store
    }

    @Test
    fun `a task of an older session is not written into the account of the newer session`() = runTest(timeout = 120.seconds) {
        val tokenRequests = mutableListOf<String>()
        val api = mockk<ResolverApi>()
        coEvery { api.getVersion() } returns VersionDiscoveryDto(
            serverVersion = "0.8.6",
            endpoints = mapOf("video_phash" to "/api/v1/video-phash")
        )
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            tokenRequests += firstArg<String>()
            PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        }
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            tokenRequests += firstArg<String>()
            PhashJobStatusDto(
                ok = true,
                job = PhashJobDto(id = "job-1", videoId = "telegram:-100:1:1", state = "processing")
            )
        }
        val apiClient = mockk<ResolverApiClient>()
        every { apiClient.create(any()) } returns api

        val authDataStore = authDataStore(authState)
        val adultHubClientManager = mockk<AdultHubClientManager>()
        every { adultHubClientManager.currentAccessToken } returns "token-one"

        val settingsDataStore = mockk<SettingsDataStore>()
        every { settingsDataStore.phashOnPlayback } returns flowOf(true)
        coEvery { settingsDataStore.getResolverBaseUrl() } returns "https://resolver.example.org"
        coEvery { settingsDataStore.requireAllowedServiceUrl(any()) } returns ServiceUrl(
            normalized = "https://resolver.example.org",
            origin = "https://resolver.example.org",
            usesCleartext = false
        )

        val jobStore = createJobStore(backgroundScope)
        val coordinator = PhashCoordinator(
            authDataStore = authDataStore,
            clientManager = adultHubClientManager,
            settingsDataStore = settingsDataStore,
            apiClient = apiClient,
            jobStore = jobStore,
            applicationScope = backgroundScope,
            accountScope = accountScope,
            context = context
        )

        val item = TvItem(
            id = "telegram:-100:1:1",
            title = "Video",
            providerVideoId = "-100:1:1",
            runtimeTicks = 600_000_000L
        )

        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(6_000L)
        runCurrent()

        // The task of the first session belongs to the first account.
        val firstAccountKey = AccountScope.keyOf(firstSession)
        assertNotNull(jobStore.get(item.id, firstAccountKey))

        // A new session of another account starts.
        val secondSession = AuthState.Authenticated(
            serverUrl = "https://jellyfin.example.org",
            userId = "user-2",
            accessToken = "token-two",
            username = "other",
            serverName = "Jellyfin"
        )
        authState.value = secondSession
        runCurrent()
        advanceTimeBy(6_000L)
        runCurrent()

        // The state of the old task stays with its account and does not appear for
        // the account of the new session.
        val secondAccountKey = AccountScope.keyOf(secondSession)
        assertNull(jobStore.get(item.id, secondAccountKey))
        assertNotNull(jobStore.get(item.id, firstAccountKey))

        // Every authenticated request stayed on the token of the first session.
        val authenticatedRequests = tokenRequests.filter { it.isNotBlank() }
        assertTrue(authenticatedRequests.isNotEmpty())
        assertTrue(authenticatedRequests.all { it == "Bearer token-one" })
    }

    @Test
    fun `a task that used up its budget ends observation without marking it failed`() = runTest(timeout = 120.seconds) {
        val api = mockk<ResolverApi>()
        coEvery { api.getVersion() } returns com.adulthub.tv.data.api.VersionDiscoveryDto(
            serverVersion = "0.8.6",
            endpoints = mapOf("video_phash" to "/api/v1/video-phash")
        )
        coEvery { api.generatePhashV1(any(), any()) } returns PhashGenerationDto(
            ok = true,
            jobId = "job-1",
            state = "queued"
        )
        coEvery { api.getPhashJobV1(any(), any()) } returns PhashJobStatusDto(
            ok = true,
            job = PhashJobDto(
                id = "job-1",
                videoId = "telegram:-100:1:1",
                state = "processing"
            )
        )
        coEvery { api.getPhashThumbnailV1(any(), any()) } returns retrofit2.Response.error<okhttp3.ResponseBody>(
            404,
            "{}".toResponseBody("application/json".toMediaType())
        )
        val apiClient = mockk<ResolverApiClient>()
        every { apiClient.create(any()) } returns api

        val authDataStore = authDataStore(authState)
        val adultHubClientManager = mockk<AdultHubClientManager>()
        every { adultHubClientManager.currentAccessToken } returns "token-one"

        val settingsDataStore = mockk<SettingsDataStore>()
        every { settingsDataStore.phashOnPlayback } returns flowOf(true)
        coEvery { settingsDataStore.getResolverBaseUrl() } returns "https://resolver.example.org"
        coEvery { settingsDataStore.requireAllowedServiceUrl(any()) } returns ServiceUrl(
            normalized = "https://resolver.example.org",
            origin = "https://resolver.example.org",
            usesCleartext = false
        )

        val jobStore = createJobStore(backgroundScope)
        val coordinator = PhashCoordinator(
            authDataStore = authDataStore,
            clientManager = adultHubClientManager,
            settingsDataStore = settingsDataStore,
            apiClient = apiClient,
            jobStore = jobStore,
            applicationScope = backgroundScope,
            accountScope = accountScope,
            // One status request is allowed, so the budget is used up with it.
            budget = PhashBudget(totalLifetimeMs = 600_000L, maxPolls = 1),
            context = context
        )

        val item = TvItem(
            id = "telegram:-100:1:1",
            title = "Video",
            providerVideoId = "-100:1:1",
            runtimeTicks = 600_000_000L
        )

        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(6_000L)

        // The end of the local budget neither marks the server task failed nor
        // removes it; the next visit can still discover a ready thumbnail.
        val accountKey = AccountScope.keyOf(firstSession)
        val record = jobStore.get(item.id, accountKey)
        assertEquals("processing", record?.state)
        assertNull(record?.errorCode)
        assertEquals(1, record?.polls)

        // The status ends local observation locally and is not an error.
        val status = coordinator.jobStatuses.value[item.id]
        assertNotNull(status)
        assertTrue(!status!!.terminal)

        // The task was polled once only and posted once only.
        coVerify(exactly = 1) { api.getPhashJobV1(any(), any()) }
        coVerify(exactly = 1) { api.generatePhashV1(any(), any()) }
    }

    @Test
    fun `the account key of a session differs from the key of another account`() {
        val secondSession = AuthState.Authenticated(
            serverUrl = "https://jellyfin.example.org",
            userId = "user-2",
            accessToken = "token-two",
            username = "other",
            serverName = "Jellyfin"
        )

        val first = PersistedSession(firstSession, marker = "marker-one")
        val second = PersistedSession(secondSession, marker = "marker-two")

        assertTrue(AccountScope.keyOf(firstSession) != AccountScope.keyOf(secondSession))
        assertTrue(AccountScope.markerOf(first) != AccountScope.markerOf(second))
        assertEquals(AccountScope.markerOf(first), AccountScope.markerOf(first))
    }

    @Test
    fun `a store without a session writes into the anonymous namespace`() = runTest(timeout = 120.seconds) {
        val jobStore = createJobStore(backgroundScope)
        val anonymousStore = PhashJobStore(context, AccountKeyProvider.ANONYMOUS, dataStore)

        assertNull(anonymousStore.get("video-1"))
        anonymousStore.save(
            com.adulthub.tv.data.local.StoredPhashJob(videoId = "video-1", state = "queued")
        )

        assertNotNull(anonymousStore.get("video-1"))
        assertNull(jobStore.get("video-1"))
    }
}
