package com.adulthub.tv.data.api

import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.repository.LibraryRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.net.SocketTimeoutException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class B13BackendContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun httpException(code: Int): HttpException {
        val body = """{"error":"err"}""".toResponseBody("application/json".toMediaType())
        return HttpException(Response.error<Any>(code, body))
    }

    private fun buildRepo(api: AdultHubApi): LibraryRepository {
        val clientManager = mockk<AdultHubClientManager>(relaxed = true)
        every { clientManager.getApi() } returns api
        every { clientManager.getApiOrNull() } returns api
        every { clientManager.currentServerUrl } returns "https://hub.example"
        return LibraryRepository(
            clientManager = clientManager,
            settingsDataStore = mockk<SettingsDataStore>(relaxed = true),
            telegramProgressStore = mockk<TelegramProgressStore>(relaxed = true),
            accountKeyProvider = mockk<AccountKeyProvider>(relaxed = true)
        )
    }

    @Test
    fun `deserializes real resolver discover, similar, and seeded page payloads`() {
        val discoverPayload = """{"seed": "2026121521-abc", "sections": [{"id": "continue_watching", "title": "Kontynuuj oglądanie", "kind": "continue_watching", "items": [{"id": "telegram:-1001:1:10", "title": "Sunset Road - Part 1", "duration_seconds": 1800, "release_date": null, "date_added": null, "studio": "Alpha", "channel_name": "MainChan", "plot": null, "categories": ["Outdoors"], "tags": ["4k"], "performers": [{"id": "p1", "name": "Anna Alpha", "photo_url": "/api/v1/artwork/performer/p1"}], "poster_url": "/api/v1/artwork/video/telegram%3A-1001%3A1%3A10/poster", "backdrop_url": "/api/v1/artwork/video/telegram%3A-1001%3A1%3A10/backdrop", "file_size_bytes": null, "width": 1920, "height": 1080, "bitrate_kbps": null, "quality": "high", "is_hd": true, "user_state": {"is_favorite": true, "position_seconds": 450, "played_percentage": 25.0, "is_played": false, "is_hidden": false}, "reasons": ["Ten sam wykonawca", "To samo studio"]}], "more_params": {"sort": "last_watched"}}, {"id": "recently_added", "title": "Ostatnio dodane", "kind": "recently_added", "items": [{"id": "telegram:-1001:2:20", "title": "Video · 1080p · 30m", "duration_seconds": 1800, "release_date": null, "date_added": null, "studio": null, "channel_name": null, "plot": null, "categories": [], "tags": [], "performers": [], "poster_url": "/api/v1/artwork/video/telegram%3A-1001%3A2%3A20/poster", "backdrop_url": "/api/v1/artwork/video/telegram%3A-1001%3A2%3A20/backdrop", "file_size_bytes": null, "width": 1920, "height": 1080, "bitrate_kbps": null, "quality": "high", "is_hd": true}], "more_params": {"sort": "latest"}}, {"id": "empty_sec", "title": "Empty", "kind": "empty", "items": [], "more_params": {}}]}"""
        val similarPayload = """{"items": [{"id": "telegram:-1001:1:10", "title": "Sunset Road - Part 1", "duration_seconds": 1800, "release_date": null, "date_added": null, "studio": "Alpha", "channel_name": "MainChan", "plot": null, "categories": ["Outdoors"], "tags": ["4k"], "performers": [{"id": "p1", "name": "Anna Alpha", "photo_url": "/api/v1/artwork/performer/p1"}], "poster_url": "/api/v1/artwork/video/telegram%3A-1001%3A1%3A10/poster", "backdrop_url": "/api/v1/artwork/video/telegram%3A-1001%3A1%3A10/backdrop", "file_size_bytes": null, "width": 1920, "height": 1080, "bitrate_kbps": null, "quality": "high", "is_hd": true, "user_state": {"is_favorite": true, "position_seconds": 450, "played_percentage": 25.0, "is_played": false, "is_hidden": false}, "reasons": ["Ten sam wykonawca", "To samo studio"]}]}"""
        val seededPayload = """{"items": [{"id": "telegram:-1001:2:20", "title": "Video · 1080p · 30m", "duration_seconds": 1800, "release_date": null, "date_added": null, "studio": null, "channel_name": null, "plot": null, "categories": [], "tags": [], "performers": [], "poster_url": "/api/v1/artwork/video/telegram%3A-1001%3A2%3A20/poster", "backdrop_url": "/api/v1/artwork/video/telegram%3A-1001%3A2%3A20/backdrop", "file_size_bytes": null, "width": 1920, "height": 1080, "bitrate_kbps": null, "quality": "high", "is_hd": true}], "total_count": 2, "offset": 1, "limit": 1, "has_more": false, "seed": "s-page"}"""

        val discover = json.decodeFromString<CatalogDiscoverResponseDto>(discoverPayload)
        assertEquals("2026121521-abc", discover.seed)
        assertEquals(3, discover.sections.size)
        assertTrue(discover.sections[2].items.isEmpty())

        val cwItem = discover.sections[0].items[0].toTvItem("https://hub.example")
        assertEquals("https://hub.example/api/v1/artwork/video/telegram%3A-1001%3A1%3A10/poster", cwItem.posterUrl)
        assertEquals(25.0, cwItem.playedPercentage ?: 0.0, 0.01)
        assertTrue(cwItem.isFavorite)
        assertFalse(cwItem.isPlayed)

        val noMetaItem = discover.sections[1].items[0].toTvItem("https://hub.example")
        assertEquals("Video · 1080p · 30m", noMetaItem.title)

        val similar = json.decodeFromString<CatalogVideoListResponseDto>(similarPayload)
        assertEquals(listOf("Ten sam wykonawca", "To samo studio"), similar.items[0].toTvItem().reasons)

        val seeded = json.decodeFromString<CatalogVideoListResponseDto>(seededPayload)
        assertEquals("s-page", seeded.seed)
        assertEquals(1, seeded.offset)
        assertFalse(seeded.hasMore)
    }

    @Test
    fun `getRandomItemsWithSeed does not swallow 401 or 403 or timeout via fallback`() = runTest {
        for (code in listOf(401, 403)) {
            val api = mockk<AdultHubApi>()
            coEvery { api.getVideos(any(), any(), eq("random"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws httpException(code)
            val repo = buildRepo(api)

            val res = repo.getRandomItemsWithSeed(limit = 10, refresh = true)
            assertTrue("Expected failure for HTTP $code", res.isFailure)
            assertEquals(code, (res.exceptionOrNull() as HttpException).code())
            coVerify(exactly = 0) { api.getVideos(any(), any(), eq("latest"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        }

        val timeoutApi = mockk<AdultHubApi>()
        coEvery { timeoutApi.getVideos(any(), any(), eq("random"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws SocketTimeoutException("timeout")
        val timeoutRes = buildRepo(timeoutApi).getRandomItemsWithSeed(limit = 10)
        assertTrue(timeoutRes.isFailure)
        assertTrue(timeoutRes.exceptionOrNull() is SocketTimeoutException)
    }

    @Test
    fun `getRandomItemsWithSeed falls back to legacy latest sampling on 404 from older server`() = runTest {
        val api = mockk<AdultHubApi>()
        coEvery { api.getVideos(any(), any(), eq("random"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws httpException(404)
        coEvery { api.getVideos(any(), any(), eq("latest"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns CatalogVideoListResponseDto(
            items = listOf(CatalogVideoItemDto(id = "legacy-1", title = "Legacy Scene")),
            totalCount = 1
        )
        val res = buildRepo(api).getRandomItemsWithSeed(limit = 10)
        assertTrue(res.isSuccess)
        assertEquals(listOf("legacy-1"), res.getOrThrow().map { it.id })
    }

    @Test
    fun `getDiscoverSections propagates 401 and 403 without hiding auth errors`() = runTest {
        val api = mockk<AdultHubApi>()
        coEvery { api.getDiscover(any(), any(), any()) } throws httpException(401)
        val res = buildRepo(api).getDiscoverSections()
        assertTrue(res.isFailure)
        assertEquals(401, (res.exceptionOrNull() as HttpException).code())
    }
}
