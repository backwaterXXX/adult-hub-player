package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.CatalogPerformerDetailDto
import com.adulthub.tv.data.api.CatalogPerformerListResponseDto
import com.adulthub.tv.data.api.CatalogPerformerRefDto
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.resolver.PerformerBioDto
import com.adulthub.tv.data.resolver.ResolverApi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PersonRepositoryTest {

    private val clientManager: AdultHubClientManager = mockk(relaxed = true)
    private val resolverApi: ResolverApi = mockk(relaxed = true)
    private val settingsDataStore: SettingsDataStore = mockk(relaxed = true)
    private val mockApi: AdultHubApi = mockk(relaxed = true)

    private val repository = PersonRepository(
        clientManager = clientManager,
        resolverApi = resolverApi,
        settingsDataStore = settingsDataStore
    )

    init {
        coEvery { clientManager.getApi() } returns mockApi
        every { clientManager.currentServerUrl } returns "https://adulthub.example.com"
    }

    @Test
    fun `getPersonsPage forwards pagination and search filters`() = runTest {
        val mockResponse = CatalogPerformerListResponseDto(
            items = listOf(
                CatalogPerformerRefDto(
                    id = "performer-1",
                    name = "Jane Doe",
                    photoUrl = "https://example.com/jane.jpg",
                    videoCount = 15
                )
            ),
            totalCount = 42,
            offset = 20,
            limit = 60
        )
        coEvery {
            mockApi.getPerformers(
                offset = 20,
                limit = 60,
                q = "Jane",
                letter = "J"
            )
        } returns mockResponse

        val result = repository.getPersonsPage(
            startIndex = 20,
            limit = 60,
            searchTerm = "Jane",
            nameStartsWith = "J"
        )

        assertTrue(result.isSuccess)
        val page = result.getOrThrow()
        assertEquals(42, page.totalRecordCount)
        assertEquals(1, page.persons.size)
        assertEquals("performer-1", page.persons[0].id)
        assertEquals("Jane Doe", page.persons[0].name)
        assertEquals("https://example.com/jane.jpg", page.persons[0].photoUrl)
        assertEquals(15, page.persons[0].movieCount)
    }

    @Test
    fun `getPersonsPage rethrows CancellationException`() = runTest {
        coEvery { mockApi.getPerformers(any(), any(), any(), any(), any(), any(), any()) } throws CancellationException("Cancelled")

        try {
            repository.getPersonsPage()
            fail("Expected CancellationException to be rethrown")
        } catch (e: CancellationException) {
            assertEquals("Cancelled", e.message)
        }
    }

    @Test
    fun `getPersonDetails returns performer details from Adult Hub API`() = runTest {
        val detailDto = CatalogPerformerDetailDto(
            id = "performer-1",
            name = "Jane Doe",
            photoUrl = "https://example.com/photo.jpg",
            bio = "Performer bio",
            birth = "1995-01-01",
            nationality = "US",
            aliases = listOf("JD"),
            videoCount = 25
        )
        coEvery { mockApi.getPerformerDetail("performer-1") } returns detailDto

        val result = repository.getPersonDetails("performer-1", "Jane Doe")

        assertTrue(result.isSuccess)
        val person = result.getOrThrow()
        assertEquals("performer-1", person.id)
        assertEquals("Jane Doe", person.name)
        assertEquals("Performer bio", person.bio)
        assertEquals("1995-01-01", person.birthDate)
        assertEquals("US", person.nationality)
        assertEquals(25, person.movieCount)
    }

    @Test
    fun `getPersonDetails falls back to resolver bio if adult hub detail fails`() = runTest {
        coEvery { mockApi.getPerformerDetail("performer-1") } throws RuntimeException("Not found")
        coEvery { resolverApi.getPerformerBio(any()) } returns PerformerBioDto(
            name = "Jane Doe",
            bio = "Resolver Bio",
            birth = "1990-05-10",
            nationality = "CA"
        )

        val result = repository.getPersonDetails("performer-1", "Jane Doe")

        assertTrue(result.isSuccess)
        val person = result.getOrThrow()
        assertEquals("performer-1", person.id)
        assertEquals("Jane Doe", person.name)
        assertEquals("Resolver Bio", person.bio)
        assertEquals("1990-05-10", person.birthDate)
        assertEquals("CA", person.nationality)
    }

    @Test
    fun `getPersonMovies returns videos for performer`() = runTest {
        val mockResponse = CatalogVideoListResponseDto(
            items = listOf(
                CatalogVideoItemDto(
                    id = "video-10",
                    title = "Movie 10"
                )
            ),
            totalCount = 1,
            offset = 0,
            limit = 50
        )
        coEvery {
            mockApi.getVideos(
                performerId = "performer-1",
                offset = 0,
                limit = 50,
                sort = "latest",
                direction = "desc"
            )
        } returns mockResponse

        val result = repository.getPersonMovies("performer-1", startIndex = 0, limit = 50)

        assertTrue(result.isSuccess)
        val items = result.getOrThrow()
        assertEquals(1, items.size)
        assertEquals("video-10", items[0].id)
    }

    private fun performerRow(index: Int, withPhoto: Boolean = true) = CatalogPerformerRefDto(
        id = "p-$index",
        name = "Performer $index",
        photoUrl = "https://example.com/p-$index.jpg".takeIf { withPhoto },
        videoCount = 1
    )

    /** Records every offset the draw asks for, answering from a stable catalogue sorted by name. */
    private fun fakePerformers(all: List<CatalogPerformerRefDto>): MutableList<Pair<Int, Int>> {
        val asked = mutableListOf<Pair<Int, Int>>()
        coEvery { mockApi.getPerformers(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val offset = firstArg<Int>()
            val limit = secondArg<Int>()
            asked += offset to limit
            CatalogPerformerListResponseDto(
                items = all.drop(offset).take(limit),
                totalCount = all.size,
                offset = offset,
                limit = limit
            )
        }
        return asked
    }

    @Test
    fun `random performers probe the filtered total before drawing`() = runTest {
        val asked = fakePerformers((1..90).map { performerRow(it) })

        val persons = repository.getRandomPersonsWithPhotos(limit = 20, random = Random(5)).getOrThrow()

        assertEquals(0 to 1, asked.first())
        assertEquals(20, persons.size)
        assertEquals(persons.map { it.id }.distinct().size, persons.size)
        assertTrue(asked.all { (offset, limit) -> offset in 0 until 90 && limit <= MAX_CATALOG_PAGE_SIZE })
    }

    @Test
    fun `random performers reach every row of the catalogue instead of the head`() = runTest {
        val asked = fakePerformers((1..90).map { performerRow(it) })
        val draws = 900
        val anchors = mutableListOf<Int>()
        val drawn = mutableListOf<String>()

        repeat(draws) { index ->
            val before = asked.size
            val persons = repository.getRandomPersonsWithPhotos(limit = 1, random = Random(index)).getOrThrow()
            drawn += persons.first().id
            // The draw is the probe plus the cycle it opened, and a cycle always starts at its anchor.
            anchors += asked.drop(before)[1].first
        }

        // One probe plus a single cycle, only split into two windows when it wraps the end of the list.
        assertTrue("the draw read ${asked.size} pages for $draws picks, so it walks the catalogue", asked.size <= draws * 3)
        assertTrue(anchors.all { it in 0 until 90 })
        assertTrue("only ${anchors.toSet().size} of 90 positions were ever picked", anchors.toSet().size >= 60)
        assertTrue("the end of the list must be reachable too", anchors.maxOrNull()!! >= 70)
        assertTrue("the head must not be the default answer", anchors.minOrNull()!! <= 20)
        val counts = drawn.groupingBy { it }.eachCount()
        assertTrue("only ${counts.size} of 90 performers were ever drawn", counts.size >= 86)
        // A uniform draw puts 25 of 90 rows at 27.8% of the hits; reading from the head would be 100%.
        val head = (1..25).sumOf { counts["p-$it"] ?: 0 }
        assertTrue("the first 25 rows got $head of $draws draws", head in (draws * 20 / 100)..(draws * 36 / 100))
    }

    @Test
    fun `an empty performer catalogue is read once instead of walked`() = runTest {
        val asked = fakePerformers(emptyList())

        val persons = repository.getRandomPersonsWithPhotos(limit = 20, random = Random(1)).getOrThrow()

        assertEquals(emptyList<String>(), persons.map { it.id })
        assertEquals(2, asked.size)
    }

    @Test
    fun `catalogue rows without artwork still fill the draw`() = runTest {
        fakePerformers((1..30).map { performerRow(it, withPhoto = false) })

        val persons = repository.getRandomPersonsWithPhotos(limit = 10, random = Random(2)).getOrThrow()

        // Artwork is optional on the server: an empty photo must not collapse the row.
        assertEquals(10, persons.size)
        assertTrue(persons.all { it.photoUrl == null })
    }
}
