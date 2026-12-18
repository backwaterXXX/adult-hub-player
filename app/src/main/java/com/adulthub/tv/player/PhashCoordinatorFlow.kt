package com.adulthub.tv.player

import com.adulthub.tv.R
import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.StoredPhashJob
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.resolver.PhashApiMode
import com.adulthub.tv.data.resolver.PhashGenerationDto
import com.adulthub.tv.data.resolver.PhashGenerationRequest
import com.adulthub.tv.data.resolver.isUnambiguousMissingRoute
import com.adulthub.tv.diagnostics.AppLog as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import retrofit2.HttpException

internal const val PHASH_TAG = "PlaybackPhash"

internal suspend fun processPhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    item: TvItem?,
    observedDurationMs: Long?,
    durationOverrideUs: Long?,
    owner: SessionOwner?,
    startedAtMs: Long?
) {
    val accountKey = owner?.accountKey
    val stored = coordinator.jobStore.get(videoId, accountKey)
    val resolverUrl = coordinator.settingsDataStore.getResolverBaseUrl()
    val startedAt = startedAtMs ?: stored?.startedAt ?: coordinator.nowMs()
    val token = coordinator.clientManager.currentAccessToken?.takeIf { it.isNotBlank() }

    if (stored != null) {
        handleStoredPhashJob(coordinator, videoId, stored, owner, resolverUrl, token)
    } else {
        startNewPhashJob(
            coordinator,
            videoId,
            item,
            observedDurationMs,
            durationOverrideUs,
            owner,
            accountKey,
            resolverUrl,
            token,
            startedAt
        )
    }
}

private suspend fun handleStoredPhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    stored: StoredPhashJob,
    owner: SessionOwner?,
    resolverUrl: String,
    token: String?
) {
    when {
        !coordinator.isOwnerCurrent(owner) -> Unit
        stored.state == "submitting" -> resumeSubmittingJob(coordinator, videoId, stored, owner, resolverUrl, token)
        stored.state in PhashCoordinator.TERMINAL_STATES -> coordinator.setStatus(videoId, coordinator.statusFor(stored))
        stored.jobId.isNullOrBlank() -> coordinator.setStatus(videoId, coordinator.statusFor(stored))
        token == null -> coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_sign_in_to_check)))
        resolverUrl.isBlank() -> coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_set_resolver_url)))
        else -> resumeStoredPoll(coordinator, videoId, stored, owner, resolverUrl, token.orEmpty())
    }
}

private suspend fun resumeSubmittingJob(
    coordinator: PhashCoordinator,
    videoId: String,
    stored: StoredPhashJob,
    owner: SessionOwner?,
    resolverUrl: String,
    token: String?
) {
    val ready = token != null && resolverUrl.isNotBlank() &&
        verifyThumbnailReady(coordinator, videoId, stored, owner, resolverUrl, token)
    if (!ready) {
        coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_unavailable_retry)))
    }
}

private suspend fun resumeStoredPoll(
    coordinator: PhashCoordinator,
    videoId: String,
    stored: StoredPhashJob,
    owner: SessionOwner?,
    resolverUrl: String,
    token: String
) {
    val mode = stored.apiMode?.let { PhashApiMode.fromId(it) } ?: PhashApiMode.LEGACY
    if (!coordinator.budget.mayResume(stored, coordinator.nowMs())) {
        val ready = verifyThumbnailReady(coordinator, videoId, stored, owner, resolverUrl, token, mode)
        if (!ready) {
            coordinator.setStatus(videoId, coordinator.observationEndedStatus())
        }
    } else {
        pollForJobStatus(
            coordinator = coordinator,
            videoId = videoId,
            jobId = stored.jobId.orEmpty(),
            owner = owner,
            resolverUrl = resolverUrl,
            token = token,
            startedAtMs = stored.startedAt,
            durationUs = stored.durationUs,
            mode = mode,
            initialPolls = stored.polls
        )
    }
}

