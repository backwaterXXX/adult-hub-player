package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.CatalogTaxonomyItemDto
import com.adulthub.tv.data.api.CatalogTaxonomyListResponseDto
import com.adulthub.tv.data.api.CatalogPerformerRefDto
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.SortOrder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryRepositoryTest {

    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val settingsDataStore: SettingsDataStore = mockk(relaxed = true)
    private val progressStore: TelegramProgressStore = mockk(relaxed = true)
    private val mockApi: AdultHubApi = mockk(relaxed = true)

    private val repository = LibraryRepository(
        clientManager = clientManager,
        settingsDataStore = settingsDataStore,
        telegramProgressStore = progressStore
    )

    init {
        coEvery { clientManager.getApi() } returns mockApi
        every { clientManager.getApiOrNull() } returns mockApi
        every { clientManager.currentServerUrl } returns "https://adulthub.example.com"
    }

    @Test
    fun `marking a non UUID video persists Telegram watched state`() = runTest {
        assertEquals(true, repository.markAsPlayed("telegram:-100:42:7", true).getOrThrow())
        coVerify(exactly = 1) { progressStore.markPlayed("telegram:-100:42:7", true) }
    }

    @Test
    fun `getLibraries returns canonical catalog`() = runTest {
        val result = repository.getLibraries()
        assertTrue(result.isSuccess)
        val libs = result.getOrThrow()
        assertEquals(1, libs.size)
        assertEquals("catalog", libs[0].id)
        assertEquals("Adult Hub", libs[0].name)
    }

    @Test
    fun `getItems forwards pagination, sort, and filters to Adult Hub API`() = runTest {
        val mockResponse = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(
                    id = "video-1",
                    title = "Test Video",
                    durationSeconds = 3600
                )
            ),
            totalCount = 73,
            offset = 10,
            limit = 25
        )
        coEvery {
            mockApi.getVideos(
                offset = 10,
                limit = 25,
                sort = "latest",
                direction = "desc",
                q = "query",
                isFavorite = true
            )
        } returns mockResponse

        val result = repository.getItems(
            startIndex = 10,
            limit = 25,
            sortBy = "DateCreated",
            sortOrder = SortOrder.DESCENDING,
            filters = setOf(ItemFilter.IS_FAVORITE),
            searchTerm = "query"
        )

        assertTrue(result.isSuccess)
        val page = result.getOrThrow()
        assertEquals(73, page.totalRecordCount)
        assertEquals(10, page.startIndex)
        assertEquals(1, page.items.size)
        assertEquals("Test Video", page.items[0].title)
    }

    @Test
    fun `getRandomItemFiltered keeps the selected performer in the request`() = runTest {
        val performer = "11111111-1111-1111-1111-111111111111"
        coEvery {
            mockApi.getVideos(limit = 1, sort = "random", performerId = performer, refresh = true)
        } returns CatalogVideoListResponseDto(
            items = listOf(CatalogVideoItemDto(id = "video-1", title = "Same Performer")),
            totalCount = 1
        )

        val result = repository.getRandomItemFiltered(performerId = performer)

        assertTrue(result.isSuccess)
        assertEquals("video-1", result.getOrThrow()?.id)
        coVerify(exactly = 1) { mockApi.getVideos(limit = 1, sort = "random", performerId = performer, refresh = true) }
    }

    @Test
    fun `toggleFavorite delegates to putFavorite and deleteFavorite`() = runTest {
        val markResult = repository.toggleFavorite("video-1", markFavorite = true)
        assertTrue(markResult.isSuccess)
        assertEquals(true, markResult.getOrThrow())
        coVerify(exactly = 1) { mockApi.putFavorite("video-1") }

        val unmarkResult = repository.toggleFavorite("video-1", markFavorite = false)
        assertTrue(unmarkResult.isSuccess)
        assertEquals(false, unmarkResult.getOrThrow())
        coVerify(exactly = 1) { mockApi.deleteFavorite("video-1") }
    }

    @Test
    fun `markAsPlayed delegates to putWatchProgress`() = runTest {
        val playedResult = repository.markAsPlayed("video-1", isPlayed = true)
        assertTrue(playedResult.isSuccess)
        assertEquals(true, playedResult.getOrThrow())
        coVerify(exactly = 1) {
            mockApi.putWatchProgress(
                videoId = "video-1",
                body = match { it.isPlayed }
            )
        }
    }

    @Test
    fun `getSimilarItems uses server recommendations`() = runTest {
        coEvery { mockApi.getSimilarVideos("video-1", 8) } returns CatalogVideoListResponseDto(
            items = listOf(CatalogVideoItemDto(id = "video-2", title = "Recommended"))
        )
        assertEquals(listOf("video-2"), repository.getSimilarItems("video-1", 8).getOrThrow().map { it.id })
        coVerify(exactly = 0) { mockApi.getVideoDetail(any()) }
    }

    @Test
    fun `getSimilarItems reports backend failure without fallback`() = runTest {
        coEvery { mockApi.getSimilarVideos("video-1", 8) } throws IllegalStateException("unavailable")
        assertTrue(repository.getSimilarItems("video-1", 8).isFailure)
        coVerify(exactly = 0) { mockApi.getVideoDetail(any()) }
        coVerify(exactly = 0) { mockApi.getVersion() }
    }

    @Test
    fun `getSimilarItems caps limit to server maximum`() = runTest {
        coEvery { mockApi.getSimilarVideos("video-1", 24) } returns CatalogVideoListResponseDto()
        assertTrue(repository.getSimilarItems("video-1", 100).isSuccess)
        coVerify(exactly = 1) { mockApi.getSimilarVideos("video-1", 24) }
    }

    @Test
    fun `getGenres forwards limit to Adult Hub getCategories`() = runTest {
        val mockResponse = CatalogTaxonomyListResponseDto(
            items = listOf(CatalogTaxonomyItemDto(name = "Anal", count = 10)),
            totalCount = 1
        )
        coEvery { mockApi.getCategories(offset = 0, limit = 100) } returns mockResponse

        val result = repository.getGenres(limit = 100)

        assertTrue(result.isSuccess)
        val genres = result.getOrThrow()
        assertEquals(1, genres.size)
        assertEquals("Anal", genres[0].name)
    }

    @Test
    fun `getRandomItemFiltered does not return excluded item when only excluded item exists`() = runTest {
        val mockResponse = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(
                    id = "video-exclude-me",
                    title = "Excluded Video"
                )
            ),
            totalCount = 1
        )
        coEvery { mockApi.getVideos(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns mockResponse

        val result = repository.getRandomItem(excludeItemId = "video-exclude-me")
        assertTrue(result.isSuccess)
        org.junit.Assert.assertNull("Should not return the excluded item", result.getOrThrow())
    }

    @Test
    fun `getRandomItemFiltered forwards raw performerId even when not a UUID`() = runTest {
        val mockResponse = CatalogVideoListResponseDto(
            items = listOf(CatalogVideoItemDto(id = "video-performer", title = "Performer Video")),
            totalCount = 1
        )
        coEvery {
            mockApi.getVideos(
                offset = any(),
                limit = any(),
                sort = any(),
                category = any(),
                studio = any(),
                performerId = "performer-slug-42",
                isFavorite = any(),
                refresh = any()
            )
        } returns mockResponse

        val result = repository.getRandomItemFiltered(performerId = "performer-slug-42")
        assertTrue(result.isSuccess)
        assertEquals("video-performer", result.getOrThrow()?.id)
    }

    @Test
    fun `getItems sends unwatched to the server and reports its filtered count`() = runTest {
        // The catalogue applies unwatched_only before paging, so it hands back full unwatched pages
        // and the unwatched total. The repository must forward the flag rather than filter the page
        // afterwards (that left the window short and totalCount raw) and surface the server's count.
        val response = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(
                    id = "v-unplayed",
                    title = "Unplayed",
                    userState = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = false)
                )
            ),
            totalCount = 40,
            offset = 20,
            limit = 25
        )
        coEvery {
            mockApi.getVideos(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), true, any(), any(), any()
            )
        } returns response

        val page = repository.getItems(
            startIndex = 20,
            limit = 25,
            filters = setOf(ItemFilter.IS_UNPLAYED)
        ).getOrThrow()

        // unwatched_only = true is the 17th positional parameter of getVideos.
        coVerify(exactly = 1) {
            mockApi.getVideos(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), true, any(), any(), any()
            )
        }
        // The page is trusted, not re-filtered, and totalCount is the filtered (40) not the raw count.
        assertEquals(1, page.items.size)
        assertEquals("v-unplayed", page.items.first().id)
        assertEquals(40, page.totalRecordCount)
        assertEquals(1, page.fetchedItemCount)
    }

    @Test
    fun `channel draw forwards duration and unwatched filters and excludes the last draw`() = runTest {
        val response = CatalogVideoListResponseDto(
            items = listOf(CatalogVideoItemDto(id = "movie-2", title = "Drawn movie"))
        )
        coEvery {
            mockApi.getVideos(
                limit = 1,
                sort = "random",
                channelId = "-100111",
                minDuration = 600,
                maxDuration = 1200,
                unwatchedOnly = true,
                excludeVideoId = "movie-1",
                refresh = true
            )
        } returns response

        val item = repository.drawChannelVideo("-100111", 600, 1200, true, "movie-1", emptySet()).getOrThrow()
        assertEquals("movie-2", item?.id)
        coVerify(exactly = 1) {
            mockApi.getVideos(
                limit = 1,
                sort = "random",
                channelId = "-100111",
                minDuration = 600,
                maxDuration = 1200,
                unwatchedOnly = true,
                excludeVideoId = "movie-1",
                refresh = true
            )
        }
    }

    @Test
    fun `a channel draw keeps its own exclusions when the server ignores them`() = runTest {
        coEvery {
            mockApi.getVideos(
                offset = 0,
                limit = RANDOM_POOL_SIZE,
                sort = "random",
                channelId = "-100333",
                refresh = true
            )
        } returns CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(id = "c-tagged", title = "Plain", tags = listOf("blocked")),
                CatalogVideoItemDto(id = "c-categorised", title = "Plain", categories = listOf("Blocked")),
                CatalogVideoItemDto(id = "c-titled", title = "A blocked weekend"),
                CatalogVideoItemDto(
                    id = "c-cast",
                    title = "Plain",
                    performers = listOf(CatalogPerformerRefDto(id = "p-1", name = "BLOCKED"))
                ),
                CatalogVideoItemDto(id = "c-current", title = "Already on screen"),
                CatalogVideoItemDto(id = "c-keep", title = "Keep")
            ),
            totalCount = 120
        )

        val item = repository.drawChannelVideo("-100333", null, null, unwatchedOnly = false, excludeVideoId = "c-current", excludedTags = setOf("blocked")).getOrThrow()

        // The label list the channel grid hides has to be honoured by the draw too, over every field
        // the grid matches on, or the viewer gets a film they asked never to see.
        assertEquals("c-keep", item?.id)
    }

    @Test
    fun `a channel draw on a server without random sort still draws from the channel`() = runTest {
        val rejected = mockk<retrofit2.HttpException> {
            every { code() } returns 404
        }
        val channel = (1..40).map { CatalogVideoItemDto(id = "c-$it", title = "Channel film $it") }
        val asked = mutableListOf<Pair<String, Int>>()
        coEvery {
            mockApi.getVideos(
                offset = any(),
                limit = any(),
                sort = any(),
                channelId = "-100222",
                minDuration = 600,
                maxDuration = 1200
            )
        } coAnswers {
            val offset = args[0] as Int
            val limit = args[1] as Int
            val sort = args[2] as String
            asked += sort to offset
            if (sort == "random") throw rejected
            CatalogVideoListResponseDto(
                items = channel.drop(offset).take(limit),
                totalCount = channel.size,
                offset = offset,
                limit = limit
            )
        }

        val item = repository.drawChannelVideo("-100222", 600, 1200, unwatchedOnly = false, excludeVideoId = null, excludedTags = emptySet()).getOrThrow()

        // A legacy server used to fail the channel draw outright; now it draws one uniform position of
        // the channel instead, and it stays inside the channel range while doing so.
        assertNotNull(item)
        assertTrue("the draw left the channel: ${item?.id}", item!!.id.startsWith("c-"))
        assertEquals("the rejected random sort is asked once, then the walk takes over", 1, asked.count { it.first == "random" })
        assertTrue("the legacy draw must stay bounded, asked $asked", asked.count { it.first == "latest" } <= 1 + MAX_LEGACY_DRAW_ATTEMPTS)
    }

    @Test
    fun `hidden catalog uses account endpoints and publishes successful mutations`() = runTest {
        val videoId = "telegram:-100111:1:doc"
        coEvery {
            mockApi.getVideos(direction = "desc", hiddenOnly = true)
        } returns CatalogVideoListResponseDto(items = listOf(CatalogVideoItemDto(id = videoId, title = "Hidden")))
        assertEquals(videoId, repository.getItems(filters = setOf(ItemFilter.IS_HIDDEN)).getOrThrow().items.single().id)
        repository.setVideoHidden(videoId, true).getOrThrow()
        repository.setVideoHidden(videoId, false).getOrThrow()
        coVerify(exactly = 1) { mockApi.putHiddenVideo(videoId) }
        coVerify(exactly = 1) { mockApi.deleteHiddenVideo(videoId) }
        assertEquals(2, repository.hiddenVideoChanges.value)
    }

    @Test
    fun `getItemDetails queries the catalog for canonical Telegram ids`() = runTest {
        val result = repository.getItemDetails("telegram:-100123:456:789")
        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { mockApi.getVideoDetail("telegram:-100123:456:789") }
    }

    @Test
    fun `toggleFavorite sends canonical Telegram ids to the server`() = runTest {
        val result = repository.toggleFavorite("telegram:-100123:456:789", true)
        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { mockApi.putFavorite("telegram:-100123:456:789") }
    }

    @Test
    fun `getRandomItems respects IS_UNPLAYED filter and does not return played items`() = runTest {
        val mockResponse = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(
                    id = "v-unplayed",
                    title = "Unplayed Movie",
                    userState = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = false)
                ),
                CatalogVideoItemDto(
                    id = "v-played",
                    title = "Played Movie",
                    userState = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = true)
                )
            ),
            totalCount = 2
        )
        coEvery { mockApi.getVideos(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns mockResponse

        val result = repository.getRandomItems(limit = 10, filters = setOf(ItemFilter.IS_UNPLAYED))
        assertTrue(result.isSuccess)
        val items = result.getOrThrow()
        assertEquals(1, items.size)
        assertEquals("v-unplayed", items[0].id)
    }

    @Test
    fun `getRandomItemsPage forwards sort random filters seed and refresh`() = runTest {
        coEvery {
            mockApi.getVideos(
                offset = 40,
                limit = 40,
                sort = "random",
                category = "Action",
                studio = "StudioA",
                performerId = "perf-1",
                minDuration = 900,
                maxDuration = 3659,
                quality = "high",
                isFavorite = true,
                unwatchedOnly = true,
                seed = "seed-1",
                refresh = true
            )
        } returns CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(id = "v-1", title = "One"),
                CatalogVideoItemDto(id = "v-1", title = "One Duplicate"),
                CatalogVideoItemDto(id = "v-2", title = "Two")
            ),
            totalCount = 120,
            offset = 40,
            limit = 40,
            hasMore = true,
            seed = "server-seed-2"
        )

        val page = repository.getRandomItemsPage(
            startIndex = 40,
            limit = 40,
            filters = setOf(ItemFilter.IS_FAVORITE, ItemFilter.IS_UNPLAYED),
            category = "Action",
            studio = "StudioA",
            performerId = "perf-1",
            minDuration = 900,
            maxDuration = 3659,
            quality = "high",
            seed = "seed-1",
            refresh = true
        ).getOrThrow()

        assertEquals(listOf("v-1", "v-2"), page.items.map { it.id })
        assertEquals(3, page.fetchedItemCount)
        assertEquals(120, page.totalRecordCount)
        assertEquals(40, page.startIndex)
        assertEquals("server-seed-2", page.seed)
        assertEquals(true, page.hasMore)
    }

    @Test
    fun `getRandomItemsPage falls back to a uniform legacy walk on HTTP 404`() = runTest {
        // A server that has no `sort=random` still answers `sort=latest`. The walk must then probe the
        // filtered total and read one cycle from a seed-derived position: starting at offset zero every
        // time would hand the newest films to every seed and leave the rest of the catalogue unreachable.
        val notFound = mockk<retrofit2.HttpException> {
            every { code() } returns 404
        }
        coEvery {
            mockApi.getVideos(
                offset = 0,
                limit = 4,
                sort = "random",
                seed = "stable-seed"
            )
        } throws notFound
        legacyLatestWalk((1..10).map { "v-$it" })

        val first = repository.getRandomItemsPage(startIndex = 0, limit = 4, seed = "stable-seed").getOrThrow()
        val second = repository.getRandomItemsPage(startIndex = 0, limit = 4, seed = "stable-seed").getOrThrow()

        val anchor = digestBound("stable-seed", 10)
        val expected = ((anchor until anchor + 4).map { positions -> "v-${(positions % 10) + 1}" }).toSet()
        assertTrue(anchor > 0)
        assertEquals(4, first.items.size)
        assertEquals(expected, first.items.map { it.id }.toSet())
        assertEquals(first.items.map { it.id }, second.items.map { it.id })
        assertEquals("stable-seed", first.seed)
        assertEquals(10, first.totalRecordCount)
        assertEquals(true, first.hasMore)
        coVerify(atLeast = 1) { mockApi.getVideos(offset = 0, limit = 1, sort = "latest", direction = "desc") }
    }

    @Test
    fun `getRandomItemsPage keeps walking the legacy cycle from the requested offset`() = runTest {
        val notFound = mockk<retrofit2.HttpException> {
            every { code() } returns 404
        }
        coEvery {
            mockApi.getVideos(offset = any(), limit = any(), sort = "random", seed = "stable-seed")
        } throws notFound
        legacyLatestWalk((1..10).map { "v-$it" })
        // The seed puts the cycle in the middle of the list, so the first page has to wrap.
        val anchor = digestBound("stable-seed", 10)
        assertTrue("the test needs a seed that does not start at offset zero", anchor > 0)

        val first = repository.getRandomItemsPage(startIndex = 0, limit = 8, seed = "stable-seed").getOrThrow()
        val second = repository.getRandomItemsPage(startIndex = 8, limit = 8, seed = "stable-seed").getOrThrow()

        // The page wraps instead of stopping at the end of the list, and still advances by records.
        assertEquals(4, anchor)
        assertEquals(setOf("v-5", "v-6", "v-7", "v-8", "v-9", "v-10", "v-1", "v-2"), first.items.map { it.id }.toSet())
        assertEquals(0, first.startIndex)
        assertEquals(8, first.nextStartIndex)
        assertEquals(true, first.hasMore)
        // Page two continues the same cycle; taking the plain offset window here would read records
        // the first page already showed and leave the tail of the catalogue unreachable.
        assertEquals(setOf("v-3", "v-4"), second.items.map { it.id }.toSet())
        assertEquals(8, second.startIndex)
        assertEquals(10, second.nextStartIndex)
        assertEquals(false, second.hasMore)
        val walked = first.items.map { it.id } + second.items.map { it.id }
        assertEquals("one cycle of ten records, ten films, no repeats", 10, walked.distinct().size)
    }

    @Test
    fun `a seed that took the legacy walk keeps taking it on the offsets after the first page`() = runTest {
        val notFound = mockk<retrofit2.HttpException> {
            every { code() } returns 404
        }
        coEvery {
            mockApi.getVideos(offset = any(), limit = any(), sort = "random", seed = any())
        } throws notFound
        legacyLatestWalk((1..60).map { "v-$it" })

        val first = repository.getRandomItemsPage(startIndex = 0, limit = 40, seed = "session-seed").getOrThrow()
        val second = repository.getRandomItemsPage(startIndex = 40, limit = 40, seed = "session-seed").getOrThrow()

        // Mixing a plain `sort=latest` window into a walk that already promised a cyclic order would
        // repeat films, so the seed stays on the path its first page took.
        assertEquals(first.seed, second.seed)
        assertEquals(40, first.items.size)
        assertEquals(20, second.items.size)
        assertEquals(false, second.hasMore)
        val walked = first.items.map { it.id } + second.items.map { it.id }
        assertEquals("a fixed catalogue may not show a film twice", 60, walked.distinct().size)
        // A walk that already degraded may not keep asking for a random sort on every later page.
        coVerify(exactly = 1) { mockApi.getVideos(offset = any(), limit = any(), sort = "random", seed = any()) }
    }

    /** Mock of the `sort=latest` contract of a legacy server: a stable list sliced by offset/limit. */
    private fun legacyLatestWalk(ids: List<String>) {
        coEvery {
            mockApi.getVideos(offset = any(), limit = any(), sort = "latest", direction = "desc")
        } coAnswers {
            val offset = firstArg<Int>()
            val limit = secondArg<Int>()
            CatalogVideoListResponseDto(
                items = ids.drop(offset).take(limit).map { CatalogVideoItemDto(id = it, title = it) },
                totalCount = ids.size,
                offset = offset,
                limit = limit
            )
        }
    }

    @Test
    fun `getRandomItemsPage derives seed and hasMore when the server omits them`() = runTest {
        coEvery {
            mockApi.getVideos(
                offset = 0,
                limit = 40,
                sort = "random",
                seed = "walk-seed"
            )
        } returns CatalogVideoListResponseDto(
            items = (0 until 40).map { CatalogVideoItemDto(id = "v-$it", title = "Video $it") },
            totalCount = 200
        )

        val page = repository.getRandomItemsPage(startIndex = 0, limit = 40, seed = "walk-seed").getOrThrow()

        assertEquals(40, page.items.size)
        assertEquals("walk-seed", page.seed)
        assertEquals(true, page.hasMore)
        assertEquals(40, page.nextStartIndex)
    }

    @Test
    fun `getRandomItemsWithSeed fills up to limit across pages with stable seed and no duplicates`() = runTest {
        val unplayed = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = false)
        val played = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = true)
        coEvery {
            mockApi.getVideos(
                offset = 0,
                limit = 4,
                sort = "random",
                unwatchedOnly = true,
                seed = "s-init",
                refresh = true
            )
        } returns CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(id = "v-1", title = "1", userState = unplayed),
                CatalogVideoItemDto(id = "v-1", title = "1-dup", userState = unplayed),
                CatalogVideoItemDto(id = "v-2", title = "2", userState = played),
                CatalogVideoItemDto(id = "v-3", title = "3", userState = unplayed)
            ),
            totalCount = 10,
            offset = 0,
            limit = 4,
            hasMore = true,
            seed = "s-server"
        )
        coEvery {
            mockApi.getVideos(
                offset = 4,
                limit = 4,
                sort = "random",
                unwatchedOnly = true,
                seed = "s-server",
                refresh = null
            )
        } returns CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(id = "v-3", title = "3-dup", userState = unplayed),
                CatalogVideoItemDto(id = "v-4", title = "4", userState = unplayed),
                CatalogVideoItemDto(id = "v-5", title = "5", userState = unplayed),
                CatalogVideoItemDto(id = "v-6", title = "6", userState = unplayed)
            ),
            totalCount = 10,
            offset = 4,
            limit = 4,
            hasMore = true,
            seed = "s-server-ignored"
        )

        val items = repository.getRandomItemsWithSeed(
            limit = 4,
            filters = setOf(ItemFilter.IS_UNPLAYED),
            seed = "s-init",
            refresh = true
        ).getOrThrow()

        assertEquals(listOf("v-1", "v-3", "v-4", "v-5"), items.map { it.id })
        coVerify(exactly = 1) {
            mockApi.getVideos(offset = 0, limit = 4, sort = "random", unwatchedOnly = true, seed = "s-init", refresh = true)
        }
        coVerify(exactly = 1) {
            mockApi.getVideos(offset = 4, limit = 4, sort = "random", unwatchedOnly = true, seed = "s-server", refresh = null)
        }
    }

    @Test
    fun `getRandomItemsWithSeed returns empty without fallback when server reports zero total`() = runTest {
        coEvery {
            mockApi.getVideos(offset = 0, limit = 10, sort = "random", seed = "s-empty")
        } returns CatalogVideoListResponseDto(items = emptyList(), totalCount = 0)

        val items = repository.getRandomItemsWithSeed(limit = 10, seed = "s-empty").getOrThrow()

        assertTrue(items.isEmpty())
        coVerify(exactly = 0) { mockApi.getVideos(offset = any(), limit = any(), sort = "latest") }
    }

    @Test
    fun `getRandomItemsWithSeed fallback forwards unwatchedOnly deduplicates and fills to limit`() = runTest {
        val unsupported = mockk<retrofit2.HttpException> {
            every { code() } returns 405
        }
        val unplayed = com.adulthub.tv.data.api.CatalogUserStateDto(isPlayed = false)
        coEvery {
            mockApi.getVideos(offset = 0, limit = 5, sort = "random", unwatchedOnly = true, seed = "fb-seed")
        } throws unsupported
        val records = (1..6).map { CatalogVideoItemDto(id = "u-$it", title = "$it", userState = unplayed) }
        coEvery {
            mockApi.getVideos(offset = any(), limit = any(), sort = "latest", direction = "desc", unwatchedOnly = true)
        } coAnswers {
            val offset = firstArg<Int>()
            val limit = secondArg<Int>()
            val window = records.drop(offset).take(limit)
            // The page repeats its first record, the way a server page overlapping the previous one does.
            CatalogVideoListResponseDto(
                items = window + window.take(1),
                totalCount = records.size,
                offset = offset,
                limit = limit
            )
        }

        val items = repository.getRandomItemsWithSeed(
            limit = 5,
            filters = setOf(ItemFilter.IS_UNPLAYED),
            seed = "fb-seed"
        ).getOrThrow()

        assertEquals(5, items.size)
        assertEquals(items.map { it.id }.distinct(), items.map { it.id })
    }
}
