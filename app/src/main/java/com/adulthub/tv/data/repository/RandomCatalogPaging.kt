package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.api.toTvItem
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.TvItem
import retrofit2.HttpException

// Seeded random paging for the catalogue: one `sort=random` walk per seed, so the next
// offset continues the order the server already promised instead of redrawing it. A server
// without `sort=random` answers with the legacy `sort=latest` walk shuffled by the seed,
// which keeps the same offset contract for the caller.

internal const val RANDOM_POOL_SIZE = 50
internal const val MAX_CATALOG_PAGE_SIZE = 100
internal const val MAX_RANDOM_FILL_REQUESTS = 5
private val UNSUPPORTED_RANDOM_HTTP_CODES = setOf(400, 404, 405, 501)

internal data class RandomPageQuery(
    val startIndex: Int,
    val limit: Int,
    val filters: Set<ItemFilter> = emptySet(),
    val category: String? = null,
    val studio: String? = null,
    val performerId: String? = null,
    val minDuration: Int? = null,
    val maxDuration: Int? = null,
    val quality: String? = null,
    val seed: String? = null,
    val refresh: Boolean = false
)

/** Offset paging advances by the records the server returned, not by the ones a filter removed. */
internal fun pageStart(
    response: CatalogVideoListResponseDto,
    requestedOffset: Int
): Int = if (response.offset == 0 && requestedOffset > 0) requestedOffset else response.offset

/** "Played" has no server parameter, so it is the one filter the client still applies. */
internal fun List<TvItem>.dropPlayed(filters: Set<ItemFilter>): List<TvItem> =
    if (ItemFilter.IS_PLAYED in filters) filter { it.isPlayed } else this

internal fun randomItemsPage(
    ordered: List<TvItem>,
    response: CatalogVideoListResponseDto,
    requestedOffset: Int,
    seed: String?
): TvItemsPage {
    val fetched = response.items.size
    val pageOffset = pageStart(response, requestedOffset)
    return TvItemsPage(
        items = ordered,
        totalRecordCount = response.totalCount,
        startIndex = pageOffset,
        fetchedItemCount = fetched,
        seed = seed,
        hasMore = response.hasMore || (fetched > 0 && pageOffset + fetched < response.totalCount)
    )
}

internal fun appendDistinct(
    items: List<TvItem>,
    collected: LinkedHashMap<String, TvItem>
) {
    items.forEach { collected.putIfAbsent(it.id, it) }
}

internal fun applyPlayedStateFilter(items: List<TvItem>, filters: Set<ItemFilter>): List<TvItem> = when {
    ItemFilter.IS_UNPLAYED in filters -> items.filter { !it.isPlayed }
    ItemFilter.IS_PLAYED in filters -> items.filter { it.isPlayed }
    else -> items
}

internal suspend fun requestSeededOrNull(
    api: AdultHubApi,
    query: RandomPageQuery
): CatalogVideoListResponseDto? = runCatching {
    api.getVideos(
        offset = query.startIndex,
        limit = query.limit,
        sort = "random",
        category = query.category,
        studio = query.studio,
        performerId = query.performerId,
        minDuration = query.minDuration,
        maxDuration = query.maxDuration,
        quality = query.quality,
        isFavorite = true.takeIf { ItemFilter.IS_FAVORITE in query.filters },
        unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in query.filters },
        seed = query.seed,
        refresh = query.refresh.takeIf { it }
    )
}.getOrElse { error ->
    if (error is HttpException && error.code() in UNSUPPORTED_RANDOM_HTTP_CODES) null else throw error
}

internal suspend fun fetchFallbackRandomPage(
    api: AdultHubApi,
    baseUrl: String,
    query: RandomPageQuery
): TvItemsPage {
    val response = api.getVideos(
        offset = query.startIndex,
        limit = query.limit,
        sort = "latest",
        direction = "desc",
        category = query.category,
        studio = query.studio,
        performerId = query.performerId,
        minDuration = query.minDuration,
        maxDuration = query.maxDuration,
        quality = query.quality,
        isFavorite = true.takeIf { ItemFilter.IS_FAVORITE in query.filters },
        unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in query.filters }
    )
    val mapped = response.items.map { it.toTvItem(baseUrl) }
    val ordered = if (query.seed != null) {
        mapped.dropPlayed(query.filters).shuffled(kotlin.random.Random(query.seed.hashCode() xor query.startIndex))
    } else {
        mapped.dropPlayed(query.filters).shuffled()
    }.distinctBy { it.id }
    return randomItemsPage(ordered, response, query.startIndex, query.seed)
}

internal fun seededRandomPage(
    response: CatalogVideoListResponseDto,
    baseUrl: String,
    query: RandomPageQuery
): TvItemsPage {
    val ordered = response.items.map { it.toTvItem(baseUrl) }
        .dropPlayed(query.filters)
        .distinctBy { it.id }
    return randomItemsPage(
        ordered = ordered,
        response = response,
        requestedOffset = query.startIndex,
        seed = response.seed?.takeIf { it.isNotBlank() } ?: query.seed
    )
}