private suspend fun startNewPhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    item: TvItem?,
    observedDurationMs: Long?,
    durationOverrideUs: Long?,
    owner: SessionOwner?,
    accountKey: String?,
    resolverUrl: String,
    token: String?,
    startedAt: Long
) {
    val enabled = coordinator.settingsDataStore.phashOnPlayback.first()
    val requestedDurationUs = if (enabled) {
        durationOverrideUs ?: item?.let { resolvePhashDurationUs(it.runtimeTicks, observedDurationMs) }
    } else {
        null
    }
    val durationUs = requestedDurationUs ?: 0L
    when {
        !enabled -> Unit

        durationUs <= 0L -> Log.i(PHASH_TAG, "skipped: duration unavailable")

        coordinator.authDataStore.getAuthState() !is AuthState.Authenticated ->
            coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_sign_in_to_queue)))

        token == null -> coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_sign_in_to_queue)))

        resolverUrl.isBlank() -> coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_set_resolver_url)))

        !coordinator.isOwnerCurrent(owner) -> Unit

        else -> enqueueNewPhashJob(
            coordinator,
            videoId,
            durationUs,
            startedAt,
            owner,
            accountKey,
            resolverUrl,
            token.orEmpty()
        )
    }
}

private suspend fun enqueueNewPhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    durationUs: Long,
    startedAt: Long,
    owner: SessionOwner?,
    accountKey: String?,
    resolverUrl: String,
    token: String
) {
    coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_sending)))
    val submitting = StoredPhashJob(
        videoId = videoId,
        state = "submitting",
        durationUs = durationUs,
        startedAt = startedAt,
        polls = 0
    )
    coordinator.jobStore.save(submitting, accountKey)

    val resolvedMode = coordinator.endpointResolver.resolveMode(resolverUrl)
    val mode = resolvedMode ?: PhashApiMode.V1
    val allowLegacyFallback = resolvedMode == null && mode == PhashApiMode.V1
    coordinator.jobStore.save(submitting.copy(apiMode = mode.id), accountKey)
    submitEnqueueOnce(
        coordinator,
        videoId,
        owner,
        accountKey,
        resolverUrl,
        token,
        durationUs,
        startedAt,
        mode,
        allowLegacyFallback
    )
}

private suspend fun submitEnqueueOnce(
    coordinator: PhashCoordinator,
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
    val authorization = coordinator.bearerHeader(token)
    val request = PhashGenerationRequest(videoId = videoId, durationUs = durationUs)
    val outcome = runCatching {
        val base = coordinator.normalizedBaseUrl(resolverUrl)
        val api = coordinator.apiClient.create(base)
        val response = withTimeout(PhashCoordinator.ENQUEUE_TIMEOUT_MS) {
            if (mode == PhashApiMode.V1) {
                api.generatePhashV1(authorization, request)
            } else {
                api.generatePhash(authorization, request)
            }
        }
        if (coordinator.isOwnerCurrent(owner)) {
            handleEnqueueResponse(
                coordinator,
                response,
                videoId,
                owner,
                accountKey,
                resolverUrl,
                token,
                durationUs,
                startedAt,
                mode
            )
        }
    }
    outcome.fold(
        onSuccess = { Unit },
        onFailure = { error ->
            when (error) {
                is TimeoutCancellationException -> {
                    if (coordinator.isOwnerCurrent(owner)) {
                        Log.i(PHASH_TAG, "enqueue request timed out; not repeating POST")
                        coordinator.setStatus(
                            videoId,
                            PhashUiStatus(coordinator.context.getString(R.string.phash_unavailable_retry))
                        )
                    }
                }

                is CancellationException -> throw error

                is HttpException -> {
                    if (coordinator.isOwnerCurrent(owner)) {
                        handleEnqueueHttpError(
                            coordinator,
                            error,
                            videoId,
                            owner,
                            accountKey,
                            resolverUrl,
                            token,
                            durationUs,
                            startedAt,
                            mode,
                            allowLegacyFallback
                        )
                    }
                }

                is Exception -> {
                    if (coordinator.isOwnerCurrent(owner)) {
                        Log.i(PHASH_TAG, "enqueue request failed (${error.javaClass.simpleName}); not repeating POST")
                        coordinator.setStatus(
                            videoId,
                            PhashUiStatus(coordinator.context.getString(R.string.phash_unavailable_retry))
                        )
                    }
                }

                else -> throw error
            }
        }
    )
}

private suspend fun handleEnqueueResponse(
    coordinator: PhashCoordinator,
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
    when {
        !coordinator.isOwnerCurrent(owner) -> Unit

        !response.ok -> {
            saveUnavailablePhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "rejected")
            coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_rejected_task)))
        }

        response.jobId.isNullOrBlank() -> handleEnqueueWithoutJobId(coordinator, response, videoId, accountKey, durationUs, startedAt, mode)

        else -> {
            val jobId = response.jobId.orEmpty()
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
            handleEnqueueJobRecord(
                coordinator,
                record,
                response,
                videoId,
                owner,
                accountKey,
                resolverUrl,
                token,
                durationUs,
                startedAt,
                mode
            )
        }
    }
}

