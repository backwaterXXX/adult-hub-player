package com.adulthub.tv.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PlaybackReceiverDto(val name: String, val busy: Boolean)

@Serializable
data class PlaybackHandoffDto(
    val id: String,
    @SerialName("video_id") val videoId: String,
    @SerialName("position_seconds") val positionSeconds: Long
)

@Serializable
data class PlaybackInboxDto(val command: PlaybackHandoffDto? = null)

@Serializable
data class PlaybackHandoffStatusDto(val status: String)
