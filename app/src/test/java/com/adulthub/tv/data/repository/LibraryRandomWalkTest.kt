package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.CatalogPerformerRefDto
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two paths [LibraryRepository] takes when the catalogue has no usable `sort=random`: a channel
 * draw and the cyclic `sort=latest` walk. Both have to keep the promise the random tab makes - one
 * uniform position of the filtered set, no film twice while the catalogue stands - and neither may
 * leave the channel or the walk it started.
 */
class LibraryRandomWalkTest {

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
    fun `a channel draw keeps its own exclusions when the server ignores them`() = runTest {
        coEvery {
            mockApi.getVideos(
                offset = 0,
                limit = RANDOM_POOL_SIZE,
                sort = "random",
                channelId = "-100333",
                excludeVideoId = "c-current",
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

        // The two paths differ in their bodies: the draw asks for a fresh ordering, the legacy walk
        // behind it sends a sort direction and no such flag, so each needs its own matcher.
        coEvery {
            mockApi.getVideos(
                offset = any(),
                limit = any(),
                sort = "random",
                channelId = "-100222",
                minDuration = 600,
                maxDuration = 1200,
                refresh = true
            )
        } coAnswers {
            asked += "random" to firstArg<Int>()
            throw rejected
        }
        coEvery {
            mockApi.getVideos(
                offset = any(),
                limit = any(),
                sort = "latest",
                direction = "desc",
                channelId = "-100222",
                minDuration = 600,
                maxDuration = 1200
            )
        } coAnswers {
            val offset = firstArg<Int>()
            val limit = secondArg<Int>()
            asked += "latest" to offset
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
    fun `getRandomItemsPage keeps walking the legacy cycle from the requested offset`() = runTest {
        val notFound = mockk<retrofit2.HttpException> {
            every { code() } returns 404
        }
        coEvery {
            mockApi.getVideos(offset = any(), limit = any(), sort = "random", seed = "stable-seed")
        } throws notFound
        stubLegacyLatestWalk(mockApi, (1..10).map { "v-$it" })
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
        stubLegacyLatestWalk(mockApi, (1..60).map { "v-$it" })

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
}
