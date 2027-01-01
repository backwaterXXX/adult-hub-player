package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.CatalogDiscoverResponseDto
import com.adulthub.tv.data.api.WatchProgressUpdateDto
import com.adulthub.tv.data.api.toTvItem
import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvItem
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class TvLibrary(
    val id: String,
    val name: String,
    val collectionType: String? = null
)

data class TvItemsPage(
    val items: List<TvItem>,
    val totalRecordCount: Int,
    val startIndex: Int,
    /**
     * Records the server returned for this page, before the client-side filters
     * removed any of them. Paging has to advance by this number: advancing by
     * [items] would request an already seen range again and hide the rest of the
     * catalogue behind a page that the filter emptied.
     */
    val fetchedItemCount: Int = items.size,
    /** Seeded random ordering the page came from: reuse it for the next offset to avoid repeats. */
    val seed: String? = null,
    /** Server's own verdict; null means this path did not ask for a random ordering. */
    val hasMore: Boolean? = null
) {
    /** Offset of the next page: the server position advanced by the fetched records. */
    val nextStartIndex: Int get() = startIndex + fetchedItemCount
}

internal fun itemSortBy(sortBy: String): String = when (sortBy.lowercase()) {
    "sortname", "name", "title" -> "title"
    "runtime", "duration" -> "duration"
    else -> "latest"
}

