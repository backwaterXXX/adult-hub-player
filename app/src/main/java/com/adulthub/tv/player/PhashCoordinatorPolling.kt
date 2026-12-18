package com.adulthub.tv.player

import com.adulthub.tv.R
import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.StoredPhashJob
import com.adulthub.tv.data.resolver.PhashApiMode
import com.adulthub.tv.data.resolver.PhashJobDto
import com.adulthub.tv.data.resolver.PhashJobStatusDto
import com.adulthub.tv.diagnostics.AppLog as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import retrofit2.HttpException

private data class StatusPollContext(
    val videoId: String,
    val jobId: String,
    val owner: SessionOwner?,
    val accountKey: String?,
    val resolverUrl: String,
    val token: String,
    val startedAtMs: Long,
    val durationUs: Long?,
    val mode: PhashApiMode
)

private data class PollUpdate(val polls: Int, val backoffMs: Long)

private data class AfterWaitDecision(val stop: Boolean, val before: StoredPhashJob?)

internal suspend fun pollForJobStatus(
    coordinator: PhashCoordinator,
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
    var backoffMs = PhashCoordinator.STATUS_POLL_INTERVAL_MS
    val context = StatusPollContext(
        videoId = videoId,
        jobId = jobId,
        owner = owner,
        accountKey = owner?.accountKey,
        resolverUrl = resolverUrl,
        token = token,
        startedAtMs = startedAtMs,
        durationUs = durationUs,
        mode = mode
    )
    while (true) {
        val update = pollIteration(coordinator, context, polls, backoffMs) ?: break
        polls = update.polls
        backoffMs = update.backoffMs
    }
}

private suspend fun pollIteration(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    polls: Int,
    backoffMs: Long
): PollUpdate? {
    val waitMs = pollWaitDecision(coordinator, context, polls, backoffMs) ?: return null
    delay(waitMs)
    val decision = pollAfterWaitDecision(coordinator, context, polls)
    return if (decision.stop) {
        null
    } else {
        val before = decision.before
        val nextPolls = polls + 1
        if (before != null) {
            coordinator.jobStore.save(
                before.copy(polls = nextPolls, apiMode = context.mode.id),
                context.accountKey
            )
        } else {
            coordinator.jobStore.save(
                StoredPhashJob(
                    videoId = context.videoId,
                    jobId = context.jobId,
                    state = "processing",
                    durationUs = context.durationUs,
                    startedAt = context.startedAtMs,
                    polls = nextPolls,
                    apiMode = context.mode.id
                ),
                context.accountKey
            )
        }
        val nextDelay = pollOnceStatus(
            coordinator = coordinator,
            context = context,
            currentPolls = nextPolls,
            previousState = before?.state,
            previousError = before?.errorCode,
            currentBackoffMs = backoffMs
        )
        nextDelay?.let { PollUpdate(nextPolls, it) }
    }
}

private suspend fun pollWaitDecision(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    polls: Int,
    backoffMs: Long
): Long? {
    val now = coordinator.nowMs()
    val exhausted = coordinator.budget.isExhausted(context.startedAtMs, now, polls)
    val ownerCurrent = !exhausted && coordinator.isOwnerCurrent(context.owner)
    val resolverSame = !exhausted && ownerCurrent &&
        coordinator.settingsDataStore.getResolverBaseUrl() == context.resolverUrl
    return when {
        exhausted -> {
            endObservation(coordinator, context.videoId, context.jobId, context.owner, context.accountKey, context.mode, polls)
            null
        }

        !ownerCurrent -> null

        !resolverSame -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_resolver_changed))
            )
            null
        }

        else -> {
            val remaining = (context.startedAtMs + coordinator.budget.totalLifetimeMs - now).coerceAtLeast(1L)
            backoffMs.coerceAtMost(remaining)
        }
    }
}

private suspend fun pollAfterWaitDecision(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    polls: Int
): AfterWaitDecision {
    val ownerCurrent = coordinator.isOwnerCurrent(context.owner)
    val afterWait = if (ownerCurrent) coordinator.nowMs() else 0L
    val exhausted = ownerCurrent && coordinator.budget.isExhausted(context.startedAtMs, afterWait, polls)
    val resolverSame = ownerCurrent && !exhausted &&
        coordinator.settingsDataStore.getResolverBaseUrl() == context.resolverUrl
    return when {
        !ownerCurrent -> AfterWaitDecision(stop = true, before = null)

        exhausted -> {
            endObservation(coordinator, context.videoId, context.jobId, context.owner, context.accountKey, context.mode, polls)
            AfterWaitDecision(stop = true, before = null)
        }

        !resolverSame -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_resolver_changed))
            )
            AfterWaitDecision(stop = true, before = null)
        }

        else -> {
            val before = coordinator.jobStore.get(context.videoId, context.accountKey)
            val mismatch = before != null && before.jobId != null && before.jobId != context.jobId
            AfterWaitDecision(stop = mismatch, before = if (mismatch) null else before)
        }
    }
}

