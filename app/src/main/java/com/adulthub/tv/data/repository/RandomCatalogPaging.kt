package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import com.adulthub.tv.data.api.toTvItem
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.TvItem
import java.security.MessageDigest
import retrofit2.HttpException

// Seeded random paging for the catalogue: one `sort=random` walk per seed, so the next
// offset continues the order the server already promised instead of redrawing it. A server
// without `sort=random` gets a cyclic walk over `sort=latest` that starts at a seed-derived
// offset, which keeps every position equally reachable and the same offset contract for the caller.

internal const val RANDOM_POOL_SIZE = 50
internal const val MAX_CATALOG_PAGE_SIZE = 100
internal const val MAX_RANDOM_FILL_REQUESTS = 5
internal const val MAX_RANDOM_DRAW_ATTEMPTS = 3
internal const val MAX_LEGACY_DRAW_ATTEMPTS = 6
private val UNSUPPORTED_RANDOM_STATUS_CODES = setOf(404, 405, 501)
private val REJECTED_PARAMETER_STATUS_CODES = setOf(400, 422)
private val RANDOM_PARAMETER_NAMES = Regex("\\b(sort|seed|refresh)\\b", RegexOption.IGNORE_CASE)

internal data class RandomPageQuery(
    val startIndex: Int,
    val limit: Int,
    val filters: Set<ItemFilter> = emptySet(),
    val channelId: String? = null,
    val category: String? = null,
    val studio: String? = null,
    val performerId: String? = null,
    val minDuration: Int? = null,
    val maxDuration: Int? = null,
    val quality: String? = null,
    val excludeVideoId: String? = null,
    val seed: String? = null,
    val refresh: Boolean = false
)

/** Offset paging advances by the records the server returned, not by the ones a filter removed. */
internal fun pageStart(
    response: CatalogVideoListResponseDto,
    requestedOffset: Int
): Int = if (response.offset == 0 && requestedOffset > 0) requestedOffset else response.offset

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

/**
 * The played-state narrowing the walk answers with. `unwatched_only` is a server parameter and
 * `played only` is not, so both are enforced on the records here as well: a sample must never show a
 * film the filter excludes, while the offset still advances by the records the server returned.
 */
internal fun applyPlayedStateFilter(items: List<TvItem>, filters: Set<ItemFilter>): List<TvItem> = when {
    ItemFilter.IS_UNPLAYED in filters -> items.filter { !it.isPlayed }
    ItemFilter.IS_PLAYED in filters -> items.filter { it.isPlayed }
    else -> items
}

/**
 * Only a rejection of the random parameters themselves means `sort=random` is unsupported.
 * A 400 for some other reason (an unknown category, a malformed filter) must surface as an
 * error instead of silently degrading the draw to `sort=latest`.
 */
internal fun randomRequestUnsupported(error: Throwable): Boolean {
    val rejection = error as? HttpException ?: return false
    return when (rejection.code()) {
        in UNSUPPORTED_RANDOM_STATUS_CODES -> true
        in REJECTED_PARAMETER_STATUS_CODES -> bodyNamesRandomParameter(rejection)
        else -> false
    }
}

/**
 * A rejected request only means "no random sort" when it names one of the random parameters. The
 * match is on whole words: `unsorted` or `seeded` in a message about some other field must not
 * degrade the draw to `sort=latest` and hide a broken filter.
 */
private fun bodyNamesRandomParameter(error: HttpException): Boolean {
    val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull() ?: return false
    return RANDOM_PARAMETER_NAMES.containsMatchIn(body)
}

internal suspend fun requestSeededOrNull(
    api: AdultHubApi,
    query: RandomPageQuery
): CatalogVideoListResponseDto? = runCatching {
    seededVideos(api, query)
}.getOrElse { error ->
    if (randomRequestUnsupported(error)) null else throw error
}

private suspend fun seededVideos(api: AdultHubApi, query: RandomPageQuery) = api.getVideos(
    offset = query.startIndex,
    limit = query.limit,
    sort = "random",
    channelId = query.channelId,
    category = query.category,
    studio = query.studio,
    performerId = query.performerId,
    minDuration = query.minDuration,
    maxDuration = query.maxDuration,
    quality = query.quality,
    isFavorite = true.takeIf { ItemFilter.IS_FAVORITE in query.filters },
    unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in query.filters },
    excludeVideoId = query.excludeVideoId,
    seed = query.seed,
    refresh = query.refresh.takeIf { it }
)

