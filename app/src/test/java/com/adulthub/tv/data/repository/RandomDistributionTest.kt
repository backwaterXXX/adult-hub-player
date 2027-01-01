package com.adulthub.tv.data.repository

import com.adulthub.tv.data.model.TvItem
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Statistical tests for the client draws, run against synthetic responses.
 *
 * The server here is [FakeCatalogServer]: a **mock** that replays the documented `sort=random` contract
 * (`ORDER BY md5(v.id || seed), v.id ASC` over the fully filtered set). It is not PostgreSQL - the
 * server-side uniformity was measured on a live database in `docs/local/zadania/2026-12-29/random57-result.md`.
 * These tests hold the *client* to the same standard: a position must be reachable through every path
 * the app offers, at the rate the contract promises, with no preference for the newest films. Every
 * draw is a pure function of a literal seed list, so the reported numbers are reproducible exactly.
 */
class RandomDistributionTest {

    private val baseUrl = "https://adulthub.example.com"
    private val catalogue = catalogIds(120)

    private fun countsBy(rows: List<String>): Map<String, Int> = rows.groupingBy { it }.eachCount()

    private fun assertFair(label: String, counts: Map<String, Int>, draws: Int, expectedPerItem: Int) {
        val values = catalogue.map { counts[it] ?: 0 }
        val newest = values.take(50).sum()
        val tail = values.drop(50).sum()
        // 50 of 120 positions carry 41.7% of the draws, the other 70 carry 58.3%. A newest-first
        // sample (the behaviour this replaces) puts everything in `newest` and nothing in `tail`.
        assertTrue("$label newest 50 got $newest of $draws draws", newest in (draws * 30 / 100)..(draws * 48 / 100))
        assertTrue("$label the tail beyond the first 50 got only $tail of $draws draws", tail > draws / 3)
        assertTrue("$label expected about $expectedPerItem draws per film, worst case ${values.min()}", values.min() >= 1)
        assertEquals("$label every film of the catalogue must be drawable", catalogue.size, values.count { it > 0 })
    }

    @Test
    fun `a single draw reaches every film of the catalogue with equal chance`() = runTest {
        val server = FakeCatalogServer(catalogue)
        val api = server.api()
        val drawn = mutableListOf<String>()

        repeat(1200) { index ->
            val item = drawUniformItem(
                api,
                baseUrl,
                RandomPageQuery(startIndex = 0, limit = 1, seed = "seed-$index"),
                candidates = 1,
                matches = { true }
            )
            drawn += checkNotNull(item) { "draw $index returned nothing from a catalogue of ${catalogue.size}" }.id
        }

        assertFair("seeded draw", countsBy(drawn), 1200, 10)
        // A modern server is never downgraded: `sort=latest` would reintroduce the newest-first bias.
        assertTrue(server.requests.all { it.sort == "random" })
        assertTrue("every conscious draw must be a fresh ordering", server.requests.all { it.refresh == true })
    }

    @Test
    fun `a legacy server without random sort still reaches every catalogue position`() = runTest {
        val server = FakeCatalogServer(catalogue, randomCapable = false)
        val api = server.api()
        val drawn = mutableListOf<String>()

        repeat(1200) { index ->
            val page = fetchFallbackRandomPage(
                api,
                baseUrl,
                RandomPageQuery(startIndex = 0, limit = 1, seed = "walk-$index"),
                Random(index)
            )
            drawn += checkNotNull(page.items.firstOrNull()) { "walk $index came back empty" }.id
        }

        assertFair("legacy walk", countsBy(drawn), 1200, 10)
        assertEquals(catalogue.size, drawn.toSet().size)
    }

    @Test
    fun `a legacy single draw does not stick to the head of the list`() = runTest {
        val server = FakeCatalogServer(catalogue, randomCapable = false)
        val api = server.api()
        val stream = Random(11)

        // A legacy draw is three requests: the rejected `sort=random`, the total probe and the picked
        // position, so the drawn offset is the last record of every triple.
        repeat(1200) {
            drawUniformItem(api, baseUrl, RandomPageQuery(startIndex = 0, limit = 1, refresh = true), candidates = 1, random = stream, matches = { true })
        }

        val offsets = server.requests.chunked(3).map { draw -> draw.last().offset }
        assertEquals(1200, offsets.size)
        assertTrue("only ${offsets.toSet().size} distinct positions were ever asked for", offsets.toSet().size >= 100)
        assertTrue("the far half of the catalogue must be drawn often too", offsets.count { it >= 60 } >= 250)
        assertTrue("the end of the catalogue must be reachable", offsets.maxOrNull()!! >= 110)
        assertTrue("no request may simply take the newest page", offsets.count { it == 0 } < 120)
    }

    @Test
    fun `one seed walks the catalogue once without repeats or a reset`() = runTest {
        val server = FakeCatalogServer(catalogue)
        val api = server.api()
        val query = { offset: Int -> RandomPageQuery(startIndex = offset, limit = 40, seed = "session-seed") }

        val pages = listOf(0, 40, 80).map { offset ->
            val response = requestSeededOrNull(api, query(offset)) ?: error("seeded walk rejected at $offset")
            seededRandomPage(response, baseUrl, query(offset))
        }

        val walked = pages.flatMap { page -> page.items.map(TvItem::id) }
        assertEquals(120, walked.size)
        assertEquals("no duplicates and no page restart", walked.distinct().size, walked.size)
        assertEquals(listOf(40, 80, 120), pages.map { it.nextStartIndex })
        assertEquals(listOf(true, true, false), pages.map { it.hasMore })
        assertEquals(List(3) { "session-seed" }, pages.map { it.seed })

        // Returning to the same offset must show the same films in the same order.
        val replay = requestSeededOrNull(api, query(40))?.let { seededRandomPage(it, baseUrl, query(40)) }
        assertEquals(pages[1].items.map(TvItem::id), replay?.items?.map(TvItem::id))
    }

    @Test
    fun `a small catalogue fills once and reports the end instead of looping`() = runTest {
        val server = FakeCatalogServer(catalogIds(12))
        val api = server.api()

        val pool = fetchSeededRandomItems(api, baseUrl, limit = 40, filters = emptySet(), seed = "small-seed", refresh = false)

        assertEquals(12, pool?.size)
        assertEquals(pool?.map { it.id }?.distinct(), pool?.map { it.id })
        assertEquals(1, server.requests.size)
        assertEquals("small-seed", server.requests.single().seed)
    }
}