private suspend fun pollOnceStatus(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    currentPolls: Int,
    previousState: String?,
    previousError: String?,
    currentBackoffMs: Long
): Long? {
    val outcome = runCatching {
        val api = coordinator.apiClient.create(coordinator.normalizedBaseUrl(context.resolverUrl))
        val authorization = coordinator.bearerHeader(context.token)
        val response = withTimeout(PhashCoordinator.STATUS_TIMEOUT_MS) {
            if (context.mode == PhashApiMode.V1) {
                api.getPhashJobV1(authorization, context.jobId)
            } else {
                api.getPhashJob(authorization, context.jobId)
            }
        }
        handleStatusResponse(coordinator, context, response, currentPolls, previousState, previousError)
    }
    return outcome.fold(
        onSuccess = { it },
        onFailure = { error ->
            when (error) {
                is TimeoutCancellationException ->
                    onStatusTimeout(coordinator, context.videoId, context.owner, currentBackoffMs)

                is CancellationException -> throw error

                is HttpException ->
                    onStatusHttpError(coordinator, context, error, currentPolls, currentBackoffMs)

                is Exception ->
                    onStatusGenericError(coordinator, context.videoId, context.owner, error, currentBackoffMs)

                else -> throw error
            }
        }
    )
}

private suspend fun handleStatusResponse(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    response: PhashJobStatusDto,
    currentPolls: Int,
    previousState: String?,
    previousError: String?
): Long? {
    val job = response.job
    val invalid = !response.ok || job == null || job.id != context.jobId || job.videoId != context.videoId
    val unsupported = job?.decoderProfile?.let { it !in PhashCoordinator.SUPPORTED_DECODER_PROFILES } ?: false
    return when {
        !coordinator.isOwnerCurrent(context.owner) -> null

        invalid -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_invalid_status))
            )
            null
        }

        unsupported -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_unsupported_decoder))
            )
            null
        }

        else -> job?.let {
            handleValidJobStatus(
                coordinator,
                context,
                response,
                it,
                currentPolls,
                previousState,
                previousError
            )
        }
    }
}

private suspend fun handleValidJobStatus(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    response: PhashJobStatusDto,
    job: PhashJobDto,
    currentPolls: Int,
    previousState: String?,
    previousError: String?
): Long? {
    val state = job.state.lowercase()
    val deferred = job.deferred || response.deferred
    val retryAfterSeconds = job.retryAfterSeconds ?: response.retryAfterSeconds
    val storedState = if (state in PhashCoordinator.SUCCESS_STATES) "done" else state
    val record = StoredPhashJob(
        videoId = context.videoId,
        jobId = context.jobId,
        state = storedState,
        errorCode = job.errorCode,
        durationUs = context.durationUs,
        startedAt = context.startedAtMs,
        polls = currentPolls,
        apiMode = context.mode.id
    )
    val terminal = state in PhashCoordinator.SUCCESS_STATES ||
        state == "failed" ||
        state == "cancelled" ||
        state !in PhashCoordinator.ACTIVE_STATES
    if (terminal || storedState != previousState || job.errorCode != previousError) {
        coordinator.jobStore.save(record, context.accountKey)
    }
    return when {
        state in PhashCoordinator.SUCCESS_STATES -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_complete), terminal = true)
            )
            null
        }

        state == "failed" || state == "cancelled" -> {
            coordinator.setStatus(context.videoId, coordinator.statusFor(record))
            null
        }

        state in PhashCoordinator.ACTIVE_STATES -> {
            coordinator.setStatus(context.videoId, coordinator.statusFor(record))
            if (deferred && retryAfterSeconds != null && retryAfterSeconds > 0) {
                (retryAfterSeconds.toLong() * 1_000L).coerceAtMost(coordinator.budget.totalLifetimeMs)
            } else {
                PhashCoordinator.STATUS_POLL_INTERVAL_MS
            }
        }

        else -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(
                    coordinator.context.getString(R.string.phash_unsupported_state, state),
                    terminal = true
                )
            )
            null
        }
    }
}

