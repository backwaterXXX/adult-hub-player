package com.adulthub.tv.ui.library

import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.resolver.VideoDto
import java.util.UUID

internal fun applyAllItemsFilters(
    items: List<TvItem>,
    durationFilter: DurationFilter,
    excludedTags: Set<String>,
    unwatchedOnly: Boolean = false
): List<TvItem> {
    return items.filter { item ->
        if (unwatchedOnly && item.isPlayed) {
            return@filter false
        }
        if (excludedTags.isNotEmpty()) {
            val hasExcludedGenre = item.genres.any { g -> excludedTags.any { it.equals(g, ignoreCase = true) } }
            val hasExcludedTag = item.tags.any { t -> excludedTags.any { it.equals(t, ignoreCase = true) } }
            if (hasExcludedGenre || hasExcludedTag) return@filter false
        }
        val durationMinutes = item.runtimeMinutes ?: (item.runtimeTicks?.div(10_000_000L * 60L)?.toInt()) ?: 0
        when (durationFilter) {
            DurationFilter.ALL -> true
            DurationFilter.SHORT -> durationMinutes in 1..14
            DurationFilter.MEDIUM -> durationMinutes in 15..60
            DurationFilter.LONG -> durationMinutes > 60
        }
    }
}

internal fun applyChannelFilters(
    videos: List<VideoDto>,
    durationFilter: DurationFilter,
    excludedTags: Set<String>,
    mode: ChannelSortMode
): List<VideoDto> = sortChannelVideos(
    filterChannelVideos(videos, durationFilter, excludedTags),
    mode
)

/**
 * Keeps the label predicate of [applyChannelFilters] without touching the order,
 * for pages the server has already selected and sorted.
 */
internal fun filterChannelVideos(
    videos: List<VideoDto>,
    durationFilter: DurationFilter,
    excludedTags: Set<String>
): List<VideoDto> = videos.filter { video -> channelVideoMatches(video, durationFilter, excludedTags) }

private fun channelVideoMatches(video: VideoDto, durationFilter: DurationFilter, excludedTags: Set<String>): Boolean {
    if (excludedTags.isNotEmpty()) {
        val hasExcludedCat = video.categories.any { cat -> excludedTags.any { it.equals(cat, ignoreCase = true) } }
        val hasExcludedTitle = excludedTags.any { video.title.contains(it, ignoreCase = true) }
        val hasExcludedPerformer = video.performers.any { p -> excludedTags.any { it.equals(p, ignoreCase = true) } }
        if (hasExcludedCat || hasExcludedTitle || hasExcludedPerformer) return false
    }
    val minutes = (video.duration / 60.0).toInt()
    return when (durationFilter) {
        DurationFilter.ALL -> true
        DurationFilter.SHORT -> minutes in 1..14
        DurationFilter.MEDIUM -> minutes in 15..60
        DurationFilter.LONG -> minutes > 60
    }
}

/**
 * The widest inclusive whole-second window that still holds every duration the label
 * predicate above accepts, for the `min_duration`/`max_duration` pair of the catalogue
 * endpoint. The server filters before it pages, so a window narrower than the predicate
 * would drop matching films from every page at once.
 */
internal fun channelDurationWindowSeconds(filter: DurationFilter): Pair<Int?, Int?> = when (filter) {
    DurationFilter.ALL -> null to null
    DurationFilter.SHORT -> SECONDS_PER_MINUTE to 15 * SECONDS_PER_MINUTE
    DurationFilter.MEDIUM -> 15 * SECONDS_PER_MINUTE to 61 * SECONDS_PER_MINUTE
    DurationFilter.LONG -> 61 * SECONDS_PER_MINUTE to null
}

private const val SECONDS_PER_MINUTE = 60

private fun sortChannelVideos(videos: List<VideoDto>, mode: ChannelSortMode): List<VideoDto> = when (mode) {
    ChannelSortMode.LATEST -> videos

    ChannelSortMode.LONGEST -> videos.sortedWith(
        compareByDescending<VideoDto> { it.duration }
            .thenByDescending { it.id }
    )

    ChannelSortMode.SHORTEST -> videos.sortedWith(
        compareBy<VideoDto> { if (it.duration <= 0.0) Double.MAX_VALUE else it.duration }
            .thenBy { it.id }
    )
}

internal fun filterActors(
    all: List<TvPerson>,
    letter: Char?,
    onlyWithPhoto: Boolean,
    query: String
): List<TvPerson> = all.filter { person ->
    val matchesLetter = letter == null || person.name.startsWith(letter, ignoreCase = true)
    val matchesPhoto = !onlyWithPhoto || !person.primaryImageTag.isNullOrBlank()
    val matchesSearch = query.isBlank() || person.name.contains(query, ignoreCase = true)
    matchesLetter && matchesPhoto && matchesSearch
}

internal fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()
