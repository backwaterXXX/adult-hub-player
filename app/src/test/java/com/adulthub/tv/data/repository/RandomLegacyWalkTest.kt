package com.adulthub.tv.data.repository

import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cyclic `sort=latest` walk a server without `sort=random` gets, and the anchor each of its pages
 * starts from. [RandomCatalogPagingTest] pins the request/response contract of the walk; the cases here
 * pin that one seed walks the catalogue once: page after page continues the cycle the first page
 * opened, a position past the filtered set ends it, and a walk that degraded stays degraded.
 */
class RandomLegacyWalkTest {

    private val baseUrl = "https://adulthub.example.com"

    @Test
    fun `a page starting past the filtered set closes the walk instead of wrapping around`() = runTest {
        val server = FakeCatalogServer(catalogIds(10), randomCapable = false)

        val page = fetchFallbackRandomPage(server.api(), baseUrl, RandomPageQuery(startIndex = 10, limit = 4, seed = "seed-1"))

        // Wrapping the cycle here would hand the viewer films they already saw and keep the walk open.
        assertEquals(emptyList<String>(), page.items.map { it.id })
        assertEquals(false, page.hasMore)
        assertEquals(0, page.fetchedItemCount)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `the pages after the first continue the same cycle instead of jumping back to its start`() = runTest {
        val server = FakeCatalogServer(catalogIds(100), randomCapable = false)

        val pages = listOf(0, 40, 80).map { start ->
            fetchFallbackRandomPage(server.api(), baseUrl, RandomPageQuery(startIndex = start, limit = 40, seed = "walk-seed"))
        }

        val ids = pages.flatMap { it.items.map { item -> item.id } }
        assertEquals("a fixed catalogue may not repeat a film across pages", ids.size, ids.distinct().size)
        assertEquals(
            "one cycle of the seeded walk covers the whole filtered set",
            (1..100).map { "v-$it" }.toSet(),
            ids.toSet()
        )
        assertEquals(listOf(0, 40, 80), pages.map { it.startIndex })
        assertEquals(listOf(40, 80, 100), pages.map { it.nextStartIndex })
        assertEquals(listOf(true, true, false), pages.map { it.hasMore })
        // One probe plus the window(s) of each page: the walk steps through the cycle instead of
        // re-reading the newest records, which is where page two used to land back on page one.
        assertEquals(listOf(25, 65, 0, 5), server.requests.filter { it.limit > 1 }.map { it.offset })
        assertEquals(3, server.requests.count { it.limit == 1 })
        assertEquals(List(4) { "latest" }, server.requests.filter { it.limit > 1 }.map { it.sort })
    }

    @Test
    fun `the legacy anchor leaves a seeded continuation on the cycle and an unseeded one on its offset`() {
        val random = Random(7)
        val anchor = fallbackWalkAnchor("seed-1", 100, 0, random)
        assertEquals(digestBound("seed-1", 100), anchor)
        assertEquals((anchor + 40) % 100, fallbackWalkAnchor("seed-1", 100, 40, random))
        assertEquals((anchor + 99) % 100, fallbackWalkAnchor("seed-1", 100, 99, random))
        // Without a seed there is no promised cycle to continue, so the offset stays the window it was.
        assertEquals(40, fallbackWalkAnchor(null, 100, 40, random))
        assertEquals(40, fallbackWalkAnchor("   ", 100, 40, random))
        assertEquals(0, fallbackWalkAnchor("seed-1", 0, 40, random))
    }

    @Test
    fun `one ordering per walk is remembered and the registry stays bounded`() {
        val paths = RandomWalkPaths(capacity = 2)
        assertFalse(paths.isLegacy(null))
        assertFalse(paths.isLegacy("seed-1"))

        paths.markLegacy("seed-1")
        paths.markLegacy("seed-2")
        paths.markLegacy("seed-3")

        assertTrue(paths.isLegacy("seed-3"))
        assertTrue(paths.isLegacy("seed-2"))
        assertFalse("only the walks still in play are remembered", paths.isLegacy("seed-1"))
        // A blank seed has no walk to pin, so it may not evict the entries that do.
        paths.markLegacy(" ")
        assertFalse(paths.isLegacy(" "))
        assertEquals(2, listOf("seed-2", "seed-3").count(paths::isLegacy))
    }
}
