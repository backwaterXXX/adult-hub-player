package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.toResolverVideo
import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.SessionOwnerProvider
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.resolver.ResolverApi
import com.adulthub.tv.data.resolver.VideoDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ChannelHistoryPage(
    val videos: List<VideoDto>,
    val nextOffsetId: Long?,
    val hasMore: Boolean,
    val messageCount: Int
)

/**
 * One server-selected page of a channel's catalogue.
 *
 * [fetchedCount] is what the server returned before the client dropped duplicates:
 * the next offset has to advance by that number, otherwise an already seen range is
 * requested again and the rest of the selection hides behind an emptied page.
 */
data class ChannelCatalogPage(
    val videos: List<VideoDto>,
    val fetchedCount: Int,
    val hasMore: Boolean,
    val totalCount: Int
)

/**
 * Reports that a result belongs to a session that is no longer active.
 *
 * The result is dropped instead of being shown or cached for the new session.
 */
class StaleSessionException : RuntimeException("The session changed while the request was running")

private data class CachedEntry<T>(
    val value: T,
    val cachedAtMillis: Long
)

private data class ChannelHistoryKey(
    val channelId: String,
    val offsetId: Long?,
    val limit: Int
)

open class ChannelRepository(
    private val resolverApi: ResolverApi,
    private val accountScope: SessionOwnerProvider? = null,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * The Resolver address the next request will use.
     *
     * A cached channel list and its videos belong to one account and one
     * Resolver, so a response that arrives after the address changed must not
     * fill the cache of the new configuration.
     */
    private val resolverOrigin: (suspend () -> String?)? = null,
    /**
     * Gives access to the canonical catalogue, which selects a channel by its
     * identifier and orders and pages that selection on the server.
     */
    private val clientManager: AdultHubClientManager? = null
) {
    private val videoCacheLock = Any()
    private val videoCache = LinkedHashMap<String, VideoDto>(CACHE_MAX_VIDEOS * 4, 0.75f, true)
    private val videoIdLru = LinkedHashMap<String, Unit>(CACHE_MAX_VIDEOS, 0.75f, true)
    private val aliasesByVideoId = mutableMapOf<String, MutableSet<String>>()
    private var cachedCategories: CachedEntry<List<TvChannel>>? = null
    private val channelHistoryCache = object : LinkedHashMap<ChannelHistoryKey, CachedEntry<ChannelHistoryPage>>(
        CACHE_MAX_HISTORY_PAGES,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ChannelHistoryKey, CachedEntry<ChannelHistoryPage>>?
        ): Boolean = size > CACHE_MAX_HISTORY_PAGES
    }

    fun cacheVideos(videos: List<VideoDto>) {
        synchronized(videoCacheLock) {
            for (v in videos) {
                val aliases = buildSet {
                    add(v.id)
                    if (v.providerVideoId.isNotBlank()) {
                        add(v.providerVideoId)
                        add("${v.provider}:${v.providerVideoId}")
                    }
                    if (v.slug.isNotBlank()) add(v.slug)
                }
                val knownAliases = aliasesByVideoId.getOrPut(v.id) { mutableSetOf() }
                (knownAliases - aliases).forEach(videoCache::remove)
                knownAliases.retainAll(aliases)
                aliases.forEach { alias ->
                    val previousId = videoCache[alias]?.id
                    if (previousId != null && previousId != v.id) {
                        aliasesByVideoId[previousId]?.let { previousAliases ->
                            previousAliases.remove(alias)
                            if (previousAliases.isEmpty()) {
                                aliasesByVideoId.remove(previousId)
                                videoIdLru.remove(previousId)
                            }
                        }
                    }
                    videoCache[alias] = v
                    knownAliases += alias
                }
                videoIdLru[v.id] = Unit
            }

            while (videoIdLru.size > CACHE_MAX_VIDEOS) {
                val oldestVideoId = videoIdLru.keys.first()
                aliasesByVideoId.remove(oldestVideoId).orEmpty().forEach { alias ->
                    if (videoCache[alias]?.id == oldestVideoId) videoCache.remove(alias)
                }
                videoIdLru.remove(oldestVideoId)
            }
        }
    }

    fun cacheVideo(video: VideoDto) {
        cacheVideos(listOf(video))
    }

    /**
     * Drops the cached channels, history pages, and videos of the previous session.
     *
     * The cache holds data of one account and one resolver origin, so it is
     * cleared whenever either of them changes.
     */
    fun invalidateCache() {
        synchronized(videoCacheLock) {
            videoCache.clear()
            videoIdLru.clear()
            aliasesByVideoId.clear()
            cachedCategories = null
            channelHistoryCache.clear()
        }
    }

    /** Clears the cached channel list so the next [getCategories] fetches fresh data. */
    fun invalidateCategoriesCache() {
        synchronized(videoCacheLock) {
            cachedCategories = null
        }
    }

    /** Clears cached history pages for [channelId], or all channels when null. */
    fun invalidateChannelHistory(channelId: String? = null) {
        synchronized(videoCacheLock) {
            if (channelId == null) {
                channelHistoryCache.clear()
            } else {
                channelHistoryCache.keys.removeAll { it.channelId == channelId }
            }
        }
    }

    fun getVideo(id: String): VideoDto? {
        synchronized(videoCacheLock) {
            val video = videoCache[id] ?: videoCache["telegram:$id"]
            if (video != null) videoIdLru[video.id] = Unit
            return video
        }
    }

    fun getRandomCachedVideo(excludeId: String? = null): VideoDto? {
        synchronized(videoCacheLock) {
            val list = videoCache.values.distinctBy { it.id }
                .filter { it.id != excludeId && it.providerVideoId != excludeId }
            return if (list.isNotEmpty()) list.random() else null
        }
    }

    open suspend fun getCategories(): Result<List<TvChannel>> = withContext(Dispatchers.IO) {
        val owner = accountScope?.currentOwner()
        val origin = currentOrigin()
        getFreshCategories()?.let { cached ->
            if (isCurrentRequest(owner, origin)) return@withContext Result.success(cached)
        }
        try {
            val response = resolverApi.getCategories()
            if (!isCurrentRequest(owner, origin)) return@withContext Result.failure(StaleSessionException())
            val channels = response.map {
                TvChannel(
                    id = it.id,
                    title = it.title,
                    slug = it.slug,
                    url = it.url
                )
            }
            synchronized(videoCacheLock) {
                cachedCategories = CachedEntry(channels, clockMillis())
            }
            Result.success(channels)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getChannelHistory(
        channelId: String,
        offsetId: Long? = null,
        limit: Int = 100
    ): Result<ChannelHistoryPage> = withContext(Dispatchers.IO) {
        // The owner is captured before the request runs. A response of a session that
        // ended meanwhile must not fill the cache of the new session.
        val owner = accountScope?.currentOwner()
        val origin = currentOrigin()
        val cacheKey = ChannelHistoryKey(channelId = channelId, offsetId = offsetId, limit = limit)
        getFreshHistoryPage(cacheKey)?.let { cached ->
            if (isCurrentRequest(owner, origin)) {
                cacheVideos(cached.videos)
                return@withContext Result.success(cached)
            }
        }
        try {
            val response = resolverApi.getChannelHistory(
                channelId = channelId,
                offsetId = offsetId,
                limit = limit
            )
            if (!isCurrentRequest(owner, origin)) return@withContext Result.failure(StaleSessionException())
            val deduped = response.videos.distinctBy { it.providerVideoId.ifBlank { it.id } }
            cacheVideos(deduped)
            val page = ChannelHistoryPage(
                videos = deduped,
                nextOffsetId = response.nextOffsetId,
                hasMore = response.hasMore,
                messageCount = response.messageCount
            )
            synchronized(videoCacheLock) {
                channelHistoryCache[cacheKey] = CachedEntry(page, clockMillis())
            }
            Result.success(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    open suspend fun getCategoryVideos(
        channelId: String,
        page: Int = 1,
        sort: String = "latest",
        minDuration: Int? = null
    ): Result<List<VideoDto>> = withContext(Dispatchers.IO) {
        val owner = accountScope?.currentOwner()
        val origin = currentOrigin()
        try {
            val videos = resolverApi.getCategoryVideos(
                channelId = channelId,
                page = page,
                sort = sort,
                minDuration = minDuration
            )
            if (!isCurrentRequest(owner, origin)) return@withContext Result.failure(StaleSessionException())
            val deduped = videos.distinctBy { it.providerVideoId.ifBlank { it.id } }
            cacheVideos(deduped)
            Result.success(deduped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * One page of the channel selection the server already filtered and ordered.
     *
     * The catalogue picks rows by the channel identifier alone, so a second channel
     * that happens to publish under the same name can never join the page.
     */
    open suspend fun getChannelCatalogPage(
        channelId: String,
        offset: Int,
        limit: Int,
        sort: String,
        direction: String,
        minDurationSeconds: Int?,
        maxDurationSeconds: Int?
    ): Result<ChannelCatalogPage> {
        // Resolved before the dispatch: without a catalogue client there is nothing to await.
        val manager = clientManager ?: return Result.failure(IllegalStateException("Adult Hub catalogue is not reachable"))
        val api = manager.getApiOrNull() ?: return Result.failure(IllegalStateException("Adult Hub catalogue is not reachable"))
        return withContext(Dispatchers.IO) {
            val owner = accountScope?.currentOwner()
            val origin = currentOrigin()
            try {
                val response = api.getVideos(
                    offset = offset.coerceAtLeast(0),
                    limit = limit.coerceIn(1, CATALOG_PAGE_LIMIT),
                    sort = sort,
                    direction = direction,
                    channelId = channelId,
                    minDuration = minDurationSeconds,
                    maxDuration = maxDurationSeconds
                )
                if (!isCurrentRequest(owner, origin)) return@withContext Result.failure(StaleSessionException())
                val baseUrl = manager.currentServerUrl.orEmpty()
                val mapped = response.items.map { it.toResolverVideo(baseUrl) }
                val deduped = mapped.distinctBy { it.providerVideoId.ifBlank { it.id } }
                cacheVideos(deduped)
                Result.success(
                    ChannelCatalogPage(
                        videos = deduped,
                        fetchedCount = response.items.size,
                        hasMore = response.hasMore,
                        totalCount = response.totalCount
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    open suspend fun search(query: String): Result<List<VideoDto>> = withContext(Dispatchers.IO) {
        val owner = accountScope?.currentOwner()
        val origin = currentOrigin()
        try {
            val results = resolverApi.search(query = query)
            if (!isCurrentRequest(owner, origin)) return@withContext Result.failure(StaleSessionException())
            val deduped = results.distinctBy { it.providerVideoId.ifBlank { it.id } }
            cacheVideos(deduped)
            Result.success(deduped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** True when the owner of a request is still the active session. */
    private suspend fun isCurrent(owner: SessionOwner?): Boolean = owner == null || accountScope?.isCurrent(owner) != false

    private suspend fun currentOrigin(): String? = resolverOrigin?.invoke()?.trim()?.trimEnd('/')

    /**
     * True when the request still belongs to the active session and to the
     * Resolver address it was sent to.
     */
    private suspend fun isCurrentRequest(owner: SessionOwner?, origin: String?): Boolean = isCurrent(owner) && (origin == null || currentOrigin() == origin)

    private fun getFreshCategories(): List<TvChannel>? = synchronized(videoCacheLock) {
        val entry = cachedCategories ?: return null
        if (clockMillis() - entry.cachedAtMillis >= CATEGORIES_CACHE_TTL_MS) {
            cachedCategories = null
            return null
        }
        entry.value
    }

    private fun getFreshHistoryPage(key: ChannelHistoryKey): ChannelHistoryPage? = synchronized(videoCacheLock) {
        val entry = channelHistoryCache[key] ?: return null
        if (clockMillis() - entry.cachedAtMillis >= HISTORY_CACHE_TTL_MS) {
            channelHistoryCache.remove(key)
            return null
        }
        entry.value
    }
}

private const val CACHE_MAX_VIDEOS = 500
private const val CACHE_MAX_HISTORY_PAGES = 24
private const val CATEGORIES_CACHE_TTL_MS = 5 * 60 * 1000L
private const val HISTORY_CACHE_TTL_MS = 2 * 60 * 1000L

/** The catalogue endpoint refuses a limit above 100. */
private const val CATALOG_PAGE_LIMIT = 100
