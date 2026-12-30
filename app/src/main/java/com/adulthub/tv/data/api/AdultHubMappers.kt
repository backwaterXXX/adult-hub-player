package com.adulthub.tv.data.api

import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPersonRole
import com.adulthub.tv.data.resolver.VideoDto

private val legacyRecommendationReasons = mapOf(
    "Podobny tytuł" to "Similar title",
    "Podobny opis" to "Similar description",
    "Ten sam wykonawca" to "Same performer",
    "Ta sama seria" to "Same series",
    "To samo studio" to "Same studio",
    "Ta sama kategoria" to "Same category",
    "Podobne tagi" to "Similar tags",
    "Ten sam kanał" to "Same channel"
)

internal fun normalizeRecommendationReason(reason: String): String {
    val trimmed = reason.trim()
    return legacyRecommendationReasons[trimmed] ?: trimmed
}

fun CatalogVideoItemDto.toTvItem(baseUrl: String = ""): TvItem {
    val base = baseUrl.trimEnd('/')
    val resolvedPoster = posterUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
        if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
            it
        } else {
            "$base/${it.trimStart('/')}"
        }
    }
    val resolvedBackdrop = backdropUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
        if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
            it
        } else {
            "$base/${it.trimStart('/')}"
        }
    }

    val fallbackTitle = if (durationSeconds >= 60) {
        "Video · ${durationSeconds / 60}m"
    } else {
        "Library Video"
    }

    return TvItem(
        id = id,
        title = title.trim().ifBlank { fallbackTitle },
        overview = plot,
        year = releaseDate?.take(4)?.toIntOrNull(),
        runtimeTicks = durationSeconds.toLong() * 10_000_000L,
        genres = categories,
        tags = tags,
        studios = listOfNotNull(studio?.takeIf { it.isNotBlank() }),
        channelName = channelName?.trim()?.takeIf { it.isNotEmpty() },
        people = performers.map { p ->
            TvPersonRole(
                id = p.id,
                name = p.name,
                role = "Actor",
                type = "Actor",
                primaryImageTag = null
            )
        },
        posterUrl = resolvedPoster,
        backdropUrl = resolvedBackdrop,
        isFavorite = userState?.isFavorite ?: false,
        playbackPositionTicks = (userState?.positionSeconds ?: 0).toLong() * 10_000_000L,
        playedPercentage = userState?.playedPercentage,
        isPlayed = userState?.isPlayed ?: false,
        isHidden = userState?.isHidden ?: false,
        fileSizeBytes = fileSizeBytes,
        width = width,
        height = height,
        quality = quality,
        reasons = reasons.map(::normalizeRecommendationReason).filter { it.isNotBlank() }
    )
}

/**
 * A catalogue row in the shape the channel grid and the player already understand.
 *
 * The canonical identifier of a Telegram row is `telegram:` plus the provider
 * reference, so stripping that prefix reproduces the `<channel>:<message>:<unique>`
 * ref the resolver stream lookup and the watch-progress records are keyed by.
 */
internal fun CatalogVideoItemDto.toResolverVideo(baseUrl: String = ""): VideoDto {
    val providerRef = if (id.startsWith("telegram:")) id.substringAfter("telegram:") else ""
    val base = baseUrl.trimEnd('/')
    val artwork = posterUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
        if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
            it
        } else {
            "$base/${it.trimStart('/')}"
        }
    }
    return VideoDto(
        id = id,
        provider = if (providerRef.isNotEmpty()) "telegram" else "catalog",
        providerVideoId = providerRef,
        title = title,
        slug = providerRef.substringAfterLast(':'),
        url = "",
        thumbnail = artwork,
        duration = durationSeconds.toDouble(),
        performers = performers.map { it.name },
        categories = categories,
        published = releaseDate,
        description = plot,
        fileSizeBytes = fileSizeBytes
    )
}
