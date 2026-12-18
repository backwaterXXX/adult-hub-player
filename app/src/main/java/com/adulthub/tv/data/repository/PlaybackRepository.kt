package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.PlaybackDescriptorDto
import com.adulthub.tv.data.api.PlaybackQualityReportDto
import com.adulthub.tv.data.api.PlaybackQualityReportV2Dto
import com.adulthub.tv.data.api.PlaybackRenditionDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.api.WatchProgressUpdateDto
import com.adulthub.tv.data.api.playbackQualityMetricsVersionOf
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.PlayMethod
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.resolver.ORIGINAL_VARIANT_ID
import com.adulthub.tv.data.resolver.VideoVariant
import com.adulthub.tv.data.resolver.VideoVariantsResult
import com.adulthub.tv.data.resolver.classifyVariantsError
import com.adulthub.tv.diagnostics.AppLog as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException

private const val PLAYBACK_TAG = "PlaybackRepository"
private const val PLAYBACK_CACHE_LIMIT = 2048

private suspend inline fun <T> capturePlaybackResult(crossinline block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

private data class ResolvedPlaybackSelection(
    val descriptor: PlaybackDescriptorDto,
    val rendition: PlaybackRenditionDto?,
    val selectedVariantId: String?,
    val resolvedVariantId: String?,
    val isSourceSelection: Boolean
)

open class PlaybackRepository(
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore
) {
    // Bounded per-session caches: long-lived processes keep flat memory while
    // recent playback items stay warm. Invalidate drops them on account change.
    private val itemDurations = BoundedLruCache<String, Int>(PLAYBACK_CACHE_LIMIT)
    private val itemPlayedStatus = BoundedLruCache<String, Boolean>(PLAYBACK_CACHE_LIMIT)

    @Volatile
    private var qualityMetricsCapability: Pair<SessionIdentity, Int>? = null

    /**
     * Drops the per-account playback caches. Durations and played flags belong to one
     * account: a played flag of the previous user must not leak into the watch-progress
     * reports of the next one. The repository module invalidates on account changes.
     */
    fun invalidateCache() {
        itemDurations.clear()
        itemPlayedStatus.clear()
        qualityMetricsCapability = null
    }

    /**
     * The sign-in that is active now.
     *
     * A refresh keeps the identity, so a long-running playback is not cut off by
     * a token refresh; a new sign-in replaces it, so its queued reports are
     * dropped instead of being written into the next account.
     */
    open fun currentSessionIdentity(): SessionIdentity? = clientManager.currentSessionIdentity()

    /**
     * The client of the sign-in that owns a report, or null when it is gone.
     *
     * The owner check and the write have to use one session. Resolving the active
     * session at send time would let a sign-in that lands in between receive the
     * position of the previous user, so the client is pinned to the token of the
     * session that owns the report; its requests are never replayed with the token
     * of another sign-in.
     */
    private fun apiForOwner(owner: SessionIdentity?): AdultHubApi? {
        val session = clientManager.getSessionSnapshot() ?: return null
        return session.takeIf { owner == null || it.identity == owner }
            ?.let { clientManager.createApi(it.serverUrl, it.accessToken) }
    }

    internal fun updatePlayedStatus(itemId: String, isPlayed: Boolean) {
        itemPlayedStatus[itemId] = isPlayed
    }

    private suspend fun resolvePlaybackSelection(
        api: AdultHubApi,
        itemId: String,
        variantId: String?
    ): ResolvedPlaybackSelection {
        val sourceParts = variantId?.takeIf { it.startsWith("source:") }?.split(':', limit = 3)
        var resolvedVariantId = variantId
        var selectionUnavailable = false
        var descriptor = try {
            api.getPlaybackDescriptor(itemId, sourceParts?.getOrNull(1))
        } catch (error: HttpException) {
            if (error.code() != 404 || variantId == null) throw error
            selectionUnavailable = true
            resolvedVariantId = null
            api.getPlaybackDescriptor(itemId)
        }

        var selectedVariantId = (if (selectionUnavailable) null else sourceParts?.getOrNull(2) ?: variantId)
            ?.trim()?.takeIf { it.isNotEmpty() && it != ORIGINAL_VARIANT_ID }
        var selectedRendition = descriptor.renditions.firstOrNull { it.id == selectedVariantId }
        if (resolvedVariantId != null && selectedVariantId != null && selectedRendition == null) {
            descriptor = api.getPlaybackDescriptor(itemId)
            resolvedVariantId = null
            selectedVariantId = null
            selectedRendition = null
        }

        return ResolvedPlaybackSelection(
            descriptor = descriptor,
            rendition = selectedRendition,
            selectedVariantId = selectedVariantId,
            resolvedVariantId = resolvedVariantId,
            isSourceSelection = sourceParts != null
        )
    }

    open suspend fun resolvePlaybackInfo(
        item: TvItem,
        variantId: String? = null
    ): Result<PlaybackInfo> = withContext(Dispatchers.IO) {
        try {
            // Canonical catalog ids are provider ids ("telegram:<channel>:<msg>:<file>"), so the
            // only id this cannot resolve is an empty one.
            if (item.id.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("Cannot start playback without a video id")
                )
            }
            if (item.isPlayed) {
                itemPlayedStatus[item.id] = true
            }

            val api = clientManager.getApi()
            val selection = resolvePlaybackSelection(api, item.id, variantId)
            val descriptor = selection.descriptor
            val selectedRendition = selection.rendition

            val durationSec = descriptor.durationSeconds?.toInt()
                ?: item.runtimeTicks?.div(10_000_000L)?.toInt()
                ?: 0
            if (durationSec > 0) {
                itemDurations[item.id] = durationSec
            }

            val streamPath = selectedRendition?.streamPath ?: descriptor.streamPath

            val session = clientManager.getSessionSnapshot()
                ?: (
                    clientManager.currentServerUrl?.let { url ->
                        com.adulthub.tv.data.api.ClientSession(
                            serverUrl = url,
                            accessToken = clientManager.currentAccessToken.orEmpty(),
                            userId = clientManager.currentUserId.orEmpty(),
                            username = clientManager.currentUsername.orEmpty()
                        )
                    }
                    )
                ?: return@withContext Result.failure(IllegalStateException("No authenticated server session for playback"))

            val origin = session.serverUrl
            if (origin.isBlank()) {
                return@withContext Result.failure(IllegalStateException("No server origin configured for playback"))
            }
            val allowedOrigin = settingsDataStore.requireAllowedServiceUrl(origin).normalized
            val streamUrl = "${allowedOrigin.trimEnd('/')}/${streamPath.trimStart('/')}"
            settingsDataStore.requireAllowedServiceUrl(streamUrl, allowQuery = true)

            val token = session.accessToken
            val headers = if (token.isNotBlank()) {
                mapOf("Authorization" to "Bearer $token")
            } else {
                emptyMap()
            }

            val playbackInfo = PlaybackInfo(
                itemId = item.id,
                streamUrl = streamUrl,
                mediaSourceId = selectedRendition?.id ?: descriptor.videoId,
                playSessionId = null,
                startPositionTicks = item.playbackPositionTicks,
                headers = headers,
                playMethod = PlayMethod.DIRECT_PLAY,
                title = item.title,
                fileSizeBytes = selectedRendition?.fileSizeBytes ?: descriptor.fileSizeBytes ?: item.fileSizeBytes,
                container = descriptor.mimeType?.substringAfterLast('/') ?: "mp4",
                durationMs = descriptor.durationSeconds?.let { (it * 1000).toLong() } ?: item.runtimeTicks?.div(10_000L),
                resolverVideoId = descriptor.videoId,
                variantId = selection.resolvedVariantId?.takeIf { selection.isSourceSelection }
                    ?: selection.selectedVariantId
            )
            Result.success(playbackInfo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fires a focus-time prewarm so the resolver warms the Telegram resolve
     * chain before the user presses play. Silent by design: focus is a hint,
     * never a user-visible flow, so failures and a missing sign-in are dropped.
     */
    open suspend fun prewarm(videoId: String) {
        if (videoId.isBlank()) return
        withContext(Dispatchers.IO) {
            val api = clientManager.getApiOrNull() ?: return@withContext
            try {
                api.prewarmPlaybackStream(videoId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d(PLAYBACK_TAG, "Prewarm hint dropped for $videoId: ${error.message}")
            }
        }
    }

    open suspend fun fetchVideoVariants(resolverVideoId: String?): VideoVariantsResult {
        if (resolverVideoId.isNullOrBlank()) {
            return VideoVariantsResult.OriginalOnly
        }
        return try {
            val api = clientManager.getApiOrNull() ?: return VideoVariantsResult.OriginalOnly
            val descriptor = api.getPlaybackDescriptor(resolverVideoId, includeSources = true)
            val automaticVariants = descriptor.renditions.map { r ->
                VideoVariant(
                    id = r.id,
                    isOriginal = r.isDefault,
                    width = r.width,
                    height = r.height,
                    codec = null,
                    mimeType = r.mimeType,
                    fileSizeBytes = r.fileSizeBytes,
                    durationSec = descriptor.durationSeconds,
                    bitrate = null,
                    estimatedAverageBitrate = null,
                    sourceLabel = "Auto".takeIf { descriptor.sources.isNotEmpty() }
                )
            }
            val sourceVariants = descriptor.sources.flatMap { source ->
                source.renditions.map { r ->
                    VideoVariant(
                        id = r.id, isOriginal = r.isDefault,
                        width = r.width, height = r.height, codec = null,
                        mimeType = r.mimeType, fileSizeBytes = r.fileSizeBytes,
                        durationSec = descriptor.durationSeconds, bitrate = null,
                        estimatedAverageBitrate = null, sourceLabel = source.label
                    )
                }
            }
            val allVariants = automaticVariants + sourceVariants
            if (allVariants.size > 1) {
                VideoVariantsResult.Available(allVariants)
            } else {
                VideoVariantsResult.OriginalOnly
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            classifyVariantsError(error)
        }
    }

    open suspend fun reportPlaybackStart(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long = 0L,
        playSessionId: String? = null,
        canSeek: Boolean,
        playMethod: PlayMethod,
        owner: SessionIdentity? = null
    ): Result<Unit> = Result.success(Unit)

    open suspend fun reportPlaybackQuality(
        report: PlaybackQualityReportDto,
        owner: SessionIdentity?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        capturePlaybackResult {
            // Quality telemetry belongs to the authenticated session that started
            // the playback and is dropped if that session has since changed.
            val api = apiForOwner(owner) ?: return@capturePlaybackResult
            api.reportPlaybackQuality(report)
            Unit
        }
    }

    /**
     * Confirms metrics_version=2 from /api/v1/version before sending the partial
     * report. A failed probe or an older server keeps the client on the unchanged v1
     * payload.
     */
    open suspend fun playbackQualityMetricsVersion(owner: SessionIdentity?): Int = withContext(Dispatchers.IO) {
        val effectiveOwner = owner ?: currentSessionIdentity() ?: return@withContext 1
        qualityMetricsCapability?.takeIf { it.first == effectiveOwner }?.let { return@withContext it.second }
        val version = try {
            val api = apiForOwner(effectiveOwner) ?: return@withContext 1
            api.getVersion()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val result = playbackQualityMetricsVersionOf(version)
        qualityMetricsCapability = effectiveOwner to result
        result
    }

    open suspend fun reportPlaybackQualityV2(
        report: PlaybackQualityReportV2Dto,
        owner: SessionIdentity?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        capturePlaybackResult {
            val api = apiForOwner(owner) ?: return@capturePlaybackResult
            api.reportPlaybackQualityV2(report)
            Unit
        }
    }

    open suspend fun reportPlaybackProgress(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long,
        playSessionId: String? = null,
        isPaused: Boolean = false,
        canSeek: Boolean,
        playMethod: PlayMethod,
        durationSeconds: Int? = null,
        isPlayed: Boolean? = null,
        owner: SessionIdentity? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        capturePlaybackResult {
            if (itemId.isBlank()) {
                // Without a video id there is nothing to report; local progress is still kept.
                return@capturePlaybackResult
            }
            // The report belongs to the account that started the playback. An account
            // switch in the meantime must not turn it into a write of the next user.
            val api = apiForOwner(owner) ?: return@capturePlaybackResult
            val posSeconds = (positionTicks / 10_000_000L).toInt()
            val duration = durationSeconds ?: itemDurations[itemId] ?: 0
            val wasPlayed = itemPlayedStatus[itemId] ?: false
            val played = isPlayed ?: (wasPlayed || (duration > 0 && posSeconds >= (duration * 0.90).toInt()))
            if (played) {
                itemPlayedStatus[itemId] = true
            }
            api.putWatchProgress(
                videoId = itemId,
                body = WatchProgressUpdateDto(
                    positionSeconds = posSeconds,
                    durationSeconds = duration,
                    isPlayed = played
                )
            )
            Unit
        }
    }

    open suspend fun reportPlaybackStopped(
        itemId: String,
        mediaSourceId: String?,
        positionTicks: Long,
        playSessionId: String? = null,
        durationSeconds: Int? = null,
        isPlayed: Boolean? = null,
        owner: SessionIdentity? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        capturePlaybackResult {
            if (itemId.isBlank()) {
                // Without a video id there is nothing to report; local progress is still kept.
                return@capturePlaybackResult
            }
            // The final write of a playback that belongs to the previous account is
            // dropped instead of storing that position on the new account.
            val api = apiForOwner(owner) ?: return@capturePlaybackResult
            val posSeconds = (positionTicks / 10_000_000L).toInt()
            val duration = durationSeconds ?: itemDurations[itemId] ?: 0
            val wasPlayed = itemPlayedStatus[itemId] ?: false
            val played = isPlayed ?: (wasPlayed || (duration > 0 && posSeconds >= (duration * 0.90).toInt()))
            if (played) {
                itemPlayedStatus[itemId] = true
            }
            api.putWatchProgress(
                videoId = itemId,
                body = WatchProgressUpdateDto(
                    positionSeconds = posSeconds,
                    durationSeconds = duration,
                    isPlayed = played
                )
            )
            Unit
        }
    }
}