private suspend fun latestVideos(
    api: AdultHubApi,
    query: RandomPageQuery,
    offset: Int,
    limit: Int
): CatalogVideoListResponseDto = api.getVideos(
    offset = offset.coerceAtLeast(0),
    limit = limit.coerceAtLeast(1),
    sort = "latest",
    direction = "desc",
    channelId = query.channelId,
    category = query.category,
    studio = query.studio,
    performerId = query.performerId,
    minDuration = query.minDuration,
    maxDuration = query.maxDuration,
    quality = query.quality,
    isFavorite = true.takeIf { ItemFilter.IS_FAVORITE in query.filters },
    unwatchedOnly = true.takeIf { ItemFilter.IS_UNPLAYED in query.filters },
    excludeVideoId = query.excludeVideoId
)

/** A uniform value over `total` from the whole seed, so a longer seed is not a weaker draw. */
internal fun digestBound(seed: String?, total: Int): Int {
    if (seed.isNullOrBlank() || total <= 1) return 0
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
    val value = ((digest[0].toInt() and 0x7f) shl 24) or
        ((digest[1].toInt() and 0xff) shl 16) or
        ((digest[2].toInt() and 0xff) shl 8) or
        (digest[3].toInt() and 0xff)
    return value % total
}

/** Where a seeded legacy walk starts: every catalogue position can, not only the newest ones. */
internal fun legacyWalkAnchor(seed: String?, total: Int, random: kotlin.random.Random): Int = if (seed.isNullOrBlank()) {
    if (total <= 1) 0 else random.nextInt(total)
} else {
    digestBound(seed, total)
}

/**
 * Where page [startIndex] of the legacy walk starts. The anchor comes from the seed and the walk
 * steps by the offset, so page two continues the cycle page one opened instead of jumping back into
 * the records page one already covered. A continuation with no seed has no anchor to repeat, so it
 * stays the plain offset window it always was.
 */
internal fun fallbackWalkAnchor(seed: String?, total: Int, startIndex: Int, random: kotlin.random.Random): Int = when {
    total <= 0 -> 0
    seed.isNullOrBlank() && startIndex > 0 -> startIndex.coerceAtLeast(0).mod(total)
    else -> (legacyWalkAnchor(seed, total, random) + startIndex.coerceAtLeast(0)).mod(total)
}

/**
 * The one-item requests a cyclic `sort=latest` window needs. Offsets are wrapped into the
 * catalogue, so a walk that starts near the end continues at the beginning instead of stopping.
 */
internal fun cyclicWindows(total: Int, start: Int, limit: Int): List<IntRange> {
    if (total <= 0 || limit <= 0) return emptyList()
    val first = start.mod(total)
    val take = limit.coerceAtMost(total)
    val head = first until (first + take).coerceAtMost(total)
    val rest = take - head.count()
    return listOf(head) + if (rest > 0) listOf(0 until rest) else emptyList()
}

/**
 * A page of the legacy walk. `startIndex` stays in walk coordinates (0, size, 2*size), the
 * request offsets are the wrapped positions, and one cycle covers the catalogue without repeats.
 */
internal suspend fun fetchFallbackRandomPage(
    api: AdultHubApi,
    baseUrl: String,
    query: RandomPageQuery,
    random: kotlin.random.Random = kotlin.random.Random.Default
): TvItemsPage {
    val total = latestVideos(api, query, offset = 0, limit = 1).totalCount
    val start = query.startIndex.coerceAtLeast(0)
    if (total <= 0 || start >= total) {
        // Nothing is left to walk: the offset ran past the filtered set, so the cycle is over
        // instead of wrapping around and offering the same films a second time.
        return TvItemsPage(emptyList(), total, start, fetchedItemCount = 0, seed = query.seed, hasMore = false)
    }
    val anchor = fallbackWalkAnchor(query.seed, total, start, fallbackDrawRandom(query, random))
    val collected = LinkedHashMap<String, TvItem>()
    var fetched = 0
    for (window in cyclicWindows(total, anchor, minOf(query.limit, total - start))) {
        val response = latestVideos(api, query, offset = window.first, limit = window.count())
        fetched += response.items.size
        val records = response.items.map { it.toTvItem(baseUrl) }
        appendDistinct(applyPlayedStateFilter(records, query.filters), collected)
    }
    val ordered = collected.values.toList().shuffled(legacyOrderRandom(query, anchor))
    return TvItemsPage(
        items = ordered,
        totalRecordCount = total,
        startIndex = start,
        fetchedItemCount = fetched,
        seed = query.seed,
        hasMore = start + fetched < total
    )
}

/**
 * A seeded walk repeats the anchor it promised; an unseeded draw or a conscious shuffle picks a new
 * one from [random], which a caller (or a test) can replace to replay the same sequence.
 */
private fun fallbackDrawRandom(query: RandomPageQuery, random: kotlin.random.Random): kotlin.random.Random = if (query.seed.isNullOrBlank() || query.refresh) {
    random
} else {
    kotlin.random.Random(digestBound(query.seed, Int.MAX_VALUE - 1) + 1)
}