open class LibraryRepository(
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore,
    private val telegramProgressStore: TelegramProgressStore? = null,
    private val accountKeyProvider: AccountKeyProvider? = null,
    private val onPlayedStatusChanged: (String, Boolean) -> Unit = { _, _ -> }
) {
    private val catalogChanges = MutableStateFlow(0)
    val hiddenVideoChanges = catalogChanges.asStateFlow()
    private val randomWalkPaths = RandomWalkPaths()

    open suspend fun getLibraries(): Result<List<TvLibrary>> = withContext(Dispatchers.IO) {
        try {
            // Adult Hub operates on a canonical catalog rather than partitioned Jellyfin libraries.
            val libraries = listOf(
                TvLibrary(
                    id = "catalog",
                    name = "Adult Hub",
                    collectionType = "movies"
                )
            )
            Result.success(libraries)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getItems(
        parentId: String? = null,
        startIndex: Int = 0,
        limit: Int = 50,
        sortBy: String = "DateCreated",
        sortOrder: SortOrder = SortOrder.DESCENDING,
        filters: Set<ItemFilter> = emptySet(),
        searchTerm: String? = null,
        genreIds: List<UUID> = emptyList(),
        studioIds: List<UUID> = emptyList(),
        personIds: List<UUID> = emptyList(),
        category: String? = null,
        tag: String? = null,
        studio: String? = null,
        performer: String? = null,
        performerId: String? = null,
        minDuration: Int? = null,
        maxDuration: Int? = null,
        quality: String? = null
    ): Result<TvItemsPage> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val sortKey = itemSortBy(sortBy)
            val direction = if (sortOrder == SortOrder.ASCENDING) "asc" else "desc"
            val isFavorite = if (filters.contains(ItemFilter.IS_FAVORITE)) true else null

            val response = api.getVideos(
                offset = startIndex,
                limit = limit.coerceAtMost(100),
                sort = sortKey,
                direction = direction,
                q = searchTerm?.takeIf { it.isNotBlank() },
                category = category,
                tag = tag,
                studio = studio,
                performer = performer,
                performerId = performerId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = quality,
                isFavorite = isFavorite,
                hiddenOnly = true.takeIf { ItemFilter.IS_HIDDEN in filters },
                // "Unwatched" is filtered server-side before paging so every page is full, the
                // returned totalCount is the unwatched total, and the offset advances over the
                // matching set. Filtering it after the page left the list short/empty and the count raw.
                unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in filters }
            )

            // IS_PLAYED has no server-side parameter, so it is still narrowed here; it pages over
            // the raw range like before, but the unwatched path above no longer needs this pass.
            var items = response.items.map { it.toTvItem(baseUrl) }
            if (ItemFilter.IS_PLAYED in filters) {
                items = items.filter { it.isPlayed }
            }

            val page = TvItemsPage(
                items = items,
                totalRecordCount = response.totalCount,
                startIndex = response.offset,
                fetchedItemCount = response.items.size
            )
            Result.success(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getLatestItems(
        parentId: String? = null,
        limit: Int = 20
    ): Result<List<TvItem>> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val response = api.getVideos(
                offset = 0,
                limit = limit.coerceAtMost(100),
                sort = "latest",
                direction = "desc"
            )
            val items = response.items.map { it.toTvItem(baseUrl) }
            Result.success(items)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getRandomItem(
        parentId: String? = null,
        excludeItemId: String? = null
    ): Result<TvItem?> = getRandomItemFiltered(parentId, excludeItemId)

    open suspend fun getRandomItemFiltered(
        parentId: String? = null,
        excludeItemId: String? = null,
        filters: Set<ItemFilter> = emptySet(),
        genres: List<String> = emptyList(),
        studios: List<String> = emptyList(),
        performerId: String? = null,
        minDuration: Int? = null,
        maxDuration: Int? = null,
        quality: String? = null,
        excludedTags: Set<String> = emptySet()
    ): Result<TvItem?> = withContext(Dispatchers.IO) {
        try {
            val query = RandomPageQuery(
                startIndex = 0,
                limit = 1,
                filters = filters,
                category = genres.firstOrNull(),
                studio = studios.firstOrNull(),
                performerId = performerId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = quality,
                // The server drops the film the user is already looking at, so the draw stays
                // uniform over what is left instead of retrying a rejected first hit.
                excludeVideoId = excludeItemId?.takeIf { it.isNotBlank() },
                refresh = true
            )
            val item = drawUniformItem(
                api = clientManager.getApi(),
                baseUrl = clientManager.currentServerUrl ?: "",
                query = query,
                candidates = randomDrawCandidates(excludedTags.isNotEmpty() || ItemFilter.IS_PLAYED in filters),
                matches = { candidate ->
                    candidate.id != excludeItemId && (candidate.tags + candidate.genres).none { tag ->
                        excludedTags.any { it.equals(tag, ignoreCase = true) }
                    }
                }
            )
            Result.success(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getDiscoverSections(
        limitPerSection: Int = 12,
        seed: String? = null,
        refresh: Boolean = false
    ): Result<CatalogDiscoverResponseDto> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApiOrNull()
                ?: return@withContext Result.failure(IllegalStateException("Client API not initialized"))
            Result.success(api.getDiscover(limitPerSection = limitPerSection, seed = seed, refresh = refresh))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getRandomItemsPage(
        startIndex: Int = 0,
        limit: Int = RANDOM_POOL_SIZE,
        filters: Set<ItemFilter> = emptySet(),
        category: String? = null,
        studio: String? = null,
        performerId: String? = null,
        minDuration: Int? = null,
        maxDuration: Int? = null,
        quality: String? = null,
        seed: String? = null,
        refresh: Boolean = false
    ): Result<TvItemsPage> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val query = RandomPageQuery(
                startIndex = startIndex.coerceAtLeast(0),
                limit = limit.coerceIn(1, MAX_CATALOG_PAGE_SIZE),
                filters = filters,
                category = category,
                studio = studio,
                performerId = performerId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = quality,
                seed = seed?.takeIf { it.isNotBlank() },
                refresh = refresh
            )
            // A walk that already left the seeded path stays on it: page two of a legacy cycle has to
            // continue page one, and asking for `sort=random` again would splice two orderings together.
            val seeded = if (randomWalkPaths.isLegacy(query.seed)) {
                null
            } else {
                requestSeededOrNull(api, query)?.let { seededRandomPage(it, baseUrl, query) }
            }
            // A modern server may answer a seeded walk with an empty page while the catalogue is
            // not empty; that is not an empty draw, so fall through to the uniform legacy walk.
            val page = seeded?.takeUnless { it.items.isEmpty() && it.totalRecordCount > 0 && query.startIndex == 0 }
                ?: fetchFallbackRandomPage(api, baseUrl, query).also { randomWalkPaths.markLegacy(query.seed) }
            Result.success(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getRandomItems(
        parentId: String? = null,
        limit: Int = 20,
        filters: Set<ItemFilter> = emptySet()
    ): Result<List<TvItem>> = getRandomItemsWithSeed(
        parentId = parentId,
        limit = limit,
        filters = filters,
        seed = null,
        refresh = false
    )

    open suspend fun getRandomItemsWithSeed(
        parentId: String? = null,
        limit: Int = 20,
        filters: Set<ItemFilter> = emptySet(),
        seed: String? = null,
        refresh: Boolean = false
    ): Result<List<TvItem>> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val seededItems = fetchSeededRandomItems(api, baseUrl, limit, filters, seed, refresh)
            val result = seededItems ?: fetchRandomFallbackPool(
                api = api,
                baseUrl = baseUrl,
                query = RandomPageQuery(startIndex = 0, limit = limit, filters = filters, seed = seed, refresh = refresh)
            )
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getItemDetails(itemId: String): Result<TvItem> = withContext(Dispatchers.IO) {
        try {
            if (itemId.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("Cannot query catalog detail without a video id")
                )
            }
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val response = api.getVideoDetail(itemId)
            Result.success(response.toTvItem(baseUrl))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getSimilarItems(itemId: String, limit: Int = 12): Result<List<TvItem>> = withContext(Dispatchers.IO) {
        try {
            if (itemId.isBlank() || limit <= 0) {
                return@withContext Result.success(emptyList())
            }
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            Result.success(
                api.getSimilarVideos(itemId, limit.coerceIn(1, 24)).items.map { it.toTvItem(baseUrl) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun setVideoHidden(itemId: String, hidden: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            if (hidden) api.putHiddenVideo(itemId) else api.deleteHiddenVideo(itemId)
            catalogChanges.update { it + 1 }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun drawChannelVideo(
        channelId: String,
        minDuration: Int?,
        maxDuration: Int?,
        unwatchedOnly: Boolean,
        excludeVideoId: String?,
        excludedTags: Set<String>
    ): Result<TvItem?> = withContext(Dispatchers.IO) {
        try {
            val query = RandomPageQuery(
                startIndex = 0,
                limit = 1,
                filters = buildSet { if (unwatchedOnly) add(ItemFilter.IS_UNPLAYED) },
                channelId = channelId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                // The channel is the range this draw stays inside, so the walk is over its records.
                excludeVideoId = excludeVideoId?.takeIf { it.isNotBlank() },
                // Without `refresh` the server keeps its hourly bucket, so pressing "draw another"
                // again in the same hour would hand back the same film.
                refresh = true
            )
            // A dense exclusion list can empty a single sample although the channel has films, so the
            // draw retries on fresh orderings instead of reporting "nothing to draw". It shares the
            // catalogue draw, which also covers a server without `sort=random`.
            val item = drawUniformItem(
                api = clientManager.getApi(),
                baseUrl = clientManager.currentServerUrl.orEmpty(),
                query = query,
                candidates = randomDrawCandidates(excludedTags.isNotEmpty()),
                matches = { candidate -> candidate.id != excludeVideoId && !channelExcludes(candidate, excludedTags) }
            )
            Result.success(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Whether a drawn film carries one of the excluded labels. This is the predicate the channel list
     * applies in `filterChannelVideos` (categories, title, performers) widened by the tags the grid
     * also hides, so a draw can never hand back a film the list would not show.
     */
    private fun channelExcludes(item: TvItem, excludedTags: Set<String>): Boolean = excludedTags.any { tag ->
        item.genres.any { it.equals(tag, ignoreCase = true) } ||
            item.tags.any { it.equals(tag, ignoreCase = true) } ||
            item.title.contains(tag, ignoreCase = true) ||
            item.people.any { it.name.equals(tag, ignoreCase = true) }
    }

    open suspend fun toggleFavorite(itemId: String, markFavorite: Boolean): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (itemId.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("Cannot toggle favorite without a video id")
                )
            }
            val api = clientManager.getApi()
            if (markFavorite) {
                api.putFavorite(itemId)
            } else {
                api.deleteFavorite(itemId)
            }
            Result.success(markFavorite)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun markAsPlayed(itemId: String, isPlayed: Boolean): Result<Boolean> = withContext(Dispatchers.IO) {
        val accountKey = runCatching { accountKeyProvider?.currentKey() }.getOrNull()
        try {
            val api = clientManager.getApiOrNull()
            api?.putWatchProgress(
                videoId = itemId,
                body = WatchProgressUpdateDto(
                    positionSeconds = 0,
                    durationSeconds = 0,
                    isPlayed = isPlayed
                )
            )
            onPlayedStatusChanged(itemId, isPlayed)
            telegramProgressStore?.markPlayed(
                providerVideoId = itemId,
                isPlayed = isPlayed,
                accountKey = accountKey
            )
            Result.success(isPlayed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getGenres(
        parentId: String? = null,
        limit: Int = 200
    ): Result<List<TvCategory>> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val response = api.getCategories(offset = 0, limit = limit.coerceAtMost(200))
            val categories = response.items.map { item ->
                TvCategory(
                    id = item.name,
                    name = item.name,
                    movieCount = item.count
                )
            }
            Result.success(categories)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getGenreMoviesPage(
        genreName: String,
        genreId: String? = null,
        parentId: String? = null,
        startIndex: Int = 0,
        limit: Int = 60
    ): Result<TvItemsPage> = withContext(Dispatchers.IO) {
        try {
            val api = clientManager.getApi()
            val baseUrl = clientManager.currentServerUrl ?: ""
            val response = api.getVideos(
                category = genreName,
                offset = startIndex,
                limit = limit.coerceAtMost(100),
                sort = "latest",
                direction = "desc"
            )
            val page = TvItemsPage(
                items = response.items.map { it.toTvItem(baseUrl) },
                totalRecordCount = response.totalCount,
                startIndex = response.offset
            )
            Result.success(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getGenreMovies(
        genreName: String,
        genreId: String? = null,
        parentId: String? = null,
        startIndex: Int = 0,
        limit: Int = 60
    ): Result<List<TvItem>> = getGenreMoviesPage(
        genreName = genreName,
        genreId = genreId,
        parentId = parentId,
        startIndex = startIndex,
        limit = limit
    ).map { it.items }
}
