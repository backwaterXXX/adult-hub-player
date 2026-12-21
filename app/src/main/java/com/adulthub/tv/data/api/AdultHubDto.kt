package com.adulthub.tv.data.api

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

@Serializable
data class VersionDiscoveryDto(
    @SerialName("api_version") val apiVersion: String = "",
    @SerialName("server_version") val serverVersion: String = "",
    @SerialName("status") val status: String = "",
    @SerialName("capabilities") val capabilities: Map<String, JsonElement> = emptyMap(),
    @SerialName("endpoints") val endpoints: Map<String, String> = emptyMap()
)

fun VersionDiscoveryDto.booleanCapability(name: String): Boolean? = (capabilities[name] as? JsonPrimitive)?.booleanOrNull

fun VersionDiscoveryDto.intCapability(name: String): Int? = (capabilities[name] as? JsonPrimitive)?.intOrNull

/** The server advertises metrics_version=2 explicitly; no guessing from a version string. */
fun playbackQualityMetricsVersionOf(version: VersionDiscoveryDto?): Int {
    val explicit = version?.intCapability("playback_quality_metrics_version")
    // Accept the boolean aliases used by synthetic fixtures/mocks as well.
    val aliases = listOf("playback_quality_v2", "playback_quality_metrics_v2", "quality_metrics_v2")
    return when {
        version == null -> 1
        explicit != null -> if (explicit >= 2) 2 else 1
        aliases.any { version.booleanCapability(it) == true } -> 2
        else -> 1
    }
}

@Serializable
data class AuthLoginRequestDto(
    @SerialName("username") val username: String,
    @SerialName("password") val password: String,
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("device_id") val deviceId: String? = null
)

@Serializable
data class AuthLoginResponseDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Int = 900,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("user") val user: AuthUserDto
)

@Serializable
data class PairingInitRequestDto(
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("device_id") val deviceId: String? = null
)

@Serializable
data class PairingInitResponseDto(
    @SerialName("pairing_code") val pairingCode: String,
    @SerialName("secret") val secret: String,
    @SerialName("expires_in") val expiresIn: Int = 300,
    @SerialName("poll_interval_seconds") val pollIntervalSeconds: Int = 2
)

@Serializable
data class PairingStatusResponseDto(
    @SerialName("status") val status: String = "pending",
    @SerialName("expires_in") val expiresIn: Int? = null,
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("user") val user: AuthUserDto? = null
)

@Serializable
data class AuthUserDto(
    @SerialName("id") val id: String,
    @SerialName("username") val username: String
)

@Serializable
data class AuthRefreshRequestDto(
    @SerialName("refresh_token") val refreshToken: String
)

@Serializable
data class AuthRefreshResponseDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Int = 900,
    @SerialName("refresh_token") val refreshToken: String
)

@Serializable
data class AuthRevokeRequestDto(
    @SerialName("refresh_token") val refreshToken: String
)

@Serializable
data class AuthRevokeResponseDto(
    @SerialName("revoked") val revoked: Boolean = false
)

@Serializable
data class CatalogVideoItemDto(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String = "",
    @SerialName("duration_seconds") val durationSeconds: Int = 0,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("date_added") val dateAdded: String? = null,
    @SerialName("studio") val studio: String? = null,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("plot") val plot: String? = null,
    @SerialName("categories") val categories: List<String> = emptyList(),
    @SerialName("tags") val tags: List<String> = emptyList(),
    @SerialName("performers") val performers: List<CatalogPerformerRefDto> = emptyList(),
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("backdrop_url") val backdropUrl: String? = null,
    @SerialName("file_size_bytes") val fileSizeBytes: Long? = null,
    @SerialName("width") val width: Int? = null,
    @SerialName("height") val height: Int? = null,
    /** Server-side tier: "low", "medium", "high" or null when it has no signal. */
    @SerialName("quality") val quality: String? = null,
    @SerialName("user_state") val userState: CatalogUserStateDto? = null,
    @SerialName("reasons") val reasons: List<String> = emptyList()
)

@Serializable
data class CatalogPerformerRefDto(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("photo_url") val photoUrl: String? = null,
    @SerialName("video_count") val videoCount: Int? = null
)

@Serializable
data class CatalogUserStateDto(
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    @SerialName("position_seconds") val positionSeconds: Int = 0,
    @SerialName("played_percentage") val playedPercentage: Double = 0.0,
    @SerialName("is_played") val isPlayed: Boolean = false,
    @SerialName("is_hidden") val isHidden: Boolean = false
)

@Serializable
data class CatalogVideoListResponseDto(
    @SerialName("items") val items: List<CatalogVideoItemDto> = emptyList(),
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("offset") val offset: Int = 0,
    @SerialName("limit") val limit: Int = 50,
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("seed") val seed: String? = null
)

@Serializable
data class CatalogDiscoverSectionDto(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String = "",
    @SerialName("kind") val kind: String = "",
    @SerialName("items") val items: List<CatalogVideoItemDto> = emptyList()
)

@Serializable
data class CatalogDiscoverResponseDto(
    @SerialName("seed") val seed: String? = null,
    @SerialName("sections") val sections: List<CatalogDiscoverSectionDto> = emptyList()
)

@Serializable
data class CatalogTaxonomyItemDto(
    @SerialName("name") val name: String,
    @SerialName("count") val count: Int = 0
)

@Serializable
data class CatalogTaxonomyListResponseDto(
    @SerialName("items") val items: List<CatalogTaxonomyItemDto> = emptyList(),
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("offset") val offset: Int = 0,
    @SerialName("limit") val limit: Int = 100,
    @SerialName("has_more") val hasMore: Boolean = false
)