private fun legacyOrderRandom(query: RandomPageQuery, anchor: Int): kotlin.random.Random = if (query.seed.isNullOrBlank()) {
    kotlin.random.Random.Default
} else {
    kotlin.random.Random(digestBound(query.seed, Int.MAX_VALUE - 1) xor anchor)
}

internal fun seededRandomPage(
    response: CatalogVideoListResponseDto,
    baseUrl: String,
    query: RandomPageQuery
): TvItemsPage {
    val ordered = applyPlayedStateFilter(response.items.map { it.toTvItem(baseUrl) }, query.filters)
        .distinctBy { it.id }
    return randomItemsPage(
        ordered = ordered,
        response = response,
        requestedOffset = query.startIndex,
        seed = response.seed?.takeIf { it.isNotBlank() } ?: query.seed
    )
}

/** A legacy server that rejected `sort=random` still fills the pool from a uniform window. */
internal suspend fun fetchRandomFallbackPool(
    api: AdultHubApi,
    baseUrl: String,
    query: RandomPageQuery,
    random: kotlin.random.Random = kotlin.random.Random.Default
): List<TvItem> {
    val target = query.limit.coerceAtLeast(0)
    if (target == 0) return emptyList()
    return fetchFallbackRandomPage(api, baseUrl, query.copy(limit = target, startIndex = 0), random).items.take(target)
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

/**
 * One walk, one ordering. A seed that had to take the cyclic `sort=latest` walk keeps taking it on
 * the offsets after that page, so a session never mixes a legacy window into a `sort=random` walk.
 * The registry is bounded: a seed only matters while the viewer pages through the sample it opened.
 */
internal class RandomWalkPaths(private val capacity: Int = 8) {
    private val legacy = LinkedHashSet<String>()

    @Synchronized
    fun isLegacy(seed: String?): Boolean = seed != null && seed in legacy

    @Synchronized
    fun markLegacy(seed: String?) {
        if (seed.isNullOrBlank() || capacity <= 0) return
        legacy.add(seed)
        while (legacy.size > capacity) {
            legacy.remove(legacy.first())
        }
    }
}

/**
 * One uniform draw out of the whole filtered catalogue. `sort=random` makes the first item of the
 * answer a uniform pick, so a rejected candidate is retried with a fresh ordering instead of
 * walking a window of the newest films; a legacy server draws one position at a time.
 */
internal suspend fun drawUniformItem(
    api: AdultHubApi,
    baseUrl: String,
    query: RandomPageQuery,
    candidates: Int,
    matches: (TvItem) -> Boolean,
    random: kotlin.random.Random = kotlin.random.Random.Default
): TvItem? {
    val narrowed = query.copy(startIndex = 0, limit = candidates.coerceIn(1, MAX_CATALOG_PAGE_SIZE), refresh = true)
    var pick: TvItem? = null
    var unsupported = false
    var exhausted = false
    var attempt = 0
    // A candidate that does not match is worth a fresh ordering; an empty catalogue is an answer and a
    // server without `sort=random` belongs to the legacy walk, so neither keeps the draw asking.
    while (!unsupported && !exhausted && pick == null && attempt < MAX_RANDOM_DRAW_ATTEMPTS) {
        attempt += 1
        val response = runCatching { seededVideos(api, narrowed) }
            .getOrElse { error -> if (randomRequestUnsupported(error)) null else throw error }
        if (response == null) {
            unsupported = true
        } else {
            pick = applyPlayedStateFilter(response.items.map { it.toTvItem(baseUrl) }, query.filters).firstOrNull(matches)
            exhausted = pick == null && response.totalCount <= 0
        }
    }
    return if (unsupported) drawLegacyUniformItem(api, baseUrl, narrowed, matches, random) else pick
}

/** A limit of one is enough unless a filter the server does not know has to narrow the answer. */
internal fun randomDrawCandidates(needsLocalFilter: Boolean): Int = if (needsLocalFilter) RANDOM_POOL_SIZE else 1

private suspend fun drawLegacyUniformItem(
    api: AdultHubApi,
    baseUrl: String,
    query: RandomPageQuery,
    matches: (TvItem) -> Boolean,
    random: kotlin.random.Random
): TvItem? {
    val total = latestVideos(api, query, offset = 0, limit = 1).totalCount
    val draw = fallbackDrawRandom(query, random)
    var pick: TvItem? = null
    var attempt = 0
    // The probe read the filtered total, so every attempt is one uniform position in it rather than a
    // window of the newest films; an empty catalogue is answered by the probe alone.
    while (pick == null && total > 0 && attempt < MAX_LEGACY_DRAW_ATTEMPTS) {
        attempt += 1
        val records = latestVideos(api, query, offset = if (total <= 1) 0 else draw.nextInt(total), limit = 1).items
            .map { it.toTvItem(baseUrl) }
        pick = applyPlayedStateFilter(records, query.filters).firstOrNull(matches)
    }
    return pick
}
