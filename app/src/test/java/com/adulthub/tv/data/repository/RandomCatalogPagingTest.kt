package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.CatalogUserStateDto
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.TvItem
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * Contract tests for the client-side random paging in [RandomCatalogPaging].
 *
 * The transport is [FakeCatalogServer]: a **mock** replaying the documented backend contract, not the
 * real SQL. The distribution claims live in [RandomDistributionTest]; each test here pins one rule of
 * the request/response contract the walk depends on, and every case is deterministic.
 */
class RandomCatalogPagingTest {

    private val baseUrl = "https://adulthub.example.com"

    @Test
    fun `seeded request carries the random sort, seed, filters and the excluded film`() = runTest {
        val server = FakeCatalogServer(catalogIds(300))

        requestSeededOrNull(
            server.api(),
            RandomPageQuery(
                startIndex = 80,
                limit = 40,
                filters = setOf(ItemFilter.IS_FAVORITE, ItemFilter.IS_UNPLAYED),
                category = "Drama",
                studio = "StudioA",
                performerId = "performer-slug-42",
                minDuration = 900,
                maxDuration = 3600,
                quality = "high",
                excludeVideoId = "v-current",
                seed = "seed-1",
                refresh = true
            )
        )

        val request = server.requests.single()
        assertEquals(80, request.offset)
        assertEquals(40, request.limit)
        assertEquals("random", request.sort)
        assertEquals("seed-1", request.seed)
        assertEquals(true, request.refresh)
        assertEquals("Drama", request.category)
        assertEquals("StudioA", request.studio)
        // A performer id travels as it is, UUID or not: the catalogue resolves both forms.
        assertEquals("performer-slug-42", request.performerId)
        assertEquals(900, request.minDuration)
        assertEquals(3600, request.maxDuration)
        assertEquals("high", request.quality)
        assertEquals(true, request.isFavorite)
        assertEquals(true, request.unwatchedOnly)
        // Dropping the current film server-side keeps the draw uniform over what is left.
        assertEquals("v-current", request.excludeVideoId)
        assertNull(request.direction)
    }

    @Test
    fun `only the first request of a walk refreshes and later offsets keep the promised seed`() = runTest {
        val server = FakeCatalogServer(catalogIds(300))
        val api = server.api()

        requestSeededOrNull(api, RandomPageQuery(startIndex = 0, limit = 40, seed = "seed-1"))
        requestSeededOrNull(api, RandomPageQuery(startIndex = 0, limit = 40, seed = "seed-1", refresh = true))
        requestSeededOrNull(api, RandomPageQuery(startIndex = 40, limit = 40, seed = "seed-1"))

        assertEquals(listOf(null, true, null), server.requests.map { it.refresh })
        assertEquals(listOf(0, 0, 40), server.requests.map { it.offset })
        assertEquals(List(3) { "seed-1" }, server.requests.map { it.seed })
    }

    @Test
    fun `played-only is the filter the client still applies after the response`() {
        val unplayed = TvItem(id = "a", title = "a", isPlayed = false)
        val played = TvItem(id = "b", title = "b", isPlayed = true)
        val all = listOf(unplayed, played)

        assertEquals(listOf("a", "b"), applyPlayedStateFilter(all, emptySet()).map { it.id })
        assertEquals(listOf("a"), applyPlayedStateFilter(all, setOf(ItemFilter.IS_UNPLAYED)).map { it.id })
        assertEquals(listOf("b"), applyPlayedStateFilter(all, setOf(ItemFilter.IS_PLAYED)).map { it.id })
    }

