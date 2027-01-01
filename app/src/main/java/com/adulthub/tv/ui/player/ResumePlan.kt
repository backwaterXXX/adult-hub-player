package com.adulthub.tv.ui.player

import android.content.Context
import com.adulthub.tv.R
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository

internal data class ResumePlan(
    val startPositionMs: Long,
    val pendingResumePositionMs: Long?
)

internal suspend fun resumePlanForItem(item: TvItem, resume: Boolean?, handoffPositionMs: Long?, store: TelegramProgressStore?): ResumePlan {
    if (handoffPositionMs == null) return computeResumePlan(item, resume, store)
    val durationMs = (item.runtimeTicks ?: 0L) / 10_000L
    val position = if (durationMs > 0) handoffPositionMs.coerceAtMost((durationMs - 1_000L).coerceAtLeast(0L)) else handoffPositionMs
    return ResumePlan(startPositionMs = position, pendingResumePositionMs = null)
}

internal suspend fun resolveCachedOrFallbackItem(
    context: Context,
    itemId: String,
    channelRepository: ChannelRepository?
): TvItem? {
    val cachedVideo = channelRepository?.getVideo(itemId)
    if (cachedVideo != null) {
        return TvItem(
            id = cachedVideo.id,
            title = cachedVideo.title.ifBlank { context.getString(R.string.player_channel_video) },
            overview = cachedVideo.description,
            runtimeTicks = (cachedVideo.duration * 10_000_000).toLong(),
            genres = cachedVideo.categories,
            providerVideoId = cachedVideo.providerVideoId.ifBlank {
                cachedVideo.id.removePrefix("telegram:")
            },
            fileSizeBytes = cachedVideo.fileSizeBytes
        )
    }
    if (itemId.contains(":") || itemId.startsWith("-100")) {
        val provRef = if (itemId.startsWith("telegram:")) itemId.removePrefix("telegram:") else itemId
        return TvItem(
            id = itemId,
            title = context.getString(R.string.player_channel_video),
            providerVideoId = provRef
        )
    }
    return null
}

internal suspend fun computeResumePlan(
    item: TvItem,
    resume: Boolean?,
    telegramProgressStore: TelegramProgressStore?
): ResumePlan {
    val provVideoId = item.providerVideoId
    val isTelegram = !provVideoId.isNullOrBlank() &&
        (item.id.contains(":") || item.id.startsWith("telegram:") || item.id.startsWith("-100"))

    val durationMs = item.runtimeTicks
        ?.div(10_000L)
        ?.takeIf { it > 0L }
        ?: ((item.runtimeMinutes ?: 0) * 60_000L)

    val saved = telegramProgressStore?.getProgress(provVideoId ?: item.id)
    val isPlayed = item.isPlayed || (saved != null && saved.isPlayed)

    val resumeMs = when {
        isPlayed -> 0L
        isTelegram -> if (saved != null && !saved.isPlayed) saved.positionMs else 0L
        else -> item.playbackPositionTicks / 10_000L
    }

    // Resume only meaningful progress and avoid jumping to the end credits.
    val shouldPromptResume = resumeMs > 15_000L && (durationMs <= 0L || resumeMs < durationMs - 30_000L)
    val pendingResumePositionMs = if (isTelegram && resume == null && shouldPromptResume) resumeMs else null
    val actualStartPositionMs = when {
        resume == true && shouldPromptResume -> resumeMs
        resume == false -> 0L
        !isTelegram && shouldPromptResume -> resumeMs
        else -> 0L
    }
    return ResumePlan(
        startPositionMs = actualStartPositionMs,
        pendingResumePositionMs = pendingResumePositionMs
    )
}

internal suspend fun resolveNextRandomItem(
    context: Context,
    libraryRepository: LibraryRepository,
    channelRepository: ChannelRepository?,
    currentItem: TvItem?,
    libraryId: String?,
    currentId: String?
): TvItem? {
    val byGenre = currentItem?.genres?.firstOrNull()?.let { genre ->
        libraryRepository.getRandomItemFiltered(
            parentId = libraryId,
            excludeItemId = currentId,
            genres = listOf(genre)
        ).getOrNull()
    }
    if (byGenre != null) return byGenre

    // A performer id is sent as it is: the catalogue resolves catalog ids and `name:` refs
    // alike, so a non-UUID id used to skip the filter and draw from the whole catalogue.
    val performerId = currentItem?.people?.shuffled()?.firstOrNull()?.id
    if (!performerId.isNullOrBlank()) {
        val byPerformer = libraryRepository.getRandomItemFiltered(
            parentId = libraryId,
            excludeItemId = currentId,
            performerId = performerId
        ).getOrNull()
        if (byPerformer != null) return byPerformer
    }

    val byStudio = currentItem?.studios?.firstOrNull()?.let { studio ->
        libraryRepository.getRandomItemFiltered(
            parentId = libraryId,
            excludeItemId = currentId,
            studios = listOf(studio)
        ).getOrNull()
    }
    if (byStudio != null) return byStudio

    val fallback = libraryRepository.getRandomItem(
        parentId = libraryId,
        excludeItemId = currentId
    ).getOrNull()
    if (fallback != null) return fallback

    val cached = channelRepository?.getRandomCachedVideo(excludeId = currentId) ?: return null
    return TvItem(
        id = cached.id,
        title = cached.title.ifBlank { context.getString(R.string.player_channel_video) },
        overview = cached.description,
        runtimeTicks = (cached.duration * 10_000_000).toLong(),
        genres = cached.categories,
        providerVideoId = cached.providerVideoId.ifBlank {
            cached.id.removePrefix("telegram:")
        },
        fileSizeBytes = cached.fileSizeBytes
    )
}

internal suspend fun persistPlaybackProgress(
    item: TvItem,
    positionMs: Long,
    isEnded: Boolean,
    accountKey: String?,
    telegramProgressStore: TelegramProgressStore?
) {
    val provVideoId = item.providerVideoId
        ?: item.id.takeIf { it.startsWith("telegram:") || it.contains(":") || it.startsWith("-100") }
        ?: return

    val durationMs = item.runtimeTicks?.div(10_000L) ?: 0L
    if (isEnded || (durationMs > 0L && positionMs >= durationMs * 0.90f)) {
        telegramProgressStore?.markPlayed(
            providerVideoId = provVideoId,
            isPlayed = true,
            title = item.title,
            thumbnailUrl = item.posterUrl,
            channelId = item.channelId,
            accountKey = accountKey
        )
    } else if (positionMs > 15_000L) {
        telegramProgressStore?.saveProgress(
            providerVideoId = provVideoId,
            positionMs = positionMs,
            durationMs = durationMs,
            title = item.title,
            thumbnailUrl = item.posterUrl,
            channelId = item.channelId,
            isPlayed = item.isPlayed,
            accountKey = accountKey
        )
    }
}
