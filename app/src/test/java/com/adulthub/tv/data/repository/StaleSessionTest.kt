package com.adulthub.tv.data.repository

import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.SessionOwnerProvider
import com.adulthub.tv.data.resolver.CategoryDto
import com.adulthub.tv.data.resolver.ResolverApi
import com.adulthub.tv.data.resolver.VideoDto
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A result of a session that ended must not reach the new session.
 *
 * The channel cache holds videos of one account and one resolver origin, so a
 * late response must neither be shown nor fill the cache again.
 */
class StaleSessionTest {

    private class SwitchableAccountScope : SessionOwnerProvider {
        var owner: SessionOwner = SessionOwner("account-a", "marker-a")

        override suspend fun currentOwner(): SessionOwner = owner

        override suspend fun isCurrent(owner: SessionOwner): Boolean = this.owner.sessionMarker == owner.sessionMarker
    }

    @Test
    fun `a category response of an ended session is rejected and does not fill the cache`() = runTest {
        val scope = SwitchableAccountScope()
        val api = mockk<ResolverApi>()
        coEvery { api.getCategoryVideos(any(), any(), any(), any()) } coAnswers {
            // The session ends while the request runs.
            scope.owner = SessionOwner("account-b", "marker-b")
            listOf(VideoDto(id = "video-1", title = "Old session video"))
        }
        val repository = ChannelRepository(api, scope)

        val result = repository.getCategoryVideos("channel-1")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is StaleSessionException)
        assertNull(repository.getVideo("video-1"))
        assertNull(repository.getRandomCachedVideo())
    }

    @Test
    fun `a search response of an ended session is rejected`() = runTest {
        val scope = SwitchableAccountScope()
        val api = mockk<ResolverApi>()
        coEvery { api.search(any()) } coAnswers {
            scope.owner = SessionOwner("account-b", "marker-b")
            listOf(VideoDto(id = "video-2", title = "Old session video"))
        }
        val repository = ChannelRepository(api, scope)

        val result = repository.search("query")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is StaleSessionException)
        assertNull(repository.getVideo("video-2"))
    }

    @Test
    fun `a response of the previous resolver address is rejected and does not fill the cache`() = runTest {
        val scope = SwitchableAccountScope()
        var origin = "https://resolver-old.example.org"
        val api = mockk<ResolverApi>()
        coEvery { api.getCategories() } coAnswers {
            // The user changes the Resolver address while this request runs.
            origin = "https://resolver-new.example.org"
            listOf(CategoryDto(id = "old", title = "Old channels", slug = "old"))
        }
        val repository = ChannelRepository(api, scope, resolverOrigin = { origin })

        val result = repository.getCategories()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is StaleSessionException)

        // Nothing of the abandoned address was cached, so the next read fetches again.
        coEvery { api.getCategories() } returns listOf(CategoryDto(id = "new", title = "New channels", slug = "new"))
        val second = repository.getCategories()
        assertEquals(listOf("new"), second.getOrThrow().map { it.id })
        coVerify(exactly = 2) { api.getCategories() }
    }

    @Test
    fun `a response of the running session is used`() = runTest {
        val scope = SwitchableAccountScope()
        val api = mockk<ResolverApi>()
        coEvery { api.getCategoryVideos(any(), any(), any(), any()) } returns
            listOf(VideoDto(id = "video-3", title = "Current video"))
        val repository = ChannelRepository(api, scope)

        val result = repository.getCategoryVideos("channel-1")

        assertTrue(result.isSuccess)
        assertTrue(repository.getVideo("video-3") != null)
    }
}
