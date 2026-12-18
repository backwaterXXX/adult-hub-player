package com.adulthub.tv.player

import android.content.Context
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.AuthDataStore
import com.adulthub.tv.data.local.PhashJobStore
import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.StoredPhashJob
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.resolver.PhashApiMode
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import com.adulthub.tv.data.resolver.PhashGenerationDto
import com.adulthub.tv.data.resolver.PhashGenerationRequest
import com.adulthub.tv.data.resolver.ResolverApiClient
import com.adulthub.tv.data.resolver.isUnambiguousMissingRoute
import com.adulthub.tv.diagnostics.AppLog as Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import retrofit2.HttpException

private const val PHASH_TAG = "PlaybackPhash"

class PhashCoordinator(
    private val authDataStore: AuthDataStore,
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore,
    private val apiClient: ResolverApiClient,
    private val jobStore: PhashJobStore,
    private val applicationScope: kotlinx.coroutines.CoroutineScope,
    private val accountScope: AccountScope? = null,
    private val budget: PhashBudget = PhashBudget(),
    private val context: Context,
    private val endpointResolver: PhashEndpointResolver = PhashEndpointResolver(apiClient, settingsDataStore),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _jobStatuses = MutableStateFlow<Map<String, PhashUiStatus>>(emptyMap())
    val jobStatuses: StateFlow<Map<String, PhashUiStatus>> = _jobStatuses.asStateFlow()
    private val timeoutMessage: String
        get() = context.getString(R.string.phash_timeout)

    init {
        // Restore the visible status only. Polling is an explicit observation of
        // the player screen, so a process start does not run a background loop.
        applicationScope.launch {
            val owner = accountScope?.currentOwner()
            val now = nowMs()
            jobStore.getAll(owner?.accountKey).forEach { record ->
                when {
                    record.state == "submitting" -> {
                        if (!budget.mayResume(record, now)) {
                            setStatus(record.videoId, observationEndedStatus())
                        } else {
                            setStatus(record.videoId, PhashUiStatus(context.getString(R.string.phash_unavailable_retry)))
                        }
                    }

                    record.state in ACTIVE_STATES -> {
                        if (budget.mayResume(record, now)) {
                            setStatus(record.videoId, statusFor(record))
                        } else {
                            // The budget ran out while the app was away. The task stays on
                            // the server untouched; only local observation ended.
                            setStatus(record.videoId, observationEndedStatus())
                        }
                    }

                    else -> setStatus(record.videoId, statusFor(record))
                }
            }
        }
        accountScope?.let { scope ->
            applicationScope.launch {
                scope.sessionMarker.drop(1).collect {
                    stopObservation()
                    _jobStatuses.value = emptyMap()
                }
            }
        }
    }

    /**
     * Starts (or resumes) the observation of the task for the video currently on
     * screen. Leaving the player cancels the observation; the next visit checks
     * the stored job or a ready thumbnail again.
     */
    fun enqueueGeneration(item: TvItem, observedDurationMs: Long?) {
        val videoId = adultHubVideoId(item) ?: return
        start(videoId, item = item, observedDurationMs = observedDurationMs)
    }

    /** Stops the active observation after leaving the player or changing the account. */
    fun stopObservation(videoId: String? = null) {
        val jobs = synchronized(lock) {
            if (videoId == null) {
                activeJobs.values.toList().also { activeJobs.clear() }
            } else {
                listOfNotNull(activeJobs.remove(videoId))
            }
        }
        jobs.forEach { it.cancel() }
    }

    private fun start(
        videoId: String,
        item: TvItem? = null,
        observedDurationMs: Long? = null,
        durationOverrideUs: Long? = null,
        startedAtMs: Long? = null
    ) {
        synchronized(lock) {
            if (activeJobs.containsKey(videoId)) return
        }
        val job = applicationScope.launch(start = CoroutineStart.LAZY) {
            try {
                // The owner is captured when the job starts. A job of an older session
                // must not continue with the token or the Resolver of a newer session.
                val owner = accountScope?.currentOwner()
                process(videoId, item, observedDurationMs, durationOverrideUs, owner, startedAtMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.i(PHASH_TAG, "job handling failed (${error.javaClass.simpleName})")
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_status_unavailable)))
            }
        }
        synchronized(lock) {
            if (activeJobs.containsKey(videoId)) {
                job.cancel()
                return
            }
            activeJobs[videoId] = job
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (activeJobs[videoId] === job) activeJobs.remove(videoId)
                }
            }
            job.start()
        }
    }

    private suspend fun process(
        videoId: String,
        item: TvItem?,
        observedDurationMs: Long?,
        durationOverrideUs: Long?,
        owner: SessionOwner?,
        startedAtMs: Long?
    ) {
        val accountKey = owner?.accountKey
        val stored = jobStore.get(videoId, accountKey)
        val resolverUrl = settingsDataStore.getResolverBaseUrl()
        val startedAt = startedAtMs ?: stored?.startedAt ?: nowMs()
        val token = clientManager.currentAccessToken?.takeIf { it.isNotBlank() }

        if (stored != null) {
            if (!isOwnerCurrent(owner)) return
            if (stored.state == "submitting") {
                // The POST may have reached the server, but its result is unknown.
                // Never send it again; a ready thumbnail is the only safe proof.
                if (token != null && resolverUrl.isNotBlank() &&
                    checkThumbnailReady(videoId, stored, owner, resolverUrl, token)
                ) {
                    return
                }
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_unavailable_retry)))
                return
            }
            if (stored.state in TERMINAL_STATES) {
                setStatus(videoId, statusFor(stored))
                return
            }
            if (stored.jobId.isNullOrBlank()) {
                setStatus(videoId, statusFor(stored))
                return
            }
            if (token == null) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_sign_in_to_check)))
                return
            }
            if (resolverUrl.isBlank()) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_set_resolver_url)))
                return
            }
            val mode = stored.apiMode?.let { PhashApiMode.fromId(it) } ?: PhashApiMode.LEGACY
            if (!budget.mayResume(stored, nowMs())) {
                if (checkThumbnailReady(videoId, stored, owner, resolverUrl, token, mode)) return
                setStatus(videoId, observationEndedStatus())
                return
            }
            poll(
                videoId = videoId,
                jobId = stored.jobId,
                owner = owner,
                resolverUrl = resolverUrl,
                token = token,
                startedAtMs = stored.startedAt,
                durationUs = stored.durationUs,
                mode = mode,
                initialPolls = stored.polls
            )
            return
        }

        if (!settingsDataStore.phashOnPlayback.first()) return
        val durationUs = durationOverrideUs ?: item?.let { resolvePhashDurationUs(it.runtimeTicks, observedDurationMs) }
        if (durationUs == null || durationUs <= 0L) {
            Log.i(PHASH_TAG, "skipped: duration unavailable")
            return
        }
        if (authDataStore.getAuthState() !is AuthState.Authenticated) {
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_sign_in_to_queue)))
            return
        }
        if (token == null) {
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_sign_in_to_queue)))
            return
        }
        if (resolverUrl.isBlank()) {
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_set_resolver_url)))
            return
        }
        if (!isOwnerCurrent(owner)) return

        setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_sending)))
        val submitting = StoredPhashJob(
            videoId = videoId,
            state = "submitting",
            durationUs = durationUs,
            startedAt = startedAt,
            polls = 0
        )
        jobStore.save(submitting, accountKey)

        val resolvedMode = endpointResolver.resolveMode(resolverUrl)
        val mode = resolvedMode ?: PhashApiMode.V1
        val allowLegacyFallback = resolvedMode == null && mode == PhashApiMode.V1
        jobStore.save(submitting.copy(apiMode = mode.id), accountKey)
        submitOnce(
            videoId = videoId,
            owner = owner,
            accountKey = accountKey,
            resolverUrl = resolverUrl,
            token = token,
            durationUs = durationUs,
            startedAt = startedAt,
            mode = mode,
            allowLegacyFallback = allowLegacyFallback
        )
    }

    private suspend fun submitOnce(
        videoId: String,
        owner: SessionOwner?,
        accountKey: String?,
        resolverUrl: String,
        token: String,
        durationUs: Long,
        startedAt: Long,
        mode: PhashApiMode,
        allowLegacyFallback: Boolean
    ) {
        val authorization = bearerHeader(token)
        val request = PhashGenerationRequest(videoId = videoId, durationUs = durationUs)
        try {
            val base = normalizedBaseUrl(resolverUrl)
            val api = apiClient.create(base)
            val response = withTimeout(ENQUEUE_TIMEOUT_MS) {
                if (mode == PhashApiMode.V1) {
                    api.generatePhashV1(authorization, request)
                } else {
                    api.generatePhash(authorization, request)
                }
            }
            if (!isOwnerCurrent(owner)) return
            handleEnqueueResponse(
                response = response,
                videoId = videoId,
                owner = owner,
                accountKey = accountKey,
                resolverUrl = resolverUrl,
                token = token,
                durationUs = durationUs,
                startedAt = startedAt,
                mode = mode
            )
        } catch (_: TimeoutCancellationException) {
            if (!isOwnerCurrent(owner)) return
            Log.i(PHASH_TAG, "enqueue request timed out; not repeating POST")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_unavailable_retry)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            if (!isOwnerCurrent(owner)) return
            handleEnqueueHttpError(
                error = error,
                videoId = videoId,
                owner = owner,
                accountKey = accountKey,
                resolverUrl = resolverUrl,
                token = token,
                durationUs = durationUs,
                startedAt = startedAt,
                mode = mode,
                allowLegacyFallback = allowLegacyFallback
            )
        } catch (error: Exception) {
            if (!isOwnerCurrent(owner)) return
            Log.i(PHASH_TAG, "enqueue request failed (${error.javaClass.simpleName}); not repeating POST")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_unavailable_retry)))
        }
    }

    private suspend fun handleEnqueueResponse(
        response: PhashGenerationDto,
        videoId: String,
        owner: SessionOwner?,
        accountKey: String?,
        resolverUrl: String,
        token: String,
        durationUs: Long,
        startedAt: Long,
        mode: PhashApiMode
    ) {
        if (!isOwnerCurrent(owner)) return
        if (!response.ok) {
            saveUnavailable(videoId, accountKey, durationUs, startedAt, mode, "rejected")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_rejected_task)))
            return
        }
        val jobId = response.jobId
        if (jobId.isNullOrBlank()) {
            if (response.alreadyComputed || response.state.equals("done", true)) {
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        state = "done",
                        durationUs = durationUs,
                        startedAt = startedAt,
                        polls = 0,
                        apiMode = mode.id
                    ),
                    accountKey
                )
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_complete), terminal = true))
            } else {
                saveUnavailable(videoId, accountKey, durationUs, startedAt, mode, "no_task_id")
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_no_task_id)))
            }
            return
        }
        val state = response.state.orEmpty().lowercase()
        val record = StoredPhashJob(
            videoId = videoId,
            jobId = jobId,
            state = state.ifBlank { "queued" },
            errorCode = response.errorCode,
            durationUs = durationUs,
            startedAt = startedAt,
            polls = 0,
            apiMode = mode.id
        )
        if (response.alreadyComputed || state in SUCCESS_STATES) {
            jobStore.save(record.copy(state = "done", errorCode = null), accountKey)
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_complete), terminal = true))
            return
        }
        jobStore.save(record, accountKey)
        setStatus(videoId, statusFor(record))
        if (state in ACTIVE_STATES || state.isBlank()) {
            poll(
                videoId = videoId,
                jobId = jobId,
                owner = owner,
                resolverUrl = resolverUrl,
                token = token,
                startedAtMs = startedAt,
                durationUs = durationUs,
                mode = mode,
                initialPolls = 0
            )
        }
    }

    private suspend fun handleEnqueueHttpError(
        error: HttpException,
        videoId: String,
        owner: SessionOwner?,
        accountKey: String?,
        resolverUrl: String,
        token: String,
        durationUs: Long,
        startedAt: Long,
        mode: PhashApiMode,
        allowLegacyFallback: Boolean
    ) {
        val code = error.code()
        Log.i(PHASH_TAG, "enqueue request failed (HTTP $code)")
        if (code == 404 || code == 405) {
            if (mode == PhashApiMode.V1 && allowLegacyFallback && isUnambiguousMissingRoute(error)) {
                runCatching { normalizedBaseUrl(resolverUrl) }.getOrNull()?.let {
                    endpointResolver.markMode(it, PhashApiMode.LEGACY)
                }
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        state = "submitting",
                        durationUs = durationUs,
                        startedAt = startedAt,
                        polls = 0,
                        apiMode = PhashApiMode.LEGACY.id
                    ),
                    accountKey
                )
                submitOnce(
                    videoId = videoId,
                    owner = owner,
                    accountKey = accountKey,
                    resolverUrl = resolverUrl,
                    token = token,
                    durationUs = durationUs,
                    startedAt = startedAt,
                    mode = PhashApiMode.LEGACY,
                    allowLegacyFallback = false
                )
                return
            }
        }
        when {
            code == 401 || code == 403 -> {
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        state = "submitting",
                        errorCode = "unauthorized",
                        durationUs = durationUs,
                        startedAt = startedAt,
                        polls = 0,
                        apiMode = mode.id
                    ),
                    accountKey
                )
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_jellyfin_rejected)))
            }

            code == 409 -> {
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        state = "failed",
                        errorCode = "terminal_job",
                        durationUs = durationUs,
                        startedAt = startedAt,
                        polls = 0,
                        apiMode = mode.id
                    ),
                    accountKey
                )
                setStatus(
                    videoId,
                    PhashUiStatus(context.getString(R.string.phash_earlier_task_failed), terminal = true)
                )
            }

            code == 429 || code >= 500 || code == 425 -> {
                // The outcome is uncertain; keep "submitting" but never POST again.
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        state = "submitting",
                        errorCode = "http_$code",
                        durationUs = durationUs,
                        startedAt = startedAt,
                        polls = 0,
                        apiMode = mode.id
                    ),
                    accountKey
                )
                setStatus(
                    videoId,
                    PhashUiStatus(context.getString(R.string.phash_unavailable_http_retry, code))
                )
            }

            code == 404 || code == 405 -> {
                saveUnavailable(videoId, accountKey, durationUs, startedAt, mode, "http_$code")
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_status_unavailable)))
            }

            else -> {
                saveUnavailable(videoId, accountKey, durationUs, startedAt, mode, "http_$code")
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_rejected_http, code)))
            }
        }
    }

    private suspend fun saveUnavailable(
        videoId: String,
        accountKey: String?,
        durationUs: Long,
        startedAt: Long,
        mode: PhashApiMode,
        errorCode: String
    ) {
        jobStore.save(
            StoredPhashJob(
                videoId = videoId,
                state = "unavailable",
                errorCode = errorCode,
                durationUs = durationUs,
                startedAt = startedAt,
                polls = 0,
                apiMode = mode.id
            ),
            accountKey
        )
    }

    private suspend fun poll(
        videoId: String,
        jobId: String,
        owner: SessionOwner?,
        resolverUrl: String,
        token: String,
        startedAtMs: Long,
        durationUs: Long?,
        mode: PhashApiMode,
        initialPolls: Int
    ) {
        var polls = initialPolls
        var backoffMs = STATUS_POLL_INTERVAL_MS
        val accountKey = owner?.accountKey
        while (true) {
            val now = nowMs()
            if (budget.isExhausted(startedAtMs, now, polls)) {
                endObservation(videoId, jobId, owner, accountKey, startedAtMs, durationUs, mode, polls)
                return
            }
            if (!isOwnerCurrent(owner)) return
            if (settingsDataStore.getResolverBaseUrl() != resolverUrl) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_resolver_changed)))
                return
            }
            val remaining = (startedAtMs + budget.totalLifetimeMs - now).coerceAtLeast(1L)
            val waitMs = backoffMs.coerceAtMost(remaining)
            delay(waitMs)
            if (!isOwnerCurrent(owner)) return
            val afterWait = nowMs()
            if (budget.isExhausted(startedAtMs, afterWait, polls)) {
                endObservation(videoId, jobId, owner, accountKey, startedAtMs, durationUs, mode, polls)
                return
            }
            if (settingsDataStore.getResolverBaseUrl() != resolverUrl) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_resolver_changed)))
                return
            }
            val before = jobStore.get(videoId, accountKey)
            if (before != null && before.jobId != null && before.jobId != jobId) return
            val nextPolls = polls + 1
            if (before != null) {
                jobStore.save(
                    before.copy(polls = nextPolls, apiMode = mode.id),
                    accountKey
                )
            } else {
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        jobId = jobId,
                        state = "processing",
                        durationUs = durationUs,
                        startedAt = startedAtMs,
                        polls = nextPolls,
                        apiMode = mode.id
                    ),
                    accountKey
                )
            }
            polls = nextPolls
            val nextDelay = pollOnce(
                videoId = videoId,
                jobId = jobId,
                owner = owner,
                accountKey = accountKey,
                resolverUrl = resolverUrl,
                token = token,
                startedAtMs = startedAtMs,
                durationUs = durationUs,
                mode = mode,
                currentPolls = polls,
                previousState = before?.state,
                previousError = before?.errorCode,
                currentBackoffMs = backoffMs
            ) ?: return
            backoffMs = nextDelay
        }
    }

    private suspend fun pollOnce(
        videoId: String,
        jobId: String,
        owner: SessionOwner?,
        accountKey: String?,
        resolverUrl: String,
        token: String,
        startedAtMs: Long,
        durationUs: Long?,
        mode: PhashApiMode,
        currentPolls: Int,
        previousState: String?,
        previousError: String?,
        currentBackoffMs: Long
    ): Long? {
        return try {
            val api = apiClient.create(normalizedBaseUrl(resolverUrl))
            val authorization = bearerHeader(token)
            val response = withTimeout(STATUS_TIMEOUT_MS) {
                if (mode == PhashApiMode.V1) {
                    api.getPhashJobV1(authorization, jobId)
                } else {
                    api.getPhashJob(authorization, jobId)
                }
            }
            if (!isOwnerCurrent(owner)) return null
            val job = response.job
            if (!response.ok || job == null || job.id != jobId || job.videoId != videoId) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_invalid_status)))
                return null
            }
            val profile = job.decoderProfile
            if (profile != null && profile !in SUPPORTED_DECODER_PROFILES) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_unsupported_decoder)))
                return null
            }
            val state = job.state.lowercase()
            val deferred = job.deferred || response.deferred
            val retryAfterSeconds = job.retryAfterSeconds ?: response.retryAfterSeconds
            val storedState = if (state in SUCCESS_STATES) "done" else state
            val record = StoredPhashJob(
                videoId = videoId,
                jobId = jobId,
                state = storedState,
                errorCode = job.errorCode,
                durationUs = durationUs,
                startedAt = startedAtMs,
                polls = currentPolls,
                apiMode = mode.id
            )
            val terminal = state in SUCCESS_STATES ||
                state == "failed" ||
                state == "cancelled" ||
                state !in ACTIVE_STATES
            if (terminal || storedState != previousState || job.errorCode != previousError) {
                jobStore.save(record, accountKey)
            }
            when {
                state in SUCCESS_STATES -> {
                    setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_complete), terminal = true))
                    null
                }

                state == "failed" || state == "cancelled" -> {
                    setStatus(videoId, statusFor(record))
                    null
                }

                state in ACTIVE_STATES -> {
                    setStatus(videoId, statusFor(record))
                    if (deferred && retryAfterSeconds != null && retryAfterSeconds > 0) {
                        (retryAfterSeconds.toLong() * 1_000L).coerceAtMost(budget.totalLifetimeMs)
                    } else {
                        STATUS_POLL_INTERVAL_MS
                    }
                }

                else -> {
                    setStatus(
                        videoId,
                        PhashUiStatus(
                            context.getString(R.string.phash_unsupported_state, state),
                            terminal = true
                        )
                    )
                    null
                }
            }
        } catch (_: TimeoutCancellationException) {
            if (!isOwnerCurrent(owner)) return null
            Log.i(PHASH_TAG, "status request timed out; retrying later")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_status_retrying)))
            (currentBackoffMs * 2).coerceAtMost(MAX_STATUS_BACKOFF_MS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            if (!isOwnerCurrent(owner)) return null
            val code = error.code()
            if (code == 401 || code == 403) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_jellyfin_rejected_again)))
                return null
            }
            if (code == 404) {
                jobStore.save(
                    StoredPhashJob(
                        videoId = videoId,
                        jobId = jobId,
                        state = "unavailable",
                        errorCode = "task_gone",
                        durationUs = durationUs,
                        startedAt = startedAtMs,
                        polls = currentPolls,
                        apiMode = mode.id
                    ),
                    accountKey
                )
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_task_gone), terminal = true))
                return null
            }
            if (!isRetryable(code) && code != 425) {
                setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_check_failed_http, code)))
                return null
            }
            Log.i(PHASH_TAG, "status request failed (HTTP $code); retrying later")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_status_retrying)))
            (currentBackoffMs * 2).coerceAtMost(MAX_STATUS_BACKOFF_MS)
        } catch (error: Exception) {
            if (!isOwnerCurrent(owner)) return null
            Log.i(PHASH_TAG, "status request failed (${error.javaClass.simpleName}); retrying later")
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_status_retrying)))
            (currentBackoffMs * 2).coerceAtMost(MAX_STATUS_BACKOFF_MS)
        }
    }

    private suspend fun checkThumbnailReady(
        videoId: String,
        record: StoredPhashJob,
        owner: SessionOwner?,
        resolverUrl: String,
        token: String,
        modeOverride: PhashApiMode? = null
    ): Boolean {
        val mode = modeOverride ?: record.apiMode?.let { PhashApiMode.fromId(it) } ?: PhashApiMode.LEGACY
        return try {
            val api = apiClient.create(normalizedBaseUrl(resolverUrl))
            val authorization = bearerHeader(token)
            val response = withTimeout(THUMBNAIL_TIMEOUT_MS) {
                if (mode == PhashApiMode.V1) {
                    api.getPhashThumbnailV1(authorization, videoId)
                } else {
                    api.getPhashThumbnail(authorization, videoId)
                }
            }
            response.body()?.close()
            if (!isOwnerCurrent(owner)) return false
            if (!response.isSuccessful) return false
            jobStore.save(record.copy(state = "done", errorCode = null, apiMode = mode.id), owner?.accountKey)
            setStatus(videoId, PhashUiStatus(context.getString(R.string.phash_complete), terminal = true))
            true
        } catch (_: TimeoutCancellationException) {
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Ends local observation at the budget boundary without touching the task on
     * the server: no failed state, no deletion and no repeated POST.
     */
    private suspend fun endObservation(
        videoId: String,
        jobId: String?,
        owner: SessionOwner?,
        accountKey: String?,
        startedAtMs: Long,
        durationUs: Long?,
        mode: PhashApiMode,
        polls: Int
    ) {
        if (isOwnerCurrent(owner)) {
            val existing = jobStore.get(videoId, accountKey)
            if (existing != null && existing.jobId == jobId) {
                jobStore.save(existing.copy(polls = maxOf(existing.polls, polls), apiMode = mode.id), accountKey)
            }
            setStatus(videoId, observationEndedStatus())
        }
        Log.i(PHASH_TAG, "the task exhausted its local observation budget")
    }

    private suspend fun normalizedBaseUrl(resolverUrl: String): String =
        settingsDataStore.requireAllowedServiceUrl(resolverUrl).normalized.trimEnd('/')

    private suspend fun isOwnerCurrent(owner: SessionOwner?): Boolean {
        if (owner == null) return true
        return accountScope?.isCurrent(owner) ?: true
    }

    private fun observationEndedStatus(): PhashUiStatus =
        PhashUiStatus(context.getString(R.string.phash_observation_ended))

    private fun setStatus(videoId: String, status: PhashUiStatus) {
        _jobStatuses.update { current ->
            val updated = current + (videoId to status)
            if (updated.size <= 200) updated else updated.entries.toList().takeLast(200).associate { it.key to it.value }
        }
    }

    private fun statusFor(record: StoredPhashJob): PhashUiStatus = phashStatusFor(
        record = record,
        context = context,
        timeoutMessage = timeoutMessage,
        timeoutErrorCode = TIMEOUT_ERROR_CODE,
        successStates = SUCCESS_STATES
    )

    private fun isRetryable(code: Int): Boolean = code == 429 || code >= 500

    private fun bearerHeader(token: String): String = if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token"

    companion object {
        private const val STATUS_POLL_INTERVAL_MS = 5_000L
        private const val MAX_STATUS_BACKOFF_MS = 60_000L
        private const val ENQUEUE_TIMEOUT_MS = 15_000L
        private const val STATUS_TIMEOUT_MS = 15_000L
        private const val THUMBNAIL_TIMEOUT_MS = 5_000L
        private const val TIMEOUT_ERROR_CODE = "timeout"
        private val ACTIVE_STATES = setOf("queued", "processing")
        private val SUCCESS_STATES = setOf("done", "completed", "succeeded")
        private val TERMINAL_STATES = SUCCESS_STATES + setOf("failed", "cancelled", "unavailable")
        private val SUPPORTED_DECODER_PROFILES = setOf("resolver-ffmpeg-stash-v2", "resolver-ffmpeg-v1")
    }
}
