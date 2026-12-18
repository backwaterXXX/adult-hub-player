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
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import com.adulthub.tv.data.resolver.ResolverApiClient
import com.adulthub.tv.diagnostics.AppLog as Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class PhashCoordinator(
    internal val authDataStore: AuthDataStore,
    internal val clientManager: AdultHubClientManager,
    internal val settingsDataStore: SettingsDataStore,
    internal val apiClient: ResolverApiClient,
    internal val jobStore: PhashJobStore,
    private val applicationScope: kotlinx.coroutines.CoroutineScope,
    internal val accountScope: AccountScope? = null,
    internal val budget: PhashBudget = PhashBudget(),
    internal val context: Context,
    internal val endpointResolver: PhashEndpointResolver = PhashEndpointResolver(apiClient, settingsDataStore),
    internal val nowMs: () -> Long = { System.currentTimeMillis() }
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
                processPhashJob(this@PhashCoordinator, videoId, item, observedDurationMs, durationOverrideUs, owner, startedAtMs)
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

    internal suspend fun normalizedBaseUrl(resolverUrl: String): String =
        settingsDataStore.requireAllowedServiceUrl(resolverUrl).normalized.trimEnd('/')

    internal suspend fun isOwnerCurrent(owner: SessionOwner?): Boolean =
        owner == null || (accountScope?.isCurrent(owner) ?: true)

    internal fun observationEndedStatus(): PhashUiStatus =
        PhashUiStatus(context.getString(R.string.phash_observation_ended))

    internal fun setStatus(videoId: String, status: PhashUiStatus) {
        _jobStatuses.update { current ->
            val updated = current + (videoId to status)
            if (updated.size <= 200) updated else updated.entries.toList().takeLast(200).associate { it.key to it.value }
        }
    }

    internal fun statusFor(record: StoredPhashJob): PhashUiStatus = phashStatusFor(
        record = record,
        context = context,
        timeoutMessage = timeoutMessage,
        timeoutErrorCode = TIMEOUT_ERROR_CODE,
        successStates = SUCCESS_STATES
    )

    internal fun bearerHeader(token: String): String = if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token"

    companion object {
        internal const val STATUS_POLL_INTERVAL_MS = 5_000L
        internal const val MAX_STATUS_BACKOFF_MS = 60_000L
        internal const val ENQUEUE_TIMEOUT_MS = 15_000L
        internal const val STATUS_TIMEOUT_MS = 15_000L
        internal const val THUMBNAIL_TIMEOUT_MS = 5_000L
        internal const val TIMEOUT_ERROR_CODE = "timeout"
        internal val ACTIVE_STATES = setOf("queued", "processing")
        internal val SUCCESS_STATES = setOf("done", "completed", "succeeded")
        internal val TERMINAL_STATES = SUCCESS_STATES + setOf("failed", "cancelled", "unavailable")
        internal val SUPPORTED_DECODER_PROFILES = setOf("resolver-ffmpeg-stash-v2", "resolver-ffmpeg-v1")
    }
}
