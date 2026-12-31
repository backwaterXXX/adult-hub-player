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
import retrofit2.HttpException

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
    val fetchedItemCount: Int = items.size
) {
    /** Offset of the next page: the server position advanced by the fetched records. */
    val nextStartIndex: Int get() = startIndex + fetchedItemCount
}

internal fun itemSortBy(sortBy: String): String = when (sortBy.lowercase()) {
    "sortname", "name", "title" -> "title"
    "runtime", "duration" -> "duration"
    else -> "latest"
}

private const val RANDOM_POOL_SIZE = 50

private data class RandomVideoPool(
    val sampled: List<TvItem>,
    val firstPage: List<TvItem>,
    val totalCount: Int
)

open class LibraryRepository(
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore,
    private val telegramProgressStore: TelegramProgressStore? = null,
    private val accountKeyProvider: AccountKeyProvider? = null,
    private val onPlayedStatusChanged: (String, Boolean) -> Unit = { _, _ -> }
) {
    private val catalogChanges = MutableStateFlow(0)
    val hiddenVideoChanges = catalogChanges.asStateFlow()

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
        genreIds: List<UUID> = emptyList(),
        studioIds: List<UUID> = emptyList(),
        personIds: List<UUID> = emptyList(),
        genres: List<String> = emptyList(),
        studios: List<String> = emptyList(),
        performerId: String? = null,
        minDuration: Int? = null,
        maxDuration: Int? = null,
        quality: String? = null,
        excludedTags: Set<String> = emptySet()
    ): Result<TvItem?> = withContext(Dispatchers.IO) {
        try {
            val pool = fetchRandomVideoPool(
                api = clientManager.getApi(),
                baseUrl = clientManager.currentServerUrl ?: "",
                category = genres.firstOrNull(),
                studio = studios.firstOrNull(),
                performerId = performerId ?: personIds.firstOrNull()?.toString(),
                isFavorite = if (filters.contains(ItemFilter.IS_FAVORITE)) true else null,
                minDuration = minDuration,
                maxDuration = maxDuration,
                quality = quality
            )

            fun eligible(items: List<TvItem>) = items.filterByPlayedState(filters).filter { item ->
                item.id != excludeItemId && (item.tags + item.genres).none { tag ->
                    excludedTags.any { it.equals(tag, ignoreCase = true) }
                }
            }

            val candidates = eligible(pool.sampled).ifEmpty {
                if (pool.sampled === pool.firstPage) emptyList() else eligible(pool.firstPage)
            }
            Result.success(candidates.randomOrNull())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Samples the catalogue at a random offset so repeated calls do not return the same title.
     * The first page is kept as a fallback pool for callers that filter the sample down to nothing.
     */
    private suspend fun fetchRandomVideoPool(
        api: AdultHubApi,
        baseUrl: String,
        category: String?,
        studio: String?,
        performerId: String? = null,
        isFavorite: Boolean?,
        minDuration: Int?,
        maxDuration: Int?,
        quality: String?
    ): RandomVideoPool {
        val firstPage = api.getVideos(
            offset = 0,
            limit = RANDOM_POOL_SIZE,
            sort = "latest",
            category = category,
            studio = studio,
            performerId = performerId,
            isFavorite = isFavorite,
            minDuration = minDuration,
            maxDuration = maxDuration,
            quality = quality
        )
        val totalCount = firstPage.totalCount
        if (totalCount <= RANDOM_POOL_SIZE) {
            val page = firstPage.items.map { it.toTvItem(baseUrl) }
            return RandomVideoPool(sampled = page, firstPage = page, totalCount = totalCount)
        }
        val maxOffset = (totalCount - RANDOM_POOL_SIZE).coerceAtLeast(0)
        val sampled = api.getVideos(
            offset = kotlin.random.Random.nextInt(maxOffset + 1),
            limit = RANDOM_POOL_SIZE,
            sort = "latest",
            category = category,
            studio = studio,
            performerId = performerId,
            isFavorite = isFavorite,
            minDuration = minDuration,
            maxDuration = maxDuration,
            quality = quality
        )
        return RandomVideoPool(
            sampled = sampled.items.map { it.toTvItem(baseUrl) },
            firstPage = firstPage.items.map { it.toTvItem(baseUrl) },
            totalCount = totalCount
        )
    }

    private fun List<TvItem>.filterByPlayedState(filters: Set<ItemFilter>): List<TvItem> = when {
        filters.contains(ItemFilter.IS_UNPLAYED) -> filter { !it.isPlayed }
        filters.contains(ItemFilter.IS_PLAYED) -> filter { it.isPlayed }
        else -> this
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

    private fun applyPlayedFilter(items: List<TvItem>, filters: Set<ItemFilter>): List<TvItem> = when {
        filters.contains(ItemFilter.IS_UNPLAYED) -> items.filter { !it.isPlayed }
        filters.contains(ItemFilter.IS_PLAYED) -> items.filter { it.isPlayed }
        else -> items
    }

    private suspend fun fetchRandomFallbackPool(
        api: AdultHubApi,
        baseUrl: String,
        isFavorite: Boolean?,
        filters: Set<ItemFilter>,
        limit: Int
    ): List<TvItem> {
        val initial = api.getVideos(offset = 0, limit = 50, sort = "latest", isFavorite = isFavorite)
        val totalCount = initial.totalCount
        val pool = if (totalCount <= 50) {
            initial.items.map { it.toTvItem(baseUrl) }
        } else {
            val maxOffset = (totalCount - 50).coerceAtLeast(0)
            val randomOffset = kotlin.random.Random.nextInt(maxOffset + 1)
            api.getVideos(offset = randomOffset, limit = 50, sort = "latest", isFavorite = isFavorite)
                .items.map { it.toTvItem(baseUrl) }
        }
        var items = applyPlayedFilter(pool, filters)
        if (items.isEmpty() && totalCount > 50) {
            items = applyPlayedFilter(initial.items.map { it.toTvItem(baseUrl) }, filters)
        }
        return items.shuffled().take(limit)
    }

    private suspend fun fetchSeededRandomItems(
        api: AdultHubApi,
        baseUrl: String,
        limit: Int,
        filters: Set<ItemFilter>,
        seed: String?,
        refresh: Boolean
    ): List<TvItem>? {
        val isFavorite = if (filters.contains(ItemFilter.IS_FAVORITE)) true else null
        val unwatchedOnly = if (filters.contains(ItemFilter.IS_UNPLAYED)) true else null
        val seeded = runCatching {
            api.getVideos(
                offset = 0,
                limit = limit.coerceIn(1, 50),
                sort = "random",
                isFavorite = isFavorite,
                unwatchedOnly = unwatchedOnly,
                seed = seed,
                refresh = refresh.takeIf { it }
            )
        }.getOrElse { e ->
            if (e is HttpException && e.code() in setOf(400, 404, 405, 501)) null else throw e
        }
        if (seeded == null || seeded.items.isEmpty()) return null
        val filtered = applyPlayedFilter(seeded.items.map { it.toTvItem(baseUrl) }, filters)
        return filtered.takeIf { it.isNotEmpty() }?.take(limit)
    }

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
            val isFavorite = if (filters.contains(ItemFilter.IS_FAVORITE)) true else null
            val seededItems = fetchSeededRandomItems(api, baseUrl, limit, filters, seed, refresh)
            val result = seededItems ?: fetchRandomFallbackPool(api, baseUrl, isFavorite, filters, limit)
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
            val response = clientManager.getApi().getVideos(
                limit = if (excludedTags.isEmpty()) 1 else RANDOM_POOL_SIZE,
                sort = "random",
                channelId = channelId,
                minDuration = minDuration,
                maxDuration = maxDuration,
                unwatchedOnly = true.takeIf { unwatchedOnly },
                excludeVideoId = excludeVideoId
            )
            val matching = response.items.firstOrNull { item ->
                (item.tags + item.categories).none { tag -> excludedTags.any { it.equals(tag, ignoreCase = true) } }
            }
            Result.success(matching?.toTvItem(clientManager.currentServerUrl.orEmpty()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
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