@Serializable
data class CatalogPerformerDetailDto(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("disambiguation") val disambiguation: String? = null,
    @SerialName("photo_url") val photoUrl: String? = null,
    @SerialName("video_count") val videoCount: Int = 0,
    @SerialName("bio") val bio: String? = null,
    @SerialName("nationality") val nationality: String? = null,
    @SerialName("birth") val birth: String? = null,
    @SerialName("aliases") val aliases: List<String> = emptyList()
)

@Serializable
data class CatalogPerformerListResponseDto(
    @SerialName("items") val items: List<CatalogPerformerRefDto> = emptyList(),
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("offset") val offset: Int = 0,
    @SerialName("limit") val limit: Int = 50,
    @SerialName("has_more") val hasMore: Boolean = false
)

@Serializable
data class CatalogChannelItemDto(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String,
    @SerialName("video_count") val videoCount: Int = 0
)

@Serializable
data class CatalogChannelListResponseDto(
    @SerialName("items") val items: List<CatalogChannelItemDto> = emptyList(),
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("offset") val offset: Int = 0,
    @SerialName("limit") val limit: Int = 50,
    @SerialName("has_more") val hasMore: Boolean = false
)

@Serializable
data class PlaybackDescriptorDto(
    @SerialName("video_id") val videoId: String,
    @SerialName("stream_path") val streamPath: String,
    @SerialName("mime_type") val mimeType: String? = null,
    @SerialName("duration_seconds") val durationSeconds: Double? = null,
    @SerialName("file_size_bytes") val fileSizeBytes: Long? = null,
    @SerialName("width") val width: Int? = null,
    @SerialName("height") val height: Int? = null,
    @SerialName("renditions") val renditions: List<PlaybackRenditionDto> = emptyList(),
    @SerialName("sources") val sources: List<PlaybackSourceDto> = emptyList()
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PlaybackQualityReportDto(
    @SerialName("session_id") val sessionId: String,
    val started: Boolean,
    @SerialName("first_frame_ms") val firstFrameMs: Int? = null,
    @SerialName("rebuffer_count") val rebufferCount: Int = 0,
    @SerialName("rebuffer_duration_ms") val rebufferDurationMs: Long = 0L,
    @SerialName("seek_resume_count") val seekResumeCount: Int = 0,
    @SerialName("seek_resume_avg_ms") val seekResumeAvgMs: Int? = null,
    @SerialName("seek_instant_count") val seekInstantCount: Int = 0,
    @SerialName("dropped_frames") val droppedFrames: Int = 0,
    @SerialName("retry_count") val retryCount: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("client_platform") val clientPlatform: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("video_id") val videoId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("playback_duration_ms") val playbackDurationMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("error_category") val errorCategory: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("buffer_profile") val bufferProfile: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("bitrate_bps") val bitrateBps: Int? = null
)

/**
 * Partial v2 report. Nullable fields keep the default null and
 * @EncodeDefault(NEVER), so an unmeasured value is omitted from JSON instead of
 * being sent as a fabricated zero (or as a null rejected by the 0.8.6 backend
 * for non-nullable counters). Counters remain cumulative session counters.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PlaybackQualityReportV2Dto(
    @SerialName("session_id") val sessionId: String,
    val started: Boolean,
    @SerialName("metrics_version") val metricsVersion: Int = 2,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("first_frame_ms") val firstFrameMs: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("rebuffer_count") val rebufferCount: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("rebuffer_duration_ms") val rebufferDurationMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("seek_resume_count") val seekResumeCount: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("seek_resume_avg_ms") val seekResumeAvgMs: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("seek_instant_count") val seekInstantCount: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("dropped_frames") val droppedFrames: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("retry_count") val retryCount: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("client_platform") val clientPlatform: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("video_id") val videoId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("playback_duration_ms") val playbackDurationMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("error_category") val errorCategory: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("buffer_profile") val bufferProfile: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("bitrate_bps") val bitrateBps: Int? = null
)

@Serializable
data class PrewarmStatusDto(
    val status: String,
    @SerialName("video_id") val videoId: String? = null
)

@Serializable
data class PlaybackSourceDto(
    val id: String,
    val label: String,
    @SerialName("renditions") val renditions: List<PlaybackRenditionDto> = emptyList()
)

@Serializable
data class PlaybackRenditionDto(
    @SerialName("id") val id: String,
    @SerialName("label") val label: String,
    @SerialName("mime_type") val mimeType: String? = null,
    @SerialName("file_size_bytes") val fileSizeBytes: Long? = null,
    @SerialName("width") val width: Int? = null,
    @SerialName("height") val height: Int? = null,
    @SerialName("is_default") val isDefault: Boolean = false,
    @SerialName("stream_path") val streamPath: String
)

@Serializable
data class WatchProgressDto(
    @SerialName("video_id") val videoId: String,
    @SerialName("position_seconds") val positionSeconds: Int = 0,
    @SerialName("duration_seconds") val durationSeconds: Int = 0,
    @SerialName("played_percentage") val playedPercentage: Double = 0.0,
    @SerialName("is_played") val isPlayed: Boolean = false,
    @SerialName("last_watched_at") val lastWatchedAt: String? = null
)

@Serializable
data class WatchProgressUpdateDto(
    @SerialName("position_seconds") val positionSeconds: Int,
    @SerialName("duration_seconds") val durationSeconds: Int,
    @SerialName("is_played") val isPlayed: Boolean,
    @SerialName("last_watched_at") val lastWatchedAt: String? = null
)

@Serializable
data class GenericOkResponseDto(
    @SerialName("ok") val ok: Boolean = true
)
