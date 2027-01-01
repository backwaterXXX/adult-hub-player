package com.adulthub.tv.ui.library

import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.TvItemsPage
import io.mockk.mockk

internal data class RecordedRequest(
    val startIndex: Int,
    val limit: Int,
    val filters: Set<ItemFilter>,
    val category: String?,
    val studio: String?,
    val performerId: String?,
    val minDuration: Int?,
    val maxDuration: Int?,
    val quality: String?,
    val seed: String?,
    val refresh: Boolean
)

/**
 * The recording repository the random tab tests drive: it keeps every positional request the
 * controller made and answers from a queue the test controls, so a test can state what the walk
 * looked like instead of stubbing the HTTP layer twice.
 */
internal class RecordingLibraryRepository :
    LibraryRepository(
        mockk<AdultHubClientManager>(relaxed = true),
        mockk(relaxed = true)
    ) {
    var page: (suspend (RecordedRequest) -> Result<TvItemsPage>)? = null
    val requestedOffsets = mutableListOf<Int>()
    val requestedLimits = mutableListOf<Int>()
    val requestedSeeds = mutableListOf<String?>()
    val requestedRefresh = mutableListOf<Boolean>()
    var lastFilters: Set<ItemFilter> = emptySet()
    var lastCategory: String? = null
    var lastStudio: String? = null
    var lastPerformerId: String? = null
    var lastMinDuration: Int? = null
    var lastMaxDuration: Int? = null
    var lastQuality: String? = null

    override suspend fun getRandomItemsPage(
        startIndex: Int,
        limit: Int,
        filters: Set<ItemFilter>,
        category: String?,
        studio: String?,
        performerId: String?,
        minDuration: Int?,
        maxDuration: Int?,
        quality: String?,
        seed: String?,
        refresh: Boolean
    ): Result<TvItemsPage> {
        val req = RecordedRequest(
            startIndex = startIndex,
            limit = limit,
            filters = filters,
            category = category,
            studio = studio,
            performerId = performerId,
            minDuration = minDuration,
            maxDuration = maxDuration,
            quality = quality,
            seed = seed,
            refresh = refresh
        )
        requestedOffsets += startIndex
        requestedLimits += limit
        requestedSeeds += seed
        requestedRefresh += refresh
        lastFilters = filters
        lastCategory = category
        lastStudio = studio
        lastPerformerId = performerId
        lastMinDuration = minDuration
        lastMaxDuration = maxDuration
        lastQuality = quality
        return page?.invoke(req) ?: Result.success(TvItemsPage(emptyList(), 0, startIndex))
    }
}