private suspend fun handleEnqueueWithoutJobId(
    coordinator: PhashCoordinator,
    response: PhashGenerationDto,
    videoId: String,
    accountKey: String?,
    durationUs: Long,
    startedAt: Long,
    mode: PhashApiMode
) {
    val complete = response.alreadyComputed || response.state.equals("done", true)
    if (complete) {
        coordinator.jobStore.save(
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
        coordinator.setStatus(
            videoId,
            PhashUiStatus(coordinator.context.getString(R.string.phash_complete), terminal = true)
        )
    } else {
        saveUnavailablePhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "no_task_id")
        coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_no_task_id)))
    }
}

private suspend fun handleEnqueueJobRecord(
    coordinator: PhashCoordinator,
    record: StoredPhashJob,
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
    val complete = response.alreadyComputed || record.state in PhashCoordinator.SUCCESS_STATES
    if (complete) {
        coordinator.jobStore.save(record.copy(state = "done", errorCode = null), accountKey)
        coordinator.setStatus(
            videoId,
            PhashUiStatus(coordinator.context.getString(R.string.phash_complete), terminal = true)
        )
    } else {
        coordinator.jobStore.save(record, accountKey)
        coordinator.setStatus(videoId, coordinator.statusFor(record))
        if (record.state in PhashCoordinator.ACTIVE_STATES) {
            pollForJobStatus(
                coordinator = coordinator,
                videoId = videoId,
                jobId = record.jobId.orEmpty(),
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
}

private suspend fun handleEnqueueHttpError(
    coordinator: PhashCoordinator,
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
            runCatching { coordinator.normalizedBaseUrl(resolverUrl) }.getOrNull()?.let {
                coordinator.endpointResolver.markMode(it, PhashApiMode.LEGACY)
            }
            saveSubmittingPhashJob(
                coordinator = coordinator,
                videoId = videoId,
                accountKey = accountKey,
                durationUs = durationUs,
                startedAt = startedAt,
                mode = PhashApiMode.LEGACY
            )
            submitEnqueueOnce(
                coordinator,
                videoId,
                owner,
                accountKey,
                resolverUrl,
                token,
                durationUs,
                startedAt,
                PhashApiMode.LEGACY,
                false
            )
            return
        }
    }
    when {
        code == 401 || code == 403 -> {
            saveSubmittingPhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "unauthorized")
            coordinator.setStatus(
                videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_jellyfin_rejected))
            )
        }

        code == 409 -> {
            saveSubmittingPhashJob(
                coordinator,
                videoId,
                accountKey,
                durationUs,
                startedAt,
                mode,
                "terminal_job",
                state = "failed"
            )
            coordinator.setStatus(
                videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_earlier_task_failed), terminal = true)
            )
        }

        code == 429 || code >= 500 || code == 425 -> {
            // The outcome is uncertain; keep "submitting" but never POST again.
            saveSubmittingPhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "http_$code")
            coordinator.setStatus(
                videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_unavailable_http_retry, code))
            )
        }

        code == 404 || code == 405 -> {
            saveUnavailablePhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "http_$code")
            coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_status_unavailable)))
        }

        else -> {
            saveUnavailablePhashJob(coordinator, videoId, accountKey, durationUs, startedAt, mode, "http_$code")
            coordinator.setStatus(
                videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_rejected_http, code))
            )
        }
    }
}

private suspend fun saveSubmittingPhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    accountKey: String?,
    durationUs: Long,
    startedAt: Long,
    mode: PhashApiMode,
    errorCode: String? = null,
    state: String = "submitting"
) {
    coordinator.jobStore.save(
        StoredPhashJob(
            videoId = videoId,
            state = state,
            errorCode = errorCode,
            durationUs = durationUs,
            startedAt = startedAt,
            polls = 0,
            apiMode = mode.id
        ),
        accountKey
    )
}

private suspend fun saveUnavailablePhashJob(
    coordinator: PhashCoordinator,
    videoId: String,
    accountKey: String?,
    durationUs: Long,
    startedAt: Long,
    mode: PhashApiMode,
    errorCode: String
) {
    coordinator.jobStore.save(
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
