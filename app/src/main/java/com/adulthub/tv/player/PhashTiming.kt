package com.adulthub.tv.player

import com.adulthub.tv.data.model.TvItem

const val STASH_COMPATIBLE_PHASH_FRAME_COUNT = 25
private val TELEGRAM_VIDEO_ID_REGEX = Regex("""^telegram:-?\d+:\d+:\d{1,20}$""")

/** Item duration wins over the player-reported one; both are normalised to microseconds. */
internal fun resolvePhashDurationUs(runtimeTicks: Long?, playerDurationMs: Long?): Long? {
    val itemDurationUs = runtimeTicks?.takeIf { it > 0L }?.div(10L)?.takeIf { it > 0L }
    if (itemDurationUs != null) return itemDurationUs
    return playerDurationMs?.takeIf { it > 0L }?.times(1_000L)
}

/** Samples the 5%..95% span of the video so intros and credits are skipped. */
internal fun calculatePhashTargetTimestamps(durationUs: Long): List<Long> {
    require(durationUs > 0) { "durationUs must be positive" }
    return List(STASH_COMPATIBLE_PHASH_FRAME_COUNT) { index ->
        (durationUs.toDouble() * (0.05 + 0.90 * index.toDouble() / STASH_COMPATIBLE_PHASH_FRAME_COUNT.toDouble())).toLong()
    }
}

internal fun adultHubVideoId(item: TvItem): String? {
    val raw = item.providerVideoId?.takeIf { it.isNotBlank() }
        ?: item.id.takeIf { it.startsWith("telegram:") }
        ?: return null
    val fullId = if (raw.startsWith("telegram:")) raw else "telegram:$raw"
    return fullId.takeIf { it.matches(TELEGRAM_VIDEO_ID_REGEX) }
}