    @Test
    fun `page arithmetic counts the records fetched and not the ones a filter removed`() {
        val played = CatalogUserStateDto(isPlayed = true)
        val response = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(id = "v-1", title = "1", userState = played),
                CatalogVideoItemDto(id = "v-2", title = "2", userState = played)
            ),
            totalCount = 200,
            offset = 40,
            hasMore = true
        )

        val page = seededRandomPage(
            response,
            baseUrl,
            RandomPageQuery(startIndex = 40, limit = 2, filters = setOf(ItemFilter.IS_UNPLAYED), seed = "s")
        )

        // Advancing by the filtered list would request the same window again and hide the catalogue.
        assertTrue(page.items.isEmpty())
        assertEquals(2, page.fetchedItemCount)
        assertEquals(42, page.nextStartIndex)
        assertEquals(200, page.totalRecordCount)
        assertEquals(true, page.hasMore)
        assertEquals("s", page.seed)
    }

    @Test
    fun `page trusts the requested offset when the server echoes zero`() {
        assertEquals(40, pageStart(CatalogVideoListResponseDto(offset = 0), 40))
        assertEquals(40, pageStart(CatalogVideoListResponseDto(offset = 40), 40))
        assertEquals(0, pageStart(CatalogVideoListResponseDto(offset = 0), 0))
    }

    @Test
    fun `records already collected are not appended twice`() {
        val collected = linkedMapOf<String, TvItem>()
        appendDistinct(listOf(TvItem(id = "a", title = "a"), TvItem(id = "a", title = "a dup"), TvItem(id = "b", title = "b")), collected)
        appendDistinct(listOf(TvItem(id = "b", title = "b again")), collected)

        assertEquals(listOf("a", "b"), collected.keys.toList())
    }

    @Test
    fun `unsupported status codes degrade to the legacy walk`() {
        listOf(404, 405, 501).forEach { code ->
            assertTrue("$code should mean no random sort", randomRequestUnsupported(unsupported(code)))
        }
    }

    @Test
    fun `a rejected request naming a random parameter degrades to the legacy walk`() {
        assertTrue(randomRequestUnsupported(unsupported(400, """{"detail":"unexpected 'seed'"}""")))
        assertTrue(randomRequestUnsupported(unsupported(422, """{"detail":"not a valid enum for sort"}""")))
        assertTrue(randomRequestUnsupported(unsupported(400, "refresh is not supported")))
    }

    @Test
    fun `an unrelated error is never mistaken for a missing random sort`() {
        // Degrading on these would hide a broken filter and quietly return the newest films instead.
        assertFalse(randomRequestUnsupported(unsupported(400, """{"detail":"unknown category"}""")))
        assertFalse(randomRequestUnsupported(unsupported(422, """{"detail":"limit out of range"}""")))
        assertFalse(randomRequestUnsupported(unsupported(500, """{"detail":"seed crashed"}""")))
        // A message that only contains the parameter names inside other words still describes another
        // field: matching substrings would degrade this draw to `sort=latest` and hide the real error.
        assertFalse(randomRequestUnsupported(unsupported(400, """{"detail":"the collection is unsorted"}""")))
        assertFalse(randomRequestUnsupported(unsupported(422, """{"detail":"already seeded results"}""")))
        assertFalse(randomRequestUnsupported(unsupported(401)))
        assertFalse(randomRequestUnsupported(java.io.IOException("offline")))
    }

    @Test
    fun `a request rejected for another reason is rethrown instead of degrading`() = runTest {
        val server = FakeCatalogServer(
            catalogIds(120),
            randomCapable = false,
            rejectStatus = 400,
            rejectBody = """{"detail":"unknown category"}"""
        )

        val error = runCatching { requestSeededOrNull(server.api(), RandomPageQuery(startIndex = 0, limit = 40, seed = "s")) }.exceptionOrNull()

        assertTrue("$error", error is HttpException && error.code() == 400)
    }

    @Test
    fun `legacy walk keeps the filters and never asks for a random sort`() = runTest {
        val server = FakeCatalogServer(catalogIds(10), randomCapable = false)

        fetchFallbackRandomPage(
            server.api(),
            baseUrl,
            RandomPageQuery(startIndex = 0, limit = 1, category = "Drama", minDuration = 600, seed = "seed-1"),
            Random(1)
        )

        assertEquals(listOf("latest", "latest"), server.requests.map { it.sort })
        assertEquals(listOf(1, 1), server.requests.map { it.limit })
        assertEquals(listOf("Drama", "Drama"), server.requests.map { it.category })
        assertEquals(listOf(600, 600), server.requests.map { it.minDuration })
        // The walk is a client-side construct, so no seed may leak into a `sort=latest` request.
        assertEquals(listOf(null, null), server.requests.map { it.seed })
    }

    @Test
    fun `legacy walk probes the filtered total before picking a position`() = runTest {
        val server = FakeCatalogServer(catalogIds(10), randomCapable = false)

        val page = fetchFallbackRandomPage(server.api(), baseUrl, RandomPageQuery(startIndex = 0, limit = 4, seed = "stable-seed"))

        assertEquals(listOf(0, digestBound("stable-seed", 10)), server.requests.map { it.offset })
        assertEquals(1, server.requests.first().limit)
        assertEquals(10, page.totalRecordCount)
        assertEquals(
            "the walk starts at the seeded position, not at the newest page",
            setOf("v-5", "v-6", "v-7", "v-8"),
            page.items.map { it.id }.toSet()
        )
        assertEquals(true, page.hasMore)
    }

    @Test
    fun `seeded fill stops without inventing items when the catalogue is exhausted`() = runTest {
        val server = FakeCatalogServer(catalogIds(2))

        val pool = fetchSeededRandomItems(server.api(), baseUrl, limit = 40, filters = emptySet(), seed = "s", refresh = false)

        assertEquals(setOf("v-1", "v-2"), pool?.map { it.id }?.toSet())
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `an empty catalogue is returned as empty and not retried through the legacy walk`() = runTest {
        val server = FakeCatalogServer(emptyList())

        val pool = fetchSeededRandomItems(server.api(), baseUrl, limit = 10, filters = emptySet(), seed = "s", refresh = false)

        // total_count 0 is a genuinely empty catalogue: falling back would ask it again with another sort.
        assertEquals(emptyList<String>(), pool?.map { it.id })
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `an empty page over a non-empty catalogue asks the caller for the legacy pool`() = runTest {
        val server = FakeCatalogServer(catalogIds(120), emptyRandomPages = true)

        val pool = fetchSeededRandomItems(server.api(), baseUrl, limit = 10, filters = emptySet(), seed = "s", refresh = false)

        assertNull("null is the signal to fall back", pool)
    }

    @Test
    fun `a single draw is enough unless a client-side filter has to narrow it`() {
        assertEquals(1, randomDrawCandidates(needsLocalFilter = false))
        assertEquals(RANDOM_POOL_SIZE, randomDrawCandidates(needsLocalFilter = true))
    }

    @Test
    fun `draw stops after the bounded retries instead of scanning the library`() = runTest {
        val server = FakeCatalogServer(catalogIds(300))

        val item = drawUniformItem(
            server.api(),
            baseUrl,
            RandomPageQuery(startIndex = 0, limit = 1, seed = "s", refresh = true),
            candidates = 2,
            matches = { false }
        )

        assertNull(item)
        assertEquals(MAX_RANDOM_DRAW_ATTEMPTS, server.requests.size)
        assertEquals(List(MAX_RANDOM_DRAW_ATTEMPTS) { "random" }, server.requests.map { it.sort })
    }

    @Test
    fun `an empty catalogue is reported by a single draw request`() = runTest {
        val server = FakeCatalogServer(emptyList())

        val item = drawUniformItem(server.api(), baseUrl, RandomPageQuery(startIndex = 0, limit = 1, seed = "s"), candidates = 1, matches = { true })

        assertNull(item)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `legacy draw probes once and gives up on an empty result`() = runTest {
        val server = FakeCatalogServer(emptyList(), randomCapable = false)

        val item = drawUniformItem(
            server.api(),
            baseUrl,
            RandomPageQuery(startIndex = 0, limit = 1, seed = "s"),
            candidates = 1,
            random = Random(2),
            matches = { true }
        )

        assertNull(item)
        assertEquals(listOf("random", "latest"), server.requests.map { it.sort })
        assertEquals(listOf(1, 1), server.requests.map { it.limit })
    }

    @Test
    fun `fallback pool returns distinct items up to the requested size`() = runTest {
        val server = FakeCatalogServer(catalogIds(6), randomCapable = false, repeatFirstRecord = true)

        val pool = fetchRandomFallbackPool(
            server.api(),
            baseUrl,
            RandomPageQuery(startIndex = 0, limit = 4, seed = "s", refresh = false),
            Random(3)
        )

        assertEquals(4, pool.size)
        assertEquals(pool.map { it.id }.distinct(), pool.map { it.id })
    }

    @Test
    fun `digest bound is deterministic, in range and reads the whole seed`() {
        assertEquals(0, digestBound(null, 100))
        assertEquals(0, digestBound("   ", 100))
        assertEquals(0, digestBound("seed", 1))
        assertEquals(0, digestBound("seed", 0))
        assertEquals(digestBound("seed-1", 120), digestBound("seed-1", 120))
        assertTrue(digestBound("seed-1", 120) in 0 until 120)
        // A 32-bit hash over a seed prefix would pin every walk to the same page.
        val spread = (0 until 200).map { digestBound("catalog-seed-prefix-$it", 1000) }.toSet()
        assertTrue("expected a wide spread, got ${spread.size} distinct values", spread.size > 150)
    }

    @Test
    fun `walk anchor follows the seed when there is one and the drawn random otherwise`() {
        val random = Random(7)
        assertEquals(digestBound("seed-9", 60), legacyWalkAnchor("seed-9", 60, random))
        assertEquals(0, legacyWalkAnchor("seed-9", 1, random))
        assertEquals(0, legacyWalkAnchor(null, 1, random))

        val unseeded = (0 until 500).map { legacyWalkAnchor(null, 60, random) }
        assertTrue(unseeded.all { it in 0 until 60 })
        assertTrue("anchor must not stick to one position: ${unseeded.toSet().size} distinct", unseeded.toSet().size >= 55)
        assertTrue("both ends of the catalogue must be reachable", unseeded.maxOrNull()!! >= 50 && unseeded.minOrNull()!! <= 9)
    }

    @Test
    fun `cyclic windows wrap around the catalogue and never exceed it`() {
        assertEquals(listOf(0..3), cyclicWindows(10, 0, 4))
        assertEquals(listOf(8..9, 0..1), cyclicWindows(10, 8, 4))
        assertEquals(listOf(8..9), cyclicWindows(10, 8, 2))
        assertEquals(listOf(2..5, 0..0), cyclicWindows(6, 2, 5))
        assertEquals(listOf(0..4), cyclicWindows(5, 0, 40))
        assertEquals(listOf(3..4, 0..2), cyclicWindows(5, 8, 5))
        assertEquals(emptyList<IntRange>(), cyclicWindows(0, 3, 10))
        assertEquals(emptyList<IntRange>(), cyclicWindows(10, 3, 0))
        assertEquals(
            "one cycle covers every position exactly once",
            (0 until 10).toList(),
            cyclicWindows(10, 7, 10).flatMap { it.toList() }.sorted()
        )
    }

    @Test
    fun `fill query keeps the walk inside the page size the server accepts`() {
        val query = seededFillQuery(offset = 120, target = 500, filters = setOf(ItemFilter.IS_FAVORITE), seed = "s", refresh = true)

        assertEquals(120, query.startIndex)
        assertEquals(MAX_CATALOG_PAGE_SIZE, query.limit)
        assertEquals("s", query.seed)
        assertEquals(true, query.refresh)
        assertEquals(setOf(ItemFilter.IS_FAVORITE), query.filters)
    }

    @Test
    fun `a message about another field is not read as a rejected random parameter`() {
        // Substring matching would fire on words that merely contain the parameter names and turn a
        // broken filter into a silent `sort=latest` walk of the newest films.
        assertFalse(randomRequestUnsupported(unsupported(400, """{"detail":"the list is unsorted"}""")))
        assertFalse(randomRequestUnsupported(unsupported(400, """{"detail":"seeded content is unavailable"}""")))
        assertFalse(randomRequestUnsupported(unsupported(422, """{"detail":"refresh_token expired"}""")))
        assertTrue(randomRequestUnsupported(unsupported(400, """{"detail":"unexpected value for sort"}""")))
        assertTrue(randomRequestUnsupported(unsupported(422, """{"detail":"seed must be a string"}""")))
    }

    /** A real `Response.error`, because `HttpException` reads the raw response it is built from. */
    private fun unsupported(code: Int, body: String? = null): Throwable = HttpException(
        Response.error<Any>(code, (body ?: "").toResponseBody(null))
    )
}
