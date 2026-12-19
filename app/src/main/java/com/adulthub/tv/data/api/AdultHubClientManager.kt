package com.adulthub.tv.data.api

import android.content.Context
import android.provider.Settings
import com.adulthub.tv.data.local.AuthDataStore
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.network.CleartextOriginInterceptor
import com.adulthub.tv.data.network.ImageTokenOriginPolicy
import com.adulthub.tv.diagnostics.AppLog as Log
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

private const val TAG = "AdultHubClientManager"

/**
 * Identifies one sign-in.
 *
 * A token refresh keeps the identity of the session that was refreshed, while a
 * new sign-in produces a new one, also when the same account signs in again.
 * Anything that outlives a single request is bound to it, so it cannot land in
 * the account that signed in meanwhile.
 */
data class SessionIdentity(
    val serverUrl: String,
    val userId: String,
    /** Increments with every sign-in of this client; a refresh keeps it. */
    val generation: Long
)

data class ClientSession(
    val serverUrl: String,
    val accessToken: String,
    val userId: String,
    val username: String = "",
    val refreshToken: String? = null,
    val generation: Long = 0L
) {
    val identity: SessionIdentity
        get() = SessionIdentity(serverUrl = serverUrl, userId = userId, generation = generation)
}

/**
 * The session that built a request.
 *
 * OkHttp answers a 401 by replaying the request through the authenticator.
 * Without the tag of the sending session a replay that arrives after another
 * account signed in would carry the token of that account, so the tag keeps a
 * replay inside the session that sent the request.
 */
internal data class RequestSessionTag(
    val identity: SessionIdentity,
    val accessToken: String
)

