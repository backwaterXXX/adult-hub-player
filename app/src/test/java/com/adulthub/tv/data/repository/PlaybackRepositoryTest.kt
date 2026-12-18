package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.PlaybackDescriptorDto
import com.adulthub.tv.data.api.PlaybackQualityReportV2Dto
import com.adulthub.tv.data.api.PlaybackRenditionDto
import com.adulthub.tv.data.api.VersionDiscoveryDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.PlayMethod
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.network.ServiceUrl
import com.adulthub.tv.data.resolver.VideoVariantsResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlaybackRepositoryTest {

    @Test
    fun `resolvePlaybackInfo resolves descriptor into PlaybackInfo with same origin stream`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        val serverOrigin = "https://adulthub.example.com"
        every { clientManager.getApi() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = serverOrigin,
            accessToken = "test-token",
            userId = "user-123",
            username = "testuser"
        )
        every { clientManager.currentServerUrl } returns serverOrigin
        every { clientManager.currentAccessToken } returns "test-token"
        coEvery { settingsDataStore.requireAllowedServiceUrl(any(), any()) } returns ServiceUrl(
            normalized = serverOrigin,
            origin = serverOrigin,
            usesCleartext = false
        )

        val descriptor = PlaybackDescriptorDto(
            videoId = "video-123",
            streamPath = "api/v1/playback/stream/video-123",
            mimeType = "video/mp4",
            durationSeconds = 120.0,
            fileSizeBytes = 50000000L
        )
        coEvery { mockApi.getPlaybackDescriptor("video-123") } returns descriptor

        val repository = PlaybackRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore
        )

        val item = TvItem(id = "video-123", title = "Test Movie")
        val result = repository.resolvePlaybackInfo(item)

        assertTrue(result.isSuccess)
        val info = result.getOrThrow()
        assertEquals("video-123", info.itemId)
        assertEquals("https://adulthub.example.com/api/v1/playback/stream/video-123", info.streamUrl)
        assertEquals(PlayMethod.DIRECT_PLAY, info.playMethod)
        assertEquals(mapOf("Authorization" to "Bearer test-token"), info.headers)
        assertEquals(120000L, info.durationMs)
    }

    @Test
    fun `resolvePlaybackInfo fails when no session snapshot exists and does not fall back to resolver url`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApi() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns null
        every { clientManager.currentServerUrl } returns null
        coEvery { settingsDataStore.getResolverBaseUrl() } returns "https://resolver.example.com"

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        val result = repository.resolvePlaybackInfo(TvItem(id = "video-123", title = "Test"))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        coVerify(exactly = 0) { settingsDataStore.getResolverBaseUrl() }
    }

    @Test
    fun `resolvePlaybackInfo resolves canonical Telegram catalogue ids`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        // Adult Hub v1 catalogue ids are provider ids; they must reach the descriptor endpoint.
        val canonicalId = "telegram:-100123:456:789"
        val serverOrigin = "https://adulthub.example.com"
        every { clientManager.getApi() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = serverOrigin,
            accessToken = "test-token",
            userId = "user-123",
            username = "testuser"
        )
        every { clientManager.currentServerUrl } returns serverOrigin
        every { clientManager.currentAccessToken } returns "test-token"
        coEvery { settingsDataStore.requireAllowedServiceUrl(any(), any()) } returns ServiceUrl(
            normalized = serverOrigin,
            origin = serverOrigin,
            usesCleartext = false
        )
        coEvery { mockApi.getPlaybackDescriptor(canonicalId) } returns PlaybackDescriptorDto(
            videoId = canonicalId,
            streamPath = "api/v1/playback/stream/telegram:-100123:456:789",
            mimeType = "video/mp4",
            durationSeconds = 60.0
        )

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        val result = repository.resolvePlaybackInfo(TvItem(id = canonicalId, title = "Tg"))

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { mockApi.getPlaybackDescriptor(canonicalId) }
    }

    @Test
    fun `reportPlaybackProgress and stop do not mark already played video unwatched`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApi() } returns mockApi
        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token",
            userId = "u1"
        )
        every { clientManager.createApi("https://adulthub.example.com", "token") } returns mockApi
        coEvery { settingsDataStore.requireAllowedServiceUrl(any(), any()) } returns com.adulthub.tv.data.network.ServiceUrl(
            normalized = "https://adulthub.example.com",
            origin = "https://adulthub.example.com",
            usesCleartext = false
        )
        coEvery { mockApi.getPlaybackDescriptor("v-already-played") } returns PlaybackDescriptorDto(
            videoId = "v-already-played",
            streamPath = "stream",
            durationSeconds = 100.0
        )

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        repository.resolvePlaybackInfo(TvItem(id = "v-already-played", title = "Movie", isPlayed = true))

        repository.reportPlaybackProgress(
            itemId = "v-already-played",
            mediaSourceId = null,
            positionTicks = 10L * 10_000_000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY
        )

        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "v-already-played",
                body = match { it.positionSeconds == 10 && it.isPlayed }
            )
        }
    }

    @Test
    fun `reportPlaybackProgress reports canonical Telegram catalogue ids`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token",
            userId = "u1"
        )
        every { clientManager.createApi(any(), any()) } returns mockApi

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        val canonicalId = "telegram:-100123:456:789"
        val result = repository.reportPlaybackProgress(
            itemId = canonicalId,
            mediaSourceId = null,
            positionTicks = 10_000_000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY
        )

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(videoId = canonicalId, body = any())
        }
    }

    @Test
    fun `a report of a session that ended is not written into the next account`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi
        // The next account is signed in while the report of the previous one waits.
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token-b",
            userId = "user-b",
            generation = 2
        )

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        val result = repository.reportPlaybackStopped(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 20L * 10_000_000L,
            owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        )

        assertTrue(result.isSuccess)
        coVerify(exactly = 0) { mockApi.putWatchProgress(any(), any()) }
    }

    @Test
    fun `a report of the running session reaches the server`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi
        // A token refresh keeps the identity of the session, so the report still counts.
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token-a",
            userId = "user-a",
            generation = 1
        )
        every { clientManager.createApi("https://adulthub.example.com", "token-a") } returns mockApi

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        repository.reportPlaybackStopped(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 20L * 10_000_000L,
            owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        )

        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "video-123",
                body = match { it.positionSeconds == 20 }
            )
        }
    }

    @Test
    fun `a report is sent with the token of the session that owns it`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token-a",
            userId = "user-a",
            generation = 1
        )
        every { clientManager.createApi("https://adulthub.example.com", "token-a") } returns mockApi
        every { clientManager.getApiOrNull() } returns mockk(relaxed = true)

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        repository.reportPlaybackProgress(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 30L * 10_000_000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY,
            owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        )

        // The write is pinned to the token that was checked, so a sign-in that lands
        // between the check and the request cannot receive the previous position.
        coVerify(exactly = 1) { clientManager.createApi("https://adulthub.example.com", "token-a") }
        verify(exactly = 0) { clientManager.getApiOrNull() }
        coVerify(exactly = 1) { mockApi.putWatchProgress(videoId = "video-123", body = any()) }
    }

    @Test
    fun `a report of a signed-out session is not sent`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getSessionSnapshot() } returns null
        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.createApi(any(), any()) } returns mockApi

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        repository.reportPlaybackStopped(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 20L * 10_000_000L,
            owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)
        )

        coVerify(exactly = 0) { mockApi.putWatchProgress(any(), any()) }
        verify(exactly = 0) { clientManager.createApi(any(), any()) }
    }

    @Test
    fun `resolvePlaybackInfo rethrows CancellationException`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApi() } returns mockApi
        coEvery { mockApi.getPlaybackDescriptor(any()) } throws CancellationException("Cancelled")

        val repository = PlaybackRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore
        )

        try {
            repository.resolvePlaybackInfo(TvItem(id = "v-1", title = "Title"))
            fail("Expected CancellationException to be rethrown")
        } catch (e: CancellationException) {
            assertEquals("Cancelled", e.message)
        }
    }

    @Test
    fun `playback quality capability uses metrics_version 2 and sends the partial v2 body`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)
        val owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 1)

        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token-a",
            userId = "user-a",
            generation = 1
        )
        every { clientManager.createApi("https://adulthub.example.com", "token-a") } returns mockApi
        every { clientManager.currentSessionIdentity() } returns owner
        coEvery { mockApi.getVersion() } returns VersionDiscoveryDto(
            serverVersion = "0.8.6",
            capabilities = mapOf("playback_quality_metrics_version" to JsonPrimitive(2))
        )

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        assertEquals(2, repository.playbackQualityMetricsVersion(owner))
        assertEquals(2, repository.playbackQualityMetricsVersion(owner))
        coVerify(exactly = 1) { mockApi.getVersion() }

        val report = PlaybackQualityReportV2Dto(
            sessionId = "session-12345678",
            started = true,
            firstFrameMs = 850
        )
        assertTrue(repository.reportPlaybackQualityV2(report, owner).isSuccess)
        coVerify(exactly = 1) { mockApi.reportPlaybackQualityV2(report) }
        coVerify(exactly = 0) { mockApi.reportPlaybackQuality(any()) }
    }

    @Test
    fun `playback quality capability stays on v1 for an older server`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)
        val owner = SessionIdentity("https://adulthub.example.com", "user-a", generation = 2)
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token-a",
            userId = "user-a",
            generation = 2
        )
        every { clientManager.createApi("https://adulthub.example.com", "token-a") } returns mockApi
        every { clientManager.currentSessionIdentity() } returns owner
        coEvery { mockApi.getVersion() } returns VersionDiscoveryDto(serverVersion = "0.8.5", capabilities = emptyMap())
        val repository = PlaybackRepository(clientManager, settingsDataStore)
        assertEquals(1, repository.playbackQualityMetricsVersion(owner))
    }

    @Test
    fun `fetchVideoVariants returns renditions from Adult Hub descriptor`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi

        val descriptor = PlaybackDescriptorDto(
            videoId = "video-123",
            streamPath = "api/v1/playback/stream/video-123",
            renditions = listOf(
                PlaybackRenditionDto(
                    id = "orig",
                    label = "Original",
                    isDefault = true,
                    streamPath = "api/v1/playback/stream/video-123?res=orig"
                ),
                PlaybackRenditionDto(
                    id = "720p",
                    label = "720p",
                    isDefault = false,
                    streamPath = "api/v1/playback/stream/video-123?res=720p"
                )
            )
        )
        coEvery { mockApi.getPlaybackDescriptor("video-123", null, true) } returns descriptor

        val repository = PlaybackRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore
        )

        val variantsResult = repository.fetchVideoVariants("video-123")
        assertTrue(variantsResult is VideoVariantsResult.Available)
        val variants = (variantsResult as VideoVariantsResult.Available).variants
        assertEquals(2, variants.size)
        assertEquals("orig", variants[0].id)
        assertTrue(variants[0].isOriginal)
        assertEquals("720p", variants[1].id)
    }

    @Test
    fun `playback reporting delegates to Adult Hub API putWatchProgress`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token",
            userId = "u1"
        )
        every { clientManager.createApi(any(), any()) } returns mockApi

        val repository = PlaybackRepository(
            clientManager = clientManager,
            settingsDataStore = settingsDataStore
        )

        val startResult = repository.reportPlaybackStart(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 50000000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY
        )
        assertTrue(startResult.isSuccess)

        val progressResult = repository.reportPlaybackProgress(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 120000000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY
        )
        assertTrue(progressResult.isSuccess)
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "video-123",
                body = match { it.positionSeconds == 12 && !it.isPlayed }
            )
        }

        val stopResult = repository.reportPlaybackStopped(
            itemId = "video-123",
            mediaSourceId = null,
            positionTicks = 200000000L
        )
        assertTrue(stopResult.isSuccess)
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "video-123",
                body = match { it.positionSeconds == 20 }
            )
        }
    }

    @Test
    fun `fetchVideoVariants returns OriginalOnly when descriptor has empty renditions`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApiOrNull() } returns mockApi
        coEvery { mockApi.getPlaybackDescriptor("video-plain", null, true) } returns PlaybackDescriptorDto(
            videoId = "video-plain",
            streamPath = "stream",
            renditions = emptyList()
        )

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        val result = repository.fetchVideoVariants("video-plain")
        assertTrue(result is VideoVariantsResult.OriginalOnly)
    }

    @Test
    fun `resolvePlaybackInfo duration is carried into progress reports and marks watched at 90 percent`() = runTest {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        val settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
        val mockApi = mockk<AdultHubApi>(relaxed = true)

        every { clientManager.getApi() } returns mockApi
        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.getSessionSnapshot() } returns com.adulthub.tv.data.api.ClientSession(
            serverUrl = "https://adulthub.example.com",
            accessToken = "token",
            userId = "u1"
        )
        every { clientManager.createApi(any(), any()) } returns mockApi
        every { clientManager.currentServerUrl } returns "https://adulthub.example.com"
        coEvery { settingsDataStore.requireAllowedServiceUrl(any(), any()) } returns com.adulthub.tv.data.network.ServiceUrl(
            normalized = "https://adulthub.example.com",
            origin = "https://adulthub.example.com",
            usesCleartext = false
        )

        val descriptor = PlaybackDescriptorDto(
            videoId = "v-long",
            streamPath = "stream",
            durationSeconds = 100.0
        )
        coEvery { mockApi.getPlaybackDescriptor("v-long") } returns descriptor

        val repository = PlaybackRepository(clientManager, settingsDataStore)
        repository.resolvePlaybackInfo(TvItem(id = "v-long", title = "Long Video"))

        // Report progress at 50s (50% -> not played, duration = 100)
        repository.reportPlaybackProgress(
            itemId = "v-long",
            mediaSourceId = null,
            positionTicks = 50L * 10_000_000L,
            canSeek = true,
            playMethod = PlayMethod.DIRECT_PLAY
        )
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "v-long",
                body = match { it.positionSeconds == 50 && it.durationSeconds == 100 && !it.isPlayed }
            )
        }

        // Report stop at 95s (95% -> isPlayed = true, duration = 100)
        repository.reportPlaybackStopped(
            itemId = "v-long",
            mediaSourceId = null,
            positionTicks = 95L * 10_000_000L
        )
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "v-long",
                body = match { it.positionSeconds == 95 && it.durationSeconds == 100 && it.isPlayed }
            )
        }
    }
}
