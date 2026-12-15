package com.adulthub.tv.data.api

import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.repository.LibraryRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * Live HTTP contract test against a running combined backend (`codex/rc-080-backend`).
 * Activated when `ADULT_HUB_LIVE_CONTRACT_URL` is set in the environment.
 */
class B16LiveBackendContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun buildApi(baseUrl: String, tokenProvider: () -> String?): AdultHubApi {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val reqBuilder = chain.request().newBuilder()
                tokenProvider()?.let { reqBuilder.header("Authorization", "Bearer $it") }
                chain.proceed(reqBuilder.build())
            }
            .build()
        return Retrofit.Builder()
            .baseUrl(baseUrl.trimEnd('/') + "/")
            .client(okHttp)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(AdultHubApi::class.java)
    }

    @Test
    fun `full live HTTP contract with combined rc-080 backend`() = runTest {
        val baseUrl = System.getenv("ADULT_HUB_LIVE_CONTRACT_URL")
        assumeTrue("ADULT_HUB_LIVE_CONTRACT_URL not set", !baseUrl.isNullOrBlank())
        val serverUrl = baseUrl!!.trimEnd('/')

        var accessToken: String? = null
        val api = buildApi(serverUrl) { accessToken }

        // 1. Login
        val loginRes = api.login(AuthLoginRequestDto(username = "tv_tester", password = "tv_password_123"))
        assertTrue(loginRes.accessToken.isNotBlank())
        accessToken = loginRes.accessToken

        // 2. Discover (with metadata-free video, continue_watching, cross-row dedup)
        val discover = api.getDiscover(limitPerSection = 12, seed = "live-b16", refresh = false)
        assertTrue("Expected non-empty discover sections", discover.sections.isNotEmpty())
        val allDiscoverIds = discover.sections.flatMap { it.items.map { item -> item.id } }
        assertEquals("Discover sections must not repeat IDs", allDiscoverIds.size, allDiscoverIds.toSet().size)

        val mappedItems = discover.sections.flatMap { it.items.map { dto -> dto.toTvItem(serverUrl) } }
        assertTrue("All items must have non-empty display title", mappedItems.all { it.title.isNotBlank() })

        // 3. Similar + reasons
        val similarRich = api.getSimilarVideos("telegram:-1001:1:1001", limit = 6)
        assertTrue("Expected similar items for rich video", similarRich.items.isNotEmpty())
        assertTrue(similarRich.items.first().reasons.isNotEmpty())

        val similarNoMeta = api.getSimilarVideos("telegram:-1001:3:1003", limit = 6)
        assertNotNull(similarNoMeta)

        // 4. Search (title + untitled source_filename/source_text via Agent 1 trigram indexes)
        val searchTitle = api.getVideos(q = "Sunset Road", limit = 10)
        assertTrue(searchTitle.items.any { it.id == "telegram:-1001:1:1001" })

        val searchUntitled = api.getVideos(q = "Beach Walk Clip", limit = 10)
        assertTrue(searchUntitled.items.any { it.id == "telegram:-1001:3:1003" })

        // 5. Seeded random pagination & refresh
        val page1 = api.getVideos(offset = 0, limit = 2, sort = "random", seed = "b16-seed")
        val page2 = api.getVideos(offset = 2, limit = 2, sort = "random", seed = "b16-seed")
        val ids1 = page1.items.map { it.id }.toSet()
        val ids2 = page2.items.map { it.id }.toSet()
        assertTrue("Seeded pages must not overlap", (ids1 intersect ids2).isEmpty())

        val refreshed = api.getVideos(offset = 0, limit = 2, sort = "random", refresh = true)
        assertNotNull(refreshed.seed)
        assertFalse(refreshed.seed == "b16-seed")

        // 6. Artwork (pHash thumbnail 200 & absent 404)
        val http = OkHttpClient()
        val art200 = http.newCall(
            Request.Builder()
                .url("$serverUrl/api/v1/artwork/video/telegram%3A-1001%3A3%3A1003/poster")
                .header("Authorization", "Bearer $accessToken")
                .build()
        ).execute()
        assertEquals(200, art200.code)
        art200.close()

        val art404 = http.newCall(
            Request.Builder()
                .url("$serverUrl/api/v1/artwork/video/telegram%3A-1001%3A4%3A1004/poster")
                .header("Authorization", "Bearer $accessToken")
                .build()
        ).execute()
        assertEquals(404, art404.code)
        art404.close()

        // 7. 401 Unauthorized is NOT swallowed by LibraryRepository fallback
        accessToken = "invalid_token"
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        every { clientManager.getApi() } returns api
        every { clientManager.getApiOrNull() } returns api
        every { clientManager.currentServerUrl } returns serverUrl
        val repo = LibraryRepository(
            clientManager = clientManager,
            settingsDataStore = mockk<SettingsDataStore>(relaxed = true),
            telegramProgressStore = mockk<TelegramProgressStore>(relaxed = true),
            accountKeyProvider = mockk<AccountKeyProvider>(relaxed = true)
        )
        val unauthRandom = repo.getRandomItemsWithSeed(limit = 5)
        assertTrue(unauthRandom.isFailure)
        assertEquals(401, (unauthRandom.exceptionOrNull() as HttpException).code())
    }
}