class AdultHubClientManager(
    private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val authDataStore: AuthDataStore? = null,
    /** Carries the guarded token persistence off the OkHttp threads. */
    private val persistenceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    val deviceId: String by lazy {
        val identityPreferences = context.applicationContext
            .getSharedPreferences(DEVICE_ID_PREFERENCES, Context.MODE_PRIVATE)
        identityPreferences.getString(DEVICE_ID_KEY, null) ?: run {
            val androidIdSeed = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull()?.takeIf(String::isNotBlank)
            val stableId = androidIdSeed?.let { seed ->
                UUID.nameUUIDFromBytes("adult-hub-tv:$seed".toByteArray(Charsets.UTF_8)).toString()
            } ?: UUID.randomUUID().toString()

            // Nothing reads the id back from disk in this call, so the write can flush
            // in the background instead of blocking the thread that first asked for it.
            identityPreferences.edit().putString(DEVICE_ID_KEY, stableId).apply()
            stableId
        }
    }

    private companion object {
        const val DEVICE_ID_PREFERENCES = "device_identity"
        const val DEVICE_ID_KEY = "adulthub_device_id"
        const val MAX_CACHED_APIS = 8

        /** Endpoints that must never be replayed through the authenticator. */
        val AUTH_ENDPOINTS = listOf("/auth/login", "/auth/refresh", "/auth/revoke")
    }

    private val sessionRejectionStream = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Emits access tokens rejected with HTTP 401 while active. */
    val sessionRejections: Flow<String> = sessionRejectionStream.asSharedFlow()

    @Volatile
    private var sessionRef: ClientSession? = null

    /** Increments with every sign-in; only touched while holding the session lock. */
    @Volatile
    private var sessionGeneration = 0L

    val currentSession: ClientSession?
        get() = sessionRef

    fun getSessionSnapshot(): ClientSession? = sessionRef

    val currentAccessToken: String?
        get() = sessionRef?.accessToken

    val currentRefreshToken: String?
        get() = sessionRef?.refreshToken

    val currentUserId: String?
        get() = sessionRef?.userId

    val currentUsername: String?
        get() = sessionRef?.username

    val currentServerUrl: String?
        get() = sessionRef?.serverUrl

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    private val tokenRefreshLock = Any()

    private val refreshHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor(CleartextOriginInterceptor(settingsDataStore))
        .build()

    private val authenticator: Authenticator = Authenticator { _: Route?, response: Response ->
        retryRequestAfterUnauthorized(response)
    }

    /**
     * Decides whether a request that was answered with 401 may be replayed.
     *
     * The replay stays inside the session that sent the request. A 401 can
     * arrive after a refresh of that session (the replay then carries the fresh
     * token) or after another account signed in (the request is dropped instead
     * of being replayed with the token of the new account, which would let a
     * write of the previous user land in the new one).
     */
    internal fun retryRequestAfterUnauthorized(response: Response): Request? {
        if (!mayReplay(response)) return null
        return synchronized(tokenRefreshLock) { replayInsideActiveSession(response) }
    }

    /** True while this client may send the request a second time at all. */
    private fun mayReplay(response: Response): Boolean {
        val requestPath = response.request.url.encodedPath
        val activeOrigin = sessionRef?.serverUrl ?: return false
        return responseCount(response) < 2 &&
            AUTH_ENDPOINTS.none { requestPath.endsWith(it) } &&
            activeOrigin.isNotBlank() &&
            ImageTokenOriginPolicy.allows(response.request.url.toString(), listOf(activeOrigin))
    }

    /** Replays the request only when it belongs to the sign-in that is active now. */
    private fun replayInsideActiveSession(response: Response): Request? {
        val latest = sessionRef ?: return null
        val sentTag = response.request.tag(RequestSessionTag::class.java)
        val sentToken = sentTag?.accessToken ?: headerToken(response.request)
        return if (belongsToLatestSignIn(sentTag, sentToken, latest)) {
            responseWithFreshSession(response.request, latest, sentTag, sentToken)
        } else {
            null
        }
    }

    /**
     * A tagged request belongs to the session whose tag it carries. A request
     * without a tag can only be replayed with the token it was sent with, because
     * nothing else proves which sign-in built it.
     */
    private fun belongsToLatestSignIn(
        sentTag: RequestSessionTag?,
        sentToken: String?,
        latest: ClientSession
    ): Boolean = sentTag?.let { it.identity.generation == latest.generation }
        ?: (sentToken == null || sentToken == latest.accessToken)

    private fun responseWithFreshSession(
        request: Request,
        latest: ClientSession,
        sentTag: RequestSessionTag?,
        sentToken: String?
    ): Request? = if (sentTag != null && sentToken != null && latest.accessToken != sentToken) {
        // The token was refreshed while this request was in flight; the same
        // session retries with the fresh token.
        request.newBuilder()
            .header("Authorization", "Bearer ${latest.accessToken}")
            .build()
    } else {
        refreshAndReplay(request, latest, sentToken)
    }

    private fun refreshAndReplay(request: Request, latest: ClientSession, sentToken: String?): Request? {
        val refreshToken = latest.refreshToken
        if (refreshToken.isNullOrBlank()) {
            sentToken?.let { sessionRejectionStream.tryEmit(it) }
            return null
        }
        return executeRefresh(request, latest, refreshToken, sentToken)
    }

    private fun executeRefresh(
        request: Request,
        latest: ClientSession,
        refreshToken: String,
        sentToken: String?
    ): Request? {
        val refreshRequest = Request.Builder()
            .url(latest.serverUrl.trimEnd('/') + "/api/v1/auth/refresh")
            .post(
                json.encodeToString(AuthRefreshRequestDto.serializer(), AuthRefreshRequestDto(refreshToken))
                    .toRequestBody("application/json".toMediaType())
            )
            .build()
        val refreshResponse = try {
            refreshHttpClient.newCall(refreshRequest).execute()
        } catch (e: Exception) {
            // Transient network/IO error: retain session, do NOT emit rejection
            Log.w(TAG, "Token refresh request failed (${e.javaClass.simpleName}: ${e.message})")
            return null
        }
        return refreshResponse.use { resp -> replayWithRefreshedTokens(request, latest, resp, sentToken) }
    }

    private fun replayWithRefreshedTokens(
        request: Request,
        latest: ClientSession,
        response: Response,
        sentToken: String?
    ): Request? = if (response.isSuccessful) {
        applyRefreshedTokens(latest, response)?.let { accessToken ->
            request.newBuilder()
                .header("Authorization", "Bearer $accessToken")
                .build()
        }
    } else {
        rejectSessionIfRevoked(response.code, sentToken)
        null
    }

    /** Stores the refreshed tokens and returns the access token the replay has to use. */
    private fun applyRefreshedTokens(latest: ClientSession, response: Response): String? {
        // A 2xx body that is not valid JSON (a captive portal answering the refresh
        // URL, a truncated response) must degrade like a transient failure and
        // retain the session, not fail the in-flight request with an exception.
        val refreshed = runCatching {
            json.decodeFromString(AuthRefreshResponseDto.serializer(), response.body.string())
        }.getOrNull() ?: return null
        val oldToken = latest.accessToken
        if (updateTokensIfMatches(oldToken, refreshed.accessToken, refreshed.refreshToken)) {
            authDataStore?.let { store ->
                // The write is token-match guarded, so it can leave the OkHttp
                // thread: a logout or a newer login wins the race instead of every
                // waiting request stalling behind tokenRefreshLock on disk I/O.
                persistenceScope.launch {
                    store.updateTokensIfOldTokenMatches(oldToken, refreshed.accessToken, refreshed.refreshToken)
                }
            }
        }
        return refreshed.accessToken
    }

    /**
     * Reports a session the server refused, so the listener can sign it out.
     *
     * A transient 5xx keeps the session: the token was not rejected, the server
     * could not answer.
     */
    private fun rejectSessionIfRevoked(code: Int, sentToken: String?) {
        val revoked = code == 400 || code == 401 || code == 403
        if (revoked && sentToken != null) sessionRejectionStream.tryEmit(sentToken)
    }

    /** The access token of a request, without the scheme. */
    private fun headerToken(request: Request): String? = request.header("Authorization")?.removePrefix("Bearer ")?.trim()

    private fun responseCount(response: Response): Int {
        var result = 1
        var prior = response.priorResponse
        while (prior != null) {
            result++
            prior = prior.priorResponse
        }
        return result
    }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .authenticator(authenticator)
        .addNetworkInterceptor(CleartextOriginInterceptor(settingsDataStore))
        .addInterceptor { chain ->
            val request = chain.request()
            val session = sessionRef
            val token = session?.accessToken
            val activeOrigin = session?.serverUrl
            val requestUrl = request.url.toString()
            val mayCarryToken = !token.isNullOrBlank() &&
                !activeOrigin.isNullOrBlank() &&
                ImageTokenOriginPolicy.allows(requestUrl, listOf(activeOrigin))

            val reqBuilder = request.newBuilder()
            if (session != null) {
                // Remember the session that builds this request, so a 401 that arrives
                // after another sign-in is not replayed with the new account's token.
                reqBuilder.tag(
                    RequestSessionTag::class.java,
                    RequestSessionTag(session.identity, session.accessToken)
                )
            }
            if (mayCarryToken && request.header("Authorization") == null) {
                reqBuilder.header("Authorization", "Bearer $token")
            }
            val response = chain.proceed(reqBuilder.build())
            if (response.code == 401) {
                val sentAuth = request.header("Authorization")
                val activeToken = sessionRef?.accessToken
                val isAuthEndpoint = request.url.encodedPath.contains("/auth/")
                if (isAuthEndpoint && sentAuth != null && activeToken != null && sentAuth.contains(activeToken)) {
                    sessionRejectionStream.tryEmit(activeToken)
                }
            }
            response
        }
        .addInterceptor(ApiJsonDiagnosticInterceptor())
        .build()

    private val apiCache = LinkedHashMap<String, AdultHubApi>(MAX_CACHED_APIS, 0.75f, true)

    fun createApi(baseUrl: String, accessToken: String? = null): AdultHubApi {
        val normalizedUrl = baseUrl.trim().trimEnd('/') + "/"
        val cacheKey = if (accessToken != null) "$normalizedUrl#$accessToken" else normalizedUrl
        synchronized(apiCache) {
            apiCache[cacheKey]?.let { return it }
        }

        val clientToUse = if (accessToken != null) {
            httpClient.newBuilder()
                .addInterceptor { chain ->
                    val original = chain.request()
                    val reqUrl = original.url.toString()
                    val req = if (original.header("Authorization") == null &&
                        ImageTokenOriginPolicy.allows(reqUrl, listOf(normalizedUrl))
                    ) {
                        // A client built for an explicit token belongs to the session that
                        // token came from, not to whatever session is active at retry time.
                        val activeSession = sessionRef?.takeIf { it.accessToken == accessToken }
                        original.newBuilder()
                            .header("Authorization", "Bearer $accessToken")
                            .apply {
                                if (activeSession != null) {
                                    tag(
                                        RequestSessionTag::class.java,
                                        RequestSessionTag(activeSession.identity, accessToken)
                                    )
                                }
                            }
                            .build()
                    } else {
                        original
                    }
                    chain.proceed(req)
                }
                .build()
        } else {
            httpClient
        }

        val api = Retrofit.Builder()
            .baseUrl(normalizedUrl)
            .client(clientToUse)
            .addConverterFactory(
                JsonDiagnosticConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            )
            .build()
            .create(AdultHubApi::class.java)

        synchronized(apiCache) {
            apiCache[cacheKey] = api
            while (apiCache.size > MAX_CACHED_APIS) {
                val oldest = apiCache.keys.firstOrNull() ?: break
                apiCache.remove(oldest)
            }
        }
        return api
    }

    @Synchronized
    fun updateSession(
        serverUrl: String,
        accessToken: String,
        userId: String,
        username: String = "",
        refreshToken: String? = null
    ) {
        val cleanUrl = serverUrl.trim().trimEnd('/')
        sessionGeneration += 1
        sessionRef = ClientSession(
            serverUrl = cleanUrl,
            accessToken = accessToken,
            userId = userId,
            username = username,
            refreshToken = refreshToken,
            generation = sessionGeneration
        )
    }

    /**
     * The sign-in that is active now.
     *
     * A token refresh keeps the identity, so work bound to it (a queued playback
     * report, an in-flight request) stays valid; a new sign-in replaces it, so
     * that work is dropped instead of landing in the next account.
     */
    fun currentSessionIdentity(): SessionIdentity? = sessionRef?.identity

    internal val playbackReceiverOwner = MutableStateFlow<SessionIdentity?>(null)
    internal var incomingPlayback: PlaybackHandoffDto? = null
    internal var pendingPlaybackResult: Pair<PlaybackHandoffDto, Boolean>? = null

    internal suspend fun completePlaybackHandoff(command: PlaybackHandoffDto, started: Boolean) {
        if (incomingPlayback != command || playbackReceiverOwner.value != currentSessionIdentity()) return
        val result = pendingPlaybackResult ?: (command to started).also { pendingPlaybackResult = it }
        try {
            val api = getApiOrNull() ?: return
            api.acknowledgePlayback(result.first.id, PlaybackHandoffStatusDto(if (result.second) "started" else "failed"))
        } catch (error: retrofit2.HttpException) {
            if (error.code() != 409) throw error
        }
        if (incomingPlayback == result.first) incomingPlayback = null
        if (pendingPlaybackResult == result) pendingPlaybackResult = null
    }

    @Synchronized
    fun updateTokensIfMatches(
        expectedAccessToken: String,
        newAccessToken: String,
        newRefreshToken: String
    ): Boolean {
        val current = sessionRef ?: return false
        if (current.accessToken != expectedAccessToken) return false
        sessionRef = current.copy(
            accessToken = newAccessToken,
            refreshToken = newRefreshToken
        )
        return true
    }

    @Synchronized
    fun clearSession() {
        clearSessionState()
    }

    @Synchronized
    fun clearSessionIfTokenMatches(accessToken: String): Boolean {
        if (sessionRef?.accessToken != accessToken) return false
        clearSessionState()
        return true
    }

    private fun clearSessionState() {
        sessionRef = null
        synchronized(apiCache) {
            apiCache.clear()
        }
    }

    fun getApi(): AdultHubApi {
        val url = currentServerUrl ?: throw IllegalStateException("Adult Hub client is not authenticated")
        return createApi(url)
    }

    fun getApiOrNull(): AdultHubApi? {
        val url = currentServerUrl ?: return null
        return createApi(url)
    }

    fun getItemImageUrl(item: TvItem, maxWidth: Int = 480): String {
        val base = currentServerUrl?.trimEnd('/') ?: ""
        if (!item.posterUrl.isNullOrBlank()) {
            val poster = item.posterUrl.trim()
            val url = if (poster.startsWith("http://", ignoreCase = true) || poster.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
                poster
            } else {
                "$base/${poster.trimStart('/')}"
            }
            return artworkUrlWithWidth(url, maxWidth)
        }
        if (!item.backdropUrl.isNullOrBlank()) {
            val backdrop = item.backdropUrl.trim()
            val url = if (backdrop.startsWith("http://", ignoreCase = true) || backdrop.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
                backdrop
            } else {
                "$base/${backdrop.trimStart('/')}"
            }
            return artworkUrlWithWidth(url, maxWidth)
        }
        return if (base.isNotEmpty()) {
            artworkUrlWithWidth("$base/api/v1/artwork/video/${item.id}/poster", maxWidth)
        } else {
            ""
        }
    }

    fun getPersonImageUrl(personId: String, maxWidth: Int = 300, photoUrl: String? = null): String {
        val base = currentServerUrl?.trimEnd('/') ?: ""
        if (!photoUrl.isNullOrBlank()) {
            val photo = photoUrl.trim()
            val url = if (photo.startsWith("http://", ignoreCase = true) || photo.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
                photo
            } else {
                "$base/${photo.trimStart('/')}"
            }
            return artworkUrlWithWidth(url, maxWidth)
        }
        return if (base.isNotEmpty()) {
            artworkUrlWithWidth("$base/api/v1/artwork/performer/$personId/photo", maxWidth)
        } else {
            ""
        }
    }
}