internal suspend fun fetchRandomFallbackPool(
    api: AdultHubApi,
    baseUrl: String,
    isFavorite: Boolean?,
    filters: Set<ItemFilter>,
    limit: Int,
    seed: String?,
    refresh: Boolean
): List<TvItem> {
    val target = limit.coerceAtLeast(0)
    if (target == 0) return emptyList()
    val unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in filters }
    val initial = api.getVideos(
        offset = 0,
        limit = RANDOM_POOL_SIZE,
        sort = "latest",
        isFavorite = isFavorite,
        unwatchedOnly = unwatchedOnly
    )
    val rng = fallbackPoolRandom(seed, refresh)
    val firstBatch = applyPlayedStateFilter(initial.items.map { it.toTvItem(baseUrl) }, filters).shuffled(rng)
    val collected = LinkedHashMap<String, TvItem>()
    if (initial.totalCount > RANDOM_POOL_SIZE) {
        collectFallbackPoolPages(api, baseUrl, filters, isFavorite, unwatchedOnly, rng, initial.totalCount, target, collected)
    }
    appendDistinct(firstBatch, collected)
    return collected.values.take(target).toList()
}

internal fun fallbackPoolRandom(seed: String?, refresh: Boolean): kotlin.random.Random =
    if (!seed.isNullOrBlank() && !refresh) kotlin.random.Random(seed.hashCode()) else kotlin.random.Random.Default

internal suspend fun collectFallbackPoolPages(
    api: AdultHubApi,
    baseUrl: String,
    filters: Set<ItemFilter>,
    isFavorite: Boolean?,
    unwatchedOnly: Boolean?,
    rng: kotlin.random.Random,
    totalCount: Int,
    target: Int,
    collected: LinkedHashMap<String, TvItem>
) {
    val lastOffset = (totalCount - RANDOM_POOL_SIZE).coerceAtLeast(0)
    var offset = rng.nextInt(lastOffset + 1)
    var attempts = 0
    var pageHasItems = true
    while (pageHasItems && offset < totalCount && collected.size < target && attempts < MAX_RANDOM_FILL_REQUESTS) {
        attempts += 1
        val page = api.getVideos(
            offset = offset,
            limit = RANDOM_POOL_SIZE,
            sort = "latest",
            isFavorite = isFavorite,
            unwatchedOnly = unwatchedOnly
        )
        pageHasItems = page.items.isNotEmpty()
        appendDistinct(
            applyPlayedStateFilter(page.items.map { it.toTvItem(baseUrl) }, filters).shuffled(rng),
            collected
        )
        offset += page.items.size
    }
}

internal fun seededFillQuery(
    offset: Int,
    target: Int,
    filters: Set<ItemFilter>,
    seed: String?,
    refresh: Boolean
): RandomPageQuery = RandomPageQuery(
    startIndex = offset,
    limit = target.coerceIn(1, MAX_CATALOG_PAGE_SIZE),
    filters = filters,
    seed = seed,
    refresh = refresh
)

/** Next seeded offset to ask for, or null when the page cannot extend the catalogue walk. */
internal fun advanceSeededFill(
    response: CatalogVideoListResponseDto,
    baseUrl: String,
    filters: Set<ItemFilter>,
    offset: Int,
    collected: LinkedHashMap<String, TvItem>
): Int? {
    val fetched = response.items.size
    if (fetched == 0) return null
    appendDistinct(applyPlayedStateFilter(response.items.map { it.toTvItem(baseUrl) }, filters), collected)
    val next = pageStart(response, offset) + fetched
    val canAdvance = response.hasMore || (response.totalCount > 0 && next < response.totalCount)
    return next.takeIf { canAdvance && it > offset }
}

internal suspend fun fetchSeededRandomItems(
    api: AdultHubApi,
    baseUrl: String,
    limit: Int,
    filters: Set<ItemFilter>,
    seed: String?,
    refresh: Boolean
): List<TvItem>? {
    val target = limit.coerceAtLeast(0)
    if (target == 0) return emptyList()
    return walkSeededCatalog(api, baseUrl, target, filters, seed, refresh)
}

/**
 * One `sort=random` walk: keeps the seed the server answered with and advances the offset by
 * the records it returned, topping up until [target] distinct items are collected. Null asks the
 * caller for the legacy pool (the server rejected `sort=random`, or its first page came back empty
 * although the catalogue is not); an empty list is a genuinely empty catalogue.
 */
private suspend fun walkSeededCatalog(
    api: AdultHubApi,
    baseUrl: String,
    target: Int,
    filters: Set<ItemFilter>,
    seed: String?,
    refresh: Boolean
): List<TvItem>? {
    val collected = LinkedHashMap<String, TvItem>()
    var activeSeed = seed?.takeIf { it.isNotBlank() }
    var offset = 0
    var attempts = 0
    var legacyPool = false
    var finished = false
    while (!finished && collected.size < target && attempts < MAX_RANDOM_FILL_REQUESTS) {
        val isFirst = attempts == 0
        attempts += 1
        val response = requestSeededOrNull(api, seededFillQuery(offset, target, filters, activeSeed, isFirst && refresh))
        if (response == null) {
            legacyPool = isFirst
            finished = true
        } else if (isFirst && response.items.isEmpty()) {
            legacyPool = response.totalCount > 0
            finished = true
        } else {
            if (isFirst) {
                activeSeed = response.seed?.takeIf { it.isNotBlank() } ?: activeSeed
            }
            val next = advanceSeededFill(response, baseUrl, filters, offset, collected)
            finished = next == null
            offset = next ?: offset
        }
    }
    return if (legacyPool) null else collected.values.take(target).toList()
}
