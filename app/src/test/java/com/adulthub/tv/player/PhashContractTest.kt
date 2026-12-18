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
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import com.adulthub.tv.data.resolver.PhashGenerationDto
import com.adulthub.tv.data.resolver.PhashGenerationRequest
import com.adulthub.tv.data.resolver.PhashJobDto
import com.adulthub.tv.data.resolver.PhashJobStatusDto
import com.adulthub.tv.data.resolver.ResolverApi
import com.adulthub.tv.data.resolver.ResolverApiClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class PhashContractTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val resolverUrl = "https://resolver.example.org"
    private val fileCounter = AtomicInteger(0)

    private fun session(userId: String = "user-1", token: String = "token-1") = AuthState.Authenticated(
        serverUrl = "https://jellyfin.example.org",
        userId = userId,
        accessToken = token,
        username = userId,
        serverName = "Jellyfin"
    )

    private fun item(index: Int = 1) = TvItem(
        id = "telegram:-100:$index:$index",
        title = "Video $index",
        providerVideoId = "-100:$index:$index",
        runtimeTicks = 600_000_000L
    )

    private fun mockContext() {
        every { context.getString(any()) } returns "message"
        every { context.getString(R.string.phash_timeout) } returns "Video matching timed out"
    }

    private fun authStore(state: MutableStateFlow<AuthState>): AuthDataStore {
        val store = mockk<AuthDataStore>()
        every { store.authState } returns state
        every { store.sessionSnapshot } returns state.map { PersistedSession(it, "marker") }
        coEvery { store.getAuthState() } coAnswers { state.value }
        coEvery { store.getSessionSnapshot() } coAnswers { PersistedSession(state.value, "marker") }
        return store
    }

    private fun clientManager(state: MutableStateFlow<AuthState>): AdultHubClientManager {
        val client = mockk<AdultHubClientManager>()
        every { client.currentAccessToken } answers { (state.value as? AuthState.Authenticated)?.accessToken }
        return client
    }

    private fun settings(): SettingsDataStore {
        val store = mockk<SettingsDataStore>()
        every { store.phashOnPlayback } returns flowOf(true)
        coEvery { store.getResolverBaseUrl() } returns resolverUrl
        coEvery { store.requireAllowedServiceUrl(any()) } returns ServiceUrl(
            normalized = resolverUrl,
            origin = resolverUrl,
            usesCleartext = false
        )
        return store
    }

    private fun apiClient(api: ResolverApi): ResolverApiClient {
        val client = mockk<ResolverApiClient>()
        every { client.create(any()) } returns api
        return client
    }

    private fun jobStore(scope: CoroutineScope, provider: AccountKeyProvider = AccountKeyProvider.ANONYMOUS): PhashJobStore {
        val file = tmpFolder.newFile("phash_${fileCounter.incrementAndGet()}.preferences_pb")
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )
        return PhashJobStore(context, provider, dataStore)
    }

    private fun version(server: String, v1: Boolean = server >= "0.8.6") = VersionDiscoveryDto(
        serverVersion = server,
        endpoints = if (v1) mapOf("video_phash" to "/api/v1/video-phash") else emptyMap()
    )

    private fun createCoordinator(
        api: ResolverApi,
        state: MutableStateFlow<AuthState>,
        auth: AuthDataStore,
        client: AdultHubClientManager,
        settings: SettingsDataStore,
        store: PhashJobStore,
        scope: TestScope,
        accountScope: AccountScope? = AccountScope(auth),
        budget: PhashBudget = PhashBudget()
    ) = PhashCoordinator(
        authDataStore = auth,
        clientManager = client,
        settingsDataStore = settings,
        apiClient = apiClient(api),
        jobStore = store,
        applicationScope = scope.backgroundScope,
        accountScope = accountScope,
        budget = budget,
        context = context,
        endpointResolver = PhashEndpointResolver(apiClient(api), settings),
        nowMs = { scope.testScheduler.currentTime }
    )

    @Test
    fun `a five minute deferred session completes without a false error`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        val scope = this
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } returns PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            val done = scope.testScheduler.currentTime >= 300_000L
            PhashJobStatusDto(
                ok = true,
                job = PhashJobDto(
                    id = "job-1",
                    videoId = "telegram:-100:1:1",
                    state = if (done) "done" else "queued",
                    thumbnailReady = done
                )
            )
        }
        val store = jobStore(backgroundScope)
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        val item = item()

        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(306_000L)
        runCurrent()

        val record = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals("done", record?.state)
        assertNull(record?.errorCode)
        assertTrue(record!!.polls in 60..65)
        assertTrue(coordinator.jobStatuses.value[item.id]?.terminal == true)
        coVerify(exactly = 1) { api.generatePhashV1(any(), any()) }
        coVerify(exactly = 0) { api.generatePhash(any(), any()) }
    }

    @Test
    fun `twenty ninety and one hundred eighty minute sessions end local observation without failed`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } returns PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        val pollTimes = mutableListOf<Long>()
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            pollTimes += testScheduler.currentTime
            PhashJobStatusDto(
                ok = true,
                job = PhashJobDto(
                    id = "job-1",
                    videoId = "telegram:-100:1:1",
                    state = "queued",
                    deferred = true,
                    retryAfterSeconds = 60
                )
            )
        }
        val host = settings()
        val accountScope = AccountScope(auth)
        val manager = clientManager(state)
        val item = item()

        for (minutes in listOf(20, 90, 180)) {
            val before = pollTimes.size
            val store = jobStore(backgroundScope, accountScope)
            val coordinator = createCoordinator(api, state, auth, manager, host, store, this, accountScope)
            val start = testScheduler.currentTime
            coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
            advanceTimeBy(minutes * 60_000L)
            runCurrent()

            val record = store.get(item.id, AccountScope.keyOf(session()))
            assertNotNull(record)
            assertEquals("queued", record?.state)
            assertNull(record?.errorCode)
            assertFalse(record?.polls == 0)
            val sessionPolls = pollTimes.drop(before)
            assertEquals(15, sessionPolls.size)
            assertTrue(sessionPolls.first() - start >= 5_000L)
            assertTrue(sessionPolls.zipWithNext().all { (previous, next) -> next - previous >= 60_000L })
            assertTrue(sessionPolls.last() - start < 900_000L)
            assertFalse(coordinator.jobStatuses.value[item.id]?.terminal == true)
        }
        coVerify(exactly = 3) { api.generatePhashV1(any(), any()) }
        coVerify(exactly = 0) { api.generatePhash(any(), any()) }
    }

    @Test
    fun `the budget of 120 polls survives a restart and never repeats the POST`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var generates = 0
        var polls = 0
        var thumbnails = 0
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            generates += 1
            PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        }
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            polls += 1
            PhashJobStatusDto(
                ok = true,
                job = PhashJobDto(id = "job-1", videoId = "telegram:-100:1:1", state = "processing")
            )
        }
        coEvery { api.getPhashThumbnailV1(any(), any()) } coAnswers {
            thumbnails += 1
            Response.error<okhttp3.ResponseBody>(404, "{}".toResponseBody("application/json".toMediaType()))
        }
        val host = settings()
        val accountScope = AccountScope(auth)
        val store = jobStore(backgroundScope, accountScope)
        val item = item()
        val first = createCoordinator(api, state, auth, clientManager(state), host, store, this, accountScope)

        first.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(610_000L)
        runCurrent()
        val record = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals(1, generates)
        assertEquals(120, polls)
        assertEquals(120, record?.polls)
        assertEquals("processing", record?.state)
        assertNull(record?.errorCode)

        val second = createCoordinator(api, state, auth, clientManager(state), host, store, this, accountScope)
        second.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(1, generates)
        assertEquals(120, polls)
        assertEquals(1, thumbnails)
        val afterRestart = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals("processing", afterRestart?.state)
        assertNull(afterRestart?.errorCode)
        assertFalse(second.jobStatuses.value[item.id]?.terminal == true)
        coVerify(exactly = 1) { api.generatePhashV1(any(), any()) }
    }

    @Test
    fun `a restart in the middle keeps the remaining poll budget`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var generates = 0
        var polls = 0
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            generates += 1
            PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        }
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            polls += 1
            PhashJobStatusDto(ok = true, job = PhashJobDto(id = "job-1", videoId = "telegram:-100:1:1", state = "processing"))
        }
        coEvery { api.getPhashThumbnailV1(any(), any()) } returns
            Response.error<okhttp3.ResponseBody>(404, "{}".toResponseBody("application/json".toMediaType()))
        val host = settings()
        val accountScope = AccountScope(auth)
        val store = jobStore(backgroundScope, accountScope)
        val item = item()
        val budget = PhashBudget(totalLifetimeMs = 900_000L, maxPolls = 3)
        val first = createCoordinator(api, state, auth, clientManager(state), host, store, this, accountScope, budget)
        first.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(5_100L)
        runCurrent()
        val firstRecord = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals(1, polls)
        assertEquals(1, firstRecord?.polls)
        val startedAt = firstRecord?.startedAt
        first.stopObservation(item.id)
        runCurrent()

        val second = createCoordinator(api, state, auth, clientManager(state), host, store, this, accountScope, budget)
        second.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(16_000L)
        runCurrent()
        val finalRecord = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals(1, generates)
        assertEquals(3, polls)
        assertEquals(3, finalRecord?.polls)
        assertEquals(startedAt, finalRecord?.startedAt)
        assertEquals("processing", finalRecord?.state)
        assertNull(finalRecord?.errorCode)
    }

    @Test
    fun `version 0_8_5 uses only the legacy prefix and 0_8_6 uses v1 only`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val host = settings()
        val oldApi = mockk<ResolverApi>(relaxed = true)
        coEvery { oldApi.getVersion() } returns version("0.8.5", v1 = false)
        coEvery { oldApi.generatePhash(any(), any()) } returns PhashGenerationDto(ok = true, jobId = "old", state = "done", alreadyComputed = true)
        val oldStore = jobStore(backgroundScope)
        val oldItem = item(1)
        val oldCoordinator = createCoordinator(oldApi, state, auth, clientManager(state), host, oldStore, this)
        oldCoordinator.enqueueGeneration(oldItem, observedDurationMs = 600_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("done", oldStore.get(oldItem.id, AccountScope.keyOf(session()))?.state)
        coVerify(exactly = 1) { oldApi.generatePhash(any(), any()) }
        coVerify(exactly = 0) { oldApi.generatePhashV1(any(), any()) }

        val newApi = mockk<ResolverApi>(relaxed = true)
        coEvery { newApi.getVersion() } returns version("0.8.6")
        coEvery { newApi.generatePhashV1(any(), any()) } returns PhashGenerationDto(ok = true, jobId = "new", state = "done", alreadyComputed = true)
        val newStore = jobStore(backgroundScope)
        val newCoordinator = createCoordinator(newApi, state, auth, clientManager(state), host, newStore, this)
        newCoordinator.enqueueGeneration(item(2), observedDurationMs = 600_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("done", newStore.get(item(2).id, AccountScope.keyOf(session()))?.state)
        coVerify(exactly = 1) { newApi.generatePhashV1(any(), any()) }
        coVerify(exactly = 0) { newApi.generatePhash(any(), any()) }
    }

    @Test
    fun `a disabled feature 404 does not fall back to legacy or post again`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var generates = 0
        coEvery { api.getVersion() } throws IOException("version unavailable")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            generates += 1
            throw HttpException(
                Response.error<okhttp3.ResponseBody>(
                    404,
                    """{"error":"Fingerprint generation is disabled."}""".toResponseBody("application/json".toMediaType())
                )
            )
        }
        val store = jobStore(backgroundScope)
        val item = item()
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        val record = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals("unavailable", record?.state)
        assertEquals("http_404", record?.errorCode)
        assertEquals(1, generates)
        coVerify(exactly = 0) { api.generatePhash(any(), any()) }

        val restarted = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        restarted.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(1, generates)
        assertEquals("unavailable", store.get(item.id, AccountScope.keyOf(session()))?.state)
    }

    @Test
    fun `only an unambiguous missing v1 route falls back to the legacy POST once`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var v1Calls = 0
        var legacyCalls = 0
        coEvery { api.getVersion() } throws IOException("version unavailable")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            v1Calls += 1
            throw HttpException(Response.error<okhttp3.ResponseBody>(405, "".toResponseBody("application/json".toMediaType())))
        }
        coEvery { api.generatePhash(any(), any()) } coAnswers {
            legacyCalls += 1
            PhashGenerationDto(ok = true, jobId = "job-old", state = "done", alreadyComputed = true)
        }
        val store = jobStore(backgroundScope)
        val item = item()
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, v1Calls)
        assertEquals(1, legacyCalls)
        val record = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals("done", record?.state)
        assertEquals("legacy", record?.apiMode)
    }

    @Test
    fun `a network failure on generate keeps submitting and a restart never posts again`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var generates = 0
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            generates += 1
            throw IOException("connection reset")
        }
        coEvery { api.getPhashThumbnailV1(any(), any()) } returns
            Response.error<okhttp3.ResponseBody>(404, "{}".toResponseBody("application/json".toMediaType()))
        val host = settings()
        val store = jobStore(backgroundScope)
        val item = item()
        val first = createCoordinator(api, state, auth, clientManager(state), host, store, this)
        first.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        val record = store.get(item.id, AccountScope.keyOf(session()))
        assertEquals("submitting", record?.state)
        assertEquals(1, generates)

        val second = createCoordinator(api, state, auth, clientManager(state), host, store, this)
        second.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(1, generates)
        assertEquals("submitting", store.get(item.id, AccountScope.keyOf(session()))?.state)
        coVerify(exactly = 0) { api.generatePhash(any(), any()) }
    }

    @Test
    fun `a transient status network outage backs off and still completes`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        var generates = 0
        var polls = 0
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            generates += 1
            PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        }
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            polls += 1
            if (polls == 1) throw IOException("temporary outage")
            PhashJobStatusDto(ok = true, job = PhashJobDto(id = "job-1", videoId = "telegram:-100:1:1", state = "done"))
        }
        val store = jobStore(backgroundScope)
        val item = item()
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(1, generates)
        assertEquals(2, polls)
        assertEquals("done", store.get(item.id, AccountScope.keyOf(session()))?.state)
    }

    @Test
    fun `more than eight queued tasks are all handled without starvation`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session())
        val auth = authStore(state)
        val api = mockk<ResolverApi>(relaxed = true)
        val generated = mutableListOf<String>()
        var polls = 0
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } coAnswers {
            val body = secondArg<PhashGenerationRequest>()
            generated += body.videoId
            PhashGenerationDto(ok = true, jobId = "job:${body.videoId}", state = "queued")
        }
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            polls += 1
            val jobId = secondArg<String>()
            val videoId = jobId.removePrefix("job:")
            PhashJobStatusDto(ok = true, job = PhashJobDto(id = jobId, videoId = videoId, state = "done"))
        }
        val store = jobStore(backgroundScope)
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this)
        val items = (1..10).map { item(it) }
        items.forEach { coordinator.enqueueGeneration(it, observedDurationMs = 600_000L) }
        advanceTimeBy(6_000L)
        runCurrent()

        assertEquals(10, generated.size)
        assertEquals(10, polls)
        items.forEach { item ->
            assertEquals("done", store.get(item.id, AccountScope.keyOf(session()))?.state)
        }
    }

    @Test
    fun `account switch cancels observation and ignores a late response of account A`() = runTest(timeout = 120.seconds) {
        mockContext()
        val state = MutableStateFlow<AuthState>(session("user-a", "token-a"))
        val auth = authStore(state)
        val accountScope = AccountScope(auth)
        val api = mockk<ResolverApi>(relaxed = true)
        val pending = CompletableDeferred<PhashJobStatusDto>()
        val pollStarted = CompletableDeferred<Unit>()
        coEvery { api.getVersion() } returns version("0.8.6")
        coEvery { api.generatePhashV1(any(), any()) } returns PhashGenerationDto(ok = true, jobId = "job-1", state = "queued")
        coEvery { api.getPhashJobV1(any(), any()) } coAnswers {
            pollStarted.complete(Unit)
            pending.await()
        }
        val store = jobStore(backgroundScope, accountScope)
        val item = item()
        val coordinator = createCoordinator(api, state, auth, clientManager(state), settings(), store, this, accountScope)

        coordinator.enqueueGeneration(item, observedDurationMs = 600_000L)
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(pollStarted.isCompleted)

        state.value = session("user-b", "token-b")
        runCurrent()
        pending.complete(
            PhashJobStatusDto(ok = true, job = PhashJobDto(id = "job-1", videoId = item.id, state = "done"))
        )
        advanceTimeBy(6_000L)
        runCurrent()

        assertEquals("queued", store.get(item.id, AccountScope.keyOf(session("user-a", "token-a")))?.state)
        assertNull(store.get(item.id, AccountScope.keyOf(session("user-b", "token-b"))))
        coVerify(exactly = 1) { api.generatePhashV1(any(), any()) }
    }
}
