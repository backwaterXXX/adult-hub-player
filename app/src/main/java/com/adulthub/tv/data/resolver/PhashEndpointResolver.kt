package com.adulthub.tv.data.resolver

import com.adulthub.tv.data.api.VersionDiscoveryDto
import com.adulthub.tv.data.api.booleanCapability
import com.adulthub.tv.data.local.SettingsDataStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import retrofit2.HttpException

/** Which prefix of the resolver video-phash API is confirmed for an origin. */
enum class PhashApiMode(val id: String) {
    V1("v1"),
    LEGACY("legacy");

    companion object {
        fun fromId(value: String?): PhashApiMode? = entries.firstOrNull { it.id == value }
    }
}

/**
 * The 0.8.6 contract exposes the client pHash routes under /api/v1.
 *
 * Versions before 0.8.6 only have the old /admin/api/v2 prefix. A version
 * response is the reliable signal; an unambiguous missing route is the only
 * other case where the old prefix may be used. Anything uncertain (including
 * 401/403/429/5xx, redirects, disabled feature or a missing video) stays on the
 * new contract and is never retried with a second POST.
 */
internal fun phashApiModeForVersion(version: VersionDiscoveryDto?): PhashApiMode? {
    val explicitV1 = version?.let { discovery ->
        val capabilityV1 = discovery.booleanCapability("video_phash") == true ||
            discovery.booleanCapability("video_phash_v1") == true ||
            discovery.booleanCapability("video-phash") == true
        val endpointV1 = discovery.endpoints.keys.any {
            it.contains("video-phash", ignoreCase = true) || it.contains("video_phash", ignoreCase = true)
        } ||
            discovery.endpoints.values.any { it.contains("video-phash", ignoreCase = true) }
        capabilityV1 || endpointV1
    } ?: false
    val parsed = version?.let { parseServerVersion(it.serverVersion) }
    val atLeast086 = parsed?.let { parts ->
        val majorPositive = parts.first > 0
        val newerMinor = parts.first == 0 && parts.second > 8
        val newerPatch = parts.first == 0 && parts.second == 8 && parts.third >= 6
        majorPositive || newerMinor || newerPatch
    } ?: false
    return when {
        version == null -> null
        explicitV1 -> PhashApiMode.V1
        parsed == null -> null
        atLeast086 -> PhashApiMode.V1
        else -> PhashApiMode.LEGACY
    }
}

internal fun parseServerVersion(value: String?): Triple<Int, Int, Int>? {
    val match = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(value?.trim().orEmpty())
    return match?.let { result ->
        val major = result.groupValues[1].toIntOrNull()
        val minor = result.groupValues[2].toIntOrNull()
        val patch = result.groupValues[3].toIntOrNull()
        if (major != null && minor != null && patch != null) Triple(major, minor, patch) else null
    }
}

internal fun phashThumbnailUrl(baseUrl: String, mode: PhashApiMode, encodedVideoId: String): String {
    val base = baseUrl.trimEnd('/')
    val path = when (mode) {
        PhashApiMode.V1 -> "/api/v1/video-phash/thumbnail"
        PhashApiMode.LEGACY -> "/admin/api/v2/video-phash/thumbnail"
    }
    return "$base$path?video_id=$encodedVideoId"
}

private val NOT_FOUND_BODIES = setOf(
    "",
    "not found",
    """{"detail":"not found"}""",
    """{"error":"not found"}""",
    """{"message":"not found"}"""
)

/**
 * True only when the response cannot be a feature/resource error and therefore
 * proves that the new route does not exist on this server.
 */
internal fun isUnambiguousMissingRoute(error: HttpException): Boolean {
    val code = error.code()
    val raw = if (code == 404) {
        runCatching { error.response()?.errorBody()?.string() }.getOrNull().orEmpty()
    } else {
        ""
    }
    val compact = raw.replace(Regex("""\s+"""), " ").trim().lowercase()
    return code == 405 || (code == 404 && compact in NOT_FOUND_BODIES)
}

open class PhashEndpointResolver(
    private val apiClient: ResolverApiClient,
    private val settingsDataStore: SettingsDataStore
) {
    private val modes = ConcurrentHashMap<String, PhashApiMode>()
    private val unknownCheckedAt = ConcurrentHashMap<String, Long>()

    protected open fun nowMs(): Long = System.currentTimeMillis()

    private suspend fun normalizedBase(resolverUrl: String): String {
        val allowed = settingsDataStore.requireAllowedServiceUrl(resolverUrl).normalized
        return allowed.trimEnd('/')
    }

    open suspend fun resolveMode(resolverUrl: String): PhashApiMode? {
        if (resolverUrl.isBlank()) return null
        return try {
            val base = normalizedBase(resolverUrl)
            val cached = modes[base]
            if (cached != null) {
                cached
            } else {
                val now = nowMs()
                val checked = unknownCheckedAt[base]
                if (checked != null && now - checked in 0 until UNKNOWN_RETRY_MS) {
                    null
                } else {
                    val version = withTimeout(VERSION_TIMEOUT_MS) {
                        apiClient.create(base).getVersion()
                    }
                    val mode = phashApiModeForVersion(version)
                    if (mode != null) {
                        modes[base] = mode
                        unknownCheckedAt.remove(base)
                    } else {
                        unknownCheckedAt[base] = now
                    }
                    mode
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    open fun markMode(resolverUrl: String, mode: PhashApiMode) {
        runCatching {
            // normalizedBase is suspend; callers pass the already validated base URL here.
            modes[resolverUrl.trimEnd('/')] = mode
        }
    }

    open suspend fun modeForConfiguredResolver(): Pair<String, PhashApiMode>? {
        return try {
            val configured = settingsDataStore.getResolverBaseUrl()
            if (configured.isBlank()) return null
            val base = normalizedBase(configured)
            base to (resolveMode(base) ?: PhashApiMode.V1)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    open suspend fun thumbnailUrlForConfiguredResolver(encodedVideoId: String): String? {
        val resolved = modeForConfiguredResolver() ?: return null
        return phashThumbnailUrl(resolved.first, resolved.second, encodedVideoId)
    }

    companion object {
        private const val VERSION_TIMEOUT_MS = 5_000L
        private const val UNKNOWN_RETRY_MS = 60_000L
    }
}
