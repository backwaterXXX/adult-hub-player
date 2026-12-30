package com.adulthub.tv.data.model

import androidx.annotation.StringRes
import com.adulthub.tv.R

enum class ChannelSortMode(val id: String, @StringRes val labelRes: Int) {
    LATEST("latest", R.string.sort_latest),
    LONGEST("longest", R.string.sort_longest),
    SHORTEST("shortest", R.string.sort_shortest);

    /** Catalogue sort key that reproduces this mode over the whole channel selection. */
    val catalogSort: String
        get() = when (this) {
            LATEST -> "latest"
            LONGEST, SHORTEST -> "duration"
        }

    /**
     * Catalogue direction for this mode. The server breaks a duration tie on the video
     * identifier, and that tie-breaker does not follow the direction.
     */
    val catalogDirection: String
        get() = when (this) {
            LATEST, LONGEST -> "desc"
            SHORTEST -> "asc"
        }

    companion object {
        fun fromId(id: String?): ChannelSortMode = entries.firstOrNull { it.id == id } ?: LATEST
    }
}