private suspend fun onStatusTimeout(
    coordinator: PhashCoordinator,
    videoId: String,
    owner: SessionOwner?,
    currentBackoffMs: Long
): Long? = if (!coordinator.isOwnerCurrent(owner)) {
    null
} else {
    Log.i(PHASH_TAG, "status request timed out; retrying later")
    coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_status_retrying)))
    (currentBackoffMs * 2).coerceAtMost(PhashCoordinator.MAX_STATUS_BACKOFF_MS)
}

private suspend fun onStatusHttpError(
    coordinator: PhashCoordinator,
    context: StatusPollContext,
    error: HttpException,
    currentPolls: Int,
    currentBackoffMs: Long
): Long? {
    val code = error.code()
    return when {
        !coordinator.isOwnerCurrent(context.owner) -> null

        code == 401 || code == 403 -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_jellyfin_rejected_again))
            )
            null
        }

        code == 404 -> {
            coordinator.jobStore.save(
                StoredPhashJob(
                    videoId = context.videoId,
                    jobId = context.jobId,
                    state = "unavailable",
                    errorCode = "task_gone",
                    durationUs = context.durationUs,
                    startedAt = context.startedAtMs,
                    polls = currentPolls,
                    apiMode = context.mode.id
                ),
                context.accountKey
            )
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_task_gone), terminal = true)
            )
            null
        }

        !isRetryableStatus(code) && code != 425 -> {
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_check_failed_http, code))
            )
            null
        }

        else -> {
            Log.i(PHASH_TAG, "status request failed (HTTP $code); retrying later")
            coordinator.setStatus(
                context.videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_status_retrying))
            )
            (currentBackoffMs * 2).coerceAtMost(PhashCoordinator.MAX_STATUS_BACKOFF_MS)
        }
    }
}

private suspend fun onStatusGenericError(
    coordinator: PhashCoordinator,
    videoId: String,
    owner: SessionOwner?,
    error: Exception,
    currentBackoffMs: Long
): Long? = if (!coordinator.isOwnerCurrent(owner)) {
    null
} else {
    Log.i(PHASH_TAG, "status request failed (${error.javaClass.simpleName}); retrying later")
    coordinator.setStatus(videoId, PhashUiStatus(coordinator.context.getString(R.string.phash_status_retrying)))
    (currentBackoffMs * 2).coerceAtMost(PhashCoordinator.MAX_STATUS_BACKOFF_MS)
}

internal suspend fun verifyThumbnailReady(
    coordinator: PhashCoordinator,
    videoId: String,
    record: StoredPhashJob,
    owner: SessionOwner?,
    resolverUrl: String,
    token: String,
    modeOverride: PhashApiMode? = null
): Boolean {
    val mode = modeOverride ?: record.apiMode?.let { PhashApiMode.fromId(it) } ?: PhashApiMode.LEGACY
    return try {
        val api = coordinator.apiClient.create(coordinator.normalizedBaseUrl(resolverUrl))
        val authorization = coordinator.bearerHeader(token)
        val response = withTimeout(PhashCoordinator.THUMBNAIL_TIMEOUT_MS) {
            if (mode == PhashApiMode.V1) {
                api.getPhashThumbnailV1(authorization, videoId)
            } else {
                api.getPhashThumbnail(authorization, videoId)
            }
        }
        response.body()?.close()
        val ready = coordinator.isOwnerCurrent(owner) && response.isSuccessful
        if (ready) {
            coordinator.jobStore.save(
                record.copy(state = "done", errorCode = null, apiMode = mode.id),
                owner?.accountKey
            )
            coordinator.setStatus(
                videoId,
                PhashUiStatus(coordinator.context.getString(R.string.phash_complete), terminal = true)
            )
        }
        ready
    } catch (_: TimeoutCancellationException) {
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

private suspend fun endObservation(
    coordinator: PhashCoordinator,
    videoId: String,
    jobId: String?,
    owner: SessionOwner?,
    accountKey: String?,
    mode: PhashApiMode,
    polls: Int
) {
    if (coordinator.isOwnerCurrent(owner)) {
        val existing = coordinator.jobStore.get(videoId, accountKey)
        if (existing != null && existing.jobId == jobId) {
            coordinator.jobStore.save(
                existing.copy(polls = maxOf(existing.polls, polls), apiMode = mode.id),
                accountKey
            )
        }
        coordinator.setStatus(videoId, coordinator.observationEndedStatus())
    }
    Log.i(PHASH_TAG, "the task exhausted its local observation budget")
}

private fun isRetryableStatus(code: Int): Boolean = code == 429 || code >= 500
