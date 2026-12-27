package com.adulthub.tv.ui.player

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.R
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.SessionOwner
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.local.WatchHistoryStore
import com.adulthub.tv.data.model.PlaybackInfo
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PlaybackRepository
import com.adulthub.tv.data.resolver.ORIGINAL_VARIANT_ID
import com.adulthub.tv.data.resolver.VideoVariant
import com.adulthub.tv.data.resolver.VideoVariantsResult
import com.adulthub.tv.diagnostics.AppLog as Log
import com.adulthub.tv.player.PlaybackReporter
import com.adulthub.tv.player.PlaybackTechnicalInfo
import com.adulthub.tv.player.buildPlaybackQualityV1
import com.adulthub.tv.player.buildPlaybackQualityV2
import com.adulthub.tv.player.isPlaybackQualityV2Complete
import com.adulthub.tv.ui.components.userFacingMessage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface PlayerUiState {
    data object Loading : PlayerUiState
    data class Ready(
        val item: TvItem,
        val playbackInfo: PlaybackInfo,
        val startPositionMs: Long = 0L,
        val playbackRequestId: Long = 0L,
        val qualitySessionId: String = java.util.UUID.randomUUID().toString(),
        val resolverLatencyMs: Long = 0L,
        val pendingResumePositionMs: Long? = null
    ) : PlayerUiState
    data class Error(val message: String) : PlayerUiState
}

class PlayerViewModel(
    private val libraryRepository: LibraryRepository,
    private val playbackRepository: PlaybackRepository,
    private val settingsDataStore: SettingsDataStore,
    val playbackReporter: PlaybackReporter,
    internal val channelRepository: ChannelRepository? = null,
    internal val telegramProgressStore: TelegramProgressStore? = null,
    internal val watchHistoryStore: WatchHistoryStore? = null,
    private val persistenceScope: CoroutineScope? = null,
    private val accountScope: AccountScope? = null,
    private val context: Application
) : ViewModel() {

    companion object {
        private const val PERF_TAG = "PlaybackPerf"
        private const val MAX_PROCESSING_POLLS = 2
        private const val PROCESSING_POLL_INTERVAL_MS = 20_000L
    }

    private val _uiState = MutableStateFlow<PlayerUiState>(PlayerUiState.Loading)
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _quality = MutableStateFlow(PlayerQualityState())
    val quality: StateFlow<PlayerQualityState> = _quality.asStateFlow()

    private val _qualityMessage = MutableStateFlow<String?>(null)
    val qualityMessage: StateFlow<String?> = _qualityMessage.asStateFlow()

    private var qualityVariants: List<VideoVariant> = emptyList()
    private var selectedVariantId: String? = null
    private var qualityFetchJob: Job? = null

    /** The playback request the accepted quality switch belongs to, or null when none is running. */
    private var qualitySwitchRequestId: Long? = null

    private val _isPlaybackEnded = MutableStateFlow(false)
    val isPlaybackEnded: StateFlow<Boolean> = _isPlaybackEnded.asStateFlow()

    private val _isLoadingRandom = MutableStateFlow(false)
    val isLoadingRandom: StateFlow<Boolean> = _isLoadingRandom.asStateFlow()

    private var playbackRequestCounter = 0L
    private var loadItemJob: Job? = null
    private var lastPlaybackPositionMs: Long = 0L

    /**
     * The reporting session this view model owns.
     *
     * The id is known as soon as the session is created, so every cleanup path can
     * pass it. A view model that is cleared after a newer session started cannot
     * stop that newer session.
     */
    private val _reportingSessionId = MutableStateFlow<Long?>(null)
    val reportingSessionId: StateFlow<Long?> = _reportingSessionId.asStateFlow()

    /**
     * The owner of the current playback.
     *
     * The account and the session are captured when the playback starts, so a late
     * write stays with the account the playback belongs to.
     */
    private var playbackOwner: SessionOwner? = null
    private var playbackSessionIdentity: SessionIdentity? = null
    private val playbackQualityReporter = PlaybackQualityReporter(playbackRepository)

    /**
     * Reads the live metrics of the player the screen owns.
     *
     * Installed by the composable, because the view model must not hold the player. Without
     * it a session that has no UI to ask simply is not reported, which is what happened on
     * every film change before this seam existed.
     */
    var technicalInfoProvider: ((PlaybackInfo, Long) -> PlaybackTechnicalInfo?)? = null

    internal val reportPlaybackQuality: (PlayerUiState.Ready, PlaybackTechnicalInfo) -> Unit = { ready, metrics ->
        playbackQualityReporter.report(
            ready = ready,
            metrics = metrics,
            owner = playbackSessionIdentity,
            scope = persistenceScope ?: viewModelScope
        )
    }

    /** The playback whose final write is running. Volatile: updated from the persistence scope and read on main. */
    @Volatile
    private var finalizingPlaybackId: Long? = null

    /** The playback whose final write finished. Volatile: updated from the persistence scope and read on main. */
    @Volatile
    private var finalizedPlaybackId: Long? = null

    /**
     * Can-seek flag of a start report that still waits for the resume answer.
     *
     * The player reaches READY while it is paused behind the dialog, so reporting
     * the start then would let an exit before the answer store position 0 over the
     * position that is already saved on the server. The report goes out with the
     * first playing tick instead.
     */
    private var pendingStartCanSeek: Boolean? = null

    /** The active playback request/session whose end was already handled. */
    private var handledEndPlaybackId: Long? = null
    private var handledEndSessionId: Long? = null

    private val progressSequence = AtomicLong(0L)
    private val progressWrittenSequence = AtomicLong(0L)
    private val progressWriteMutex = Mutex()
    private var lastPersistedProgressKey: PersistedProgressKey? = null

    init {
        accountScope?.let { scope ->
            viewModelScope.launch {
                scope.sessionMarker.drop(1).collect {
                    // The old account's player work must not continue or land in the
                    // next account; late responses are also rejected by owner identity.
                    loadItemJob?.cancel()
                    qualityFetchJob?.cancel()
                    playbackReporter.cancelForAccountChange()
                    _reportingSessionId.value = null
                    playbackQualityReporter.reset()
                }
            }
        }
    }

    /** True when the final write of the current playback finished. */
    private val _finalizationCompleted = MutableStateFlow(false)
    val finalizationCompleted: StateFlow<Boolean> = _finalizationCompleted.asStateFlow()

    fun loadItem(itemId: String, resume: Boolean? = null, handoffPositionMs: Long? = null) {
        val playbackRequestId = ++playbackRequestCounter
        loadItemJob?.cancel()
        reportOutgoingPlaybackQuality()
        _isLoadingRandom.value = false
        resetQualityState()
        loadItemJob = viewModelScope.launch {
            val loadStartedAt = SystemClock.elapsedRealtime()
            _uiState.value = PlayerUiState.Loading
            _isPlaybackEnded.value = false
            // The owner of the playback is captured before the first write. A late
            // write of this playback stays with the account it belongs to.
            playbackOwner = accountScope?.currentOwner()
            playbackSessionIdentity = playbackRepository.currentSessionIdentity()
            playbackQualityReporter.reset()
            // The completion of the final write belongs to one playback, so a new
            // playback starts without the completion of the previous one.
            _finalizationCompleted.value = false

            val itemLookupStartedAt = SystemClock.elapsedRealtime()
            val itemResult = libraryRepository.getItemDetails(itemId)
            Log.i(PERF_TAG, "item_lookup_ms=${SystemClock.elapsedRealtime() - itemLookupStartedAt}")
            if (playbackRequestId != playbackRequestCounter) return@launch
            var item = itemResult.getOrNull()
            if (item == null) {
                item = resolveCachedOrFallbackItem(context, itemId, channelRepository)
            }

            if (item == null) {
                _uiState.value = PlayerUiState.Error(
                    itemResult.exceptionOrNull()?.userFacingMessage(context, R.string.player_error_load_details)
                        ?: context.getString(R.string.player_error_load_details)
                )
                return@launch
            }

            val playbackLookupStartedAt = SystemClock.elapsedRealtime()
            val playbackResult = playbackRepository.resolvePlaybackInfo(item)
            val resolverLatencyMs = SystemClock.elapsedRealtime() - playbackLookupStartedAt
            Log.i(PERF_TAG, "playback_info_ms=$resolverLatencyMs")
            if (playbackRequestId != playbackRequestCounter) return@launch
            val playbackInfo = playbackResult.getOrNull()
            if (playbackInfo == null) {
                _uiState.value = PlayerUiState.Error(
                    playbackResult.exceptionOrNull()?.userFacingMessage(context, R.string.player_error_resolve_stream)
                        ?: context.getString(R.string.player_error_resolve_stream)
                )
                return@launch
            }

            val resumePlan = resumePlanForItem(item, resume, handoffPositionMs, telegramProgressStore)
            if (playbackRequestId != playbackRequestCounter) return@launch

            Log.i(PERF_TAG, "player_ui_ready_ms=${SystemClock.elapsedRealtime() - loadStartedAt}")
            val readyState = PlayerUiState.Ready(
                item = item,
                playbackInfo = playbackInfo,
                startPositionMs = resumePlan.startPositionMs,
                playbackRequestId = playbackRequestId,
                resolverLatencyMs = resolverLatencyMs,
                pendingResumePositionMs = resumePlan.pendingResumePositionMs
            )

            _uiState.value = readyState
            handledEndPlaybackId = null
            handledEndSessionId = null

            startQualityFetch(playbackInfo, playbackRequestId)

            // Record in watch history
            if (playbackRequestId == playbackRequestCounter) {
                recordWatchHistory(item)
            }
        }
    }

    fun playRandomMovie(currentPositionMs: Long = 0L, reportingSessionId: Long? = null) {
        if (_isLoadingRandom.value) return
        val playbackRequestId = ++playbackRequestCounter
        loadItemJob?.cancel()
        reportOutgoingPlaybackQuality()
        _isLoadingRandom.value = true
        _finalizationCompleted.value = false
        resetQualityState()
        viewModelScope.launch {
            val randomItem: TvItem
            val playbackInfo: PlaybackInfo
            val randomResolverLatencyMs: Long
            try {
                val currentItem = stopCurrentPlayback(currentPositionMs, reportingSessionId)
                val currentId = currentItem?.id
                val libraryId = settingsDataStore.selectedLibraryId.firstOrNull()
                if (playbackRequestId != playbackRequestCounter) return@launch
                // The random playback belongs to the account that is signed in now, not
                // to the account of the video that is being replaced.
                playbackOwner = accountScope?.currentOwner()
                playbackSessionIdentity = playbackRepository.currentSessionIdentity()
                playbackQualityReporter.reset()

                val resolvedRandomItem = resolveRandomItem(currentItem, libraryId, currentId)
                if (resolvedRandomItem == null) {
                    if (playbackRequestId != playbackRequestCounter) return@launch
                    _isLoadingRandom.value = false
                    _uiState.value = PlayerUiState.Error(context.getString(R.string.player_error_no_random))
                    return@launch
                }
                randomItem = resolvedRandomItem

                val randomPlaybackLookupStartedAt = SystemClock.elapsedRealtime()
                val playbackResult = playbackRepository.resolvePlaybackInfo(randomItem)
                randomResolverLatencyMs = SystemClock.elapsedRealtime() - randomPlaybackLookupStartedAt
                if (playbackRequestId != playbackRequestCounter) return@launch
                val resolvedPlaybackInfo = playbackResult.getOrNull()

                _isLoadingRandom.value = false
                if (resolvedPlaybackInfo == null) {
                    _uiState.value = PlayerUiState.Error(
                        playbackResult.exceptionOrNull()?.userFacingMessage(context, R.string.player_error_random_resolve) ?: context.getString(R.string.player_error_random_resolve)
                    )
                    return@launch
                }
                playbackInfo = resolvedPlaybackInfo

                _isPlaybackEnded.value = false
                _uiState.value = PlayerUiState.Ready(
                    item = randomItem,
                    playbackInfo = playbackInfo,
                    startPositionMs = 0L,
                    playbackRequestId = playbackRequestId,
                    resolverLatencyMs = randomResolverLatencyMs
                )
                handledEndPlaybackId = null
                handledEndSessionId = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(PERF_TAG, "Failed to resolve next random movie", error)
                if (playbackRequestId == playbackRequestCounter) {
                    _isLoadingRandom.value = false
                    _uiState.value = PlayerUiState.Error(
                        error.message ?: context.getString(R.string.player_error_random_resolve)
                    )
                }
                return@launch
            }

            runCatching { startQualityFetch(playbackInfo, playbackRequestId) }
                .onFailure { Log.w(PERF_TAG, "Optional quality fetch failed", it) }

            // Record in watch history
            runCatching { recordWatchHistory(randomItem) }
                .onFailure { Log.w(PERF_TAG, "Optional watch history failed", it) }
        }
    }

    private suspend fun stopCurrentPlayback(currentPositionMs: Long, reportingSessionId: Long?): TvItem? {
        val currentItem = (_uiState.value as? PlayerUiState.Ready)?.item
        if (currentItem != null) persistTelegramProgress(currentItem, currentPositionMs, isEnded = false)
        val stoppedSessionId = reportingSessionId ?: _reportingSessionId.value
        playbackReporter.stopSession(currentPositionMs, stoppedSessionId)
        if (stoppedSessionId != null && _reportingSessionId.value == stoppedSessionId) {
            _reportingSessionId.value = null
        }
        return currentItem
    }

    private suspend fun resolveRandomItem(
        currentItem: TvItem?,
        libraryId: String?,
        currentId: String?
    ): TvItem? = resolveNextRandomItem(
        context = context,
        libraryRepository = libraryRepository,
        channelRepository = channelRepository,
        currentItem = currentItem,
        libraryId = libraryId,
        currentId = currentId
    )

    /**
     * Creates the reporting session of the current playback.
     *
     * The view model owns the session, so it knows its id from the first moment
     * and every cleanup path can stop exactly this session.
     */
    fun startReportingSession(
        itemId: String,
        mediaSourceId: String?,
        playSessionId: String?,
        playMethod: com.adulthub.tv.data.model.PlayMethod,
        getCurrentPositionMs: () -> Long,
        getIsPaused: () -> Boolean
    ): Long {
        // A new playback has not started yet; a start that the previous one still
        // owed the resume dialog must not reach the new reporting session.
        pendingStartCanSeek = null
        val sessionId = playbackReporter.startSession(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            playSessionId = playSessionId,
            playMethod = playMethod,
            getCurrentPositionMs = getCurrentPositionMs,
            getIsPaused = getIsPaused
        )
        _reportingSessionId.value = sessionId
        return sessionId
    }

    fun onPlaybackEnded(finalPositionMs: Long, reportingSessionId: Long? = null): Boolean {
        val ready = _uiState.value as? PlayerUiState.Ready
        val playbackId = ready?.playbackRequestId ?: playbackRequestCounter
        val activeSessionId = reportingSessionId ?: _reportingSessionId.value
        if (handledEndPlaybackId == playbackId || (activeSessionId != null && handledEndSessionId == activeSessionId)) {
            return false
        }
        handledEndPlaybackId = playbackId
        handledEndSessionId = activeSessionId
        _isPlaybackEnded.value = true
        reportingSessionId?.let { _reportingSessionId.value = it }
        finalizePlayback(finalPositionMs, isEnded = true)
        _reportingSessionId.value?.let { playbackReporter.stopSession(finalPositionMs, it) }
        return true
    }

    /**
     * Resolves a fresh stream address for the current item.
     *
     * A stream address can expire while a video plays. A retry resolves the
     * playback data again, so an expired address is not used a second time. The
     * position is kept by the caller.
     */
    suspend fun resolveFreshStreamUrl(itemId: String): String? {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return null
        if (ready.item.id != itemId) return null
        val playbackInfo = playbackRepository
            .resolvePlaybackInfo(ready.item, selectedVariantId)
            .getOrNull() ?: return null
        if (selectedVariantId != null && playbackInfo.variantId == null) {
            selectedVariantId = null
            _quality.value = _quality.value.copy(
                options = buildQualityOptions(qualityVariants, null),
                qualityUnavailableMessage = null
            )
            _qualityMessage.value = context.getString(R.string.player_error_quality_unavailable)
        }
        return playbackInfo.streamUrl.takeIf { it.isNotBlank() }
    }

    /**
     * Opens a quality switch.
     *
     * Returns false while another switch is still running, so overlapping switches
     * are impossible from the moment the request is accepted. The accepted switch is
     * bound to the current playback request: a new movie makes it stale, and [confirmQualitySwitch]
     * and [abortQualitySwitch] then do nothing instead of rewriting the new state.
     */
    fun beginQualitySwitch(variantId: String): Boolean {
        val state = _quality.value
        if (state.isSwitching || state.isFetching) return false
        if (qualityVariants.none { it.id == variantId }) return false
        if (variantId == (selectedVariantId ?: ORIGINAL_VARIANT_ID)) return false
        qualitySwitchRequestId = playbackRequestCounter
        _quality.value = state.copy(isSwitching = true, qualityUnavailableMessage = null)
        return true
    }

    /**
     * Prepares the address of another quality without touching the running playback.
     *
     * The current source keeps playing while this resolves. The caller only swaps
     * the source after a URL came back. A switch that a new playback already superseded
     * resolves nothing, so its address can never reach the player.
     */
    suspend fun resolveQualityStreamUrl(variantId: String): PlaybackInfo? {
        if (qualitySwitchRequestId != playbackRequestCounter) return null
        val ready = _uiState.value as? PlayerUiState.Ready ?: return null
        return playbackRepository.resolvePlaybackInfo(ready.item, variantId).getOrNull()
    }

    /**
     * True while the prepared switch still belongs to the running playback request.
     *
     * [resolveQualityStreamUrl] suspends while it resolves the address, and a new
     * playback can start in that window. The caller must re-check this before it
     * hands the resolved address to the player; the remaining call is synchronous
     * on the main thread, so the check closes the race window.
     */
    fun isQualitySwitchCurrent(): Boolean = qualitySwitchRequestId == playbackRequestCounter

    fun confirmQualitySwitch(variantId: String) {
        if (qualitySwitchRequestId != playbackRequestCounter) return
        qualitySwitchRequestId = null
        selectedVariantId = variantId.takeIf { it != ORIGINAL_VARIANT_ID }
        _quality.value = _quality.value.copy(
            isSwitching = false,
            options = buildQualityOptions(qualityVariants, selectedVariantId)
        )
    }

    /** Ends a switch that never reached the player; the current source keeps running. */
    fun abortQualitySwitch(message: String) {
        if (qualitySwitchRequestId != playbackRequestCounter) return
        qualitySwitchRequestId = null
        _quality.value = _quality.value.copy(
            isSwitching = false,
            qualityUnavailableMessage = message
        )
        _qualityMessage.value = message
    }

    fun onQualityMessageShown() {
        _qualityMessage.value = null
    }

    /** Retries the variants request after a failure. A missing feature stays hidden. */
    fun retryQualityFetch() {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        val ref = ready.playbackInfo.resolverVideoId ?: return
        startQualityFetch(ready.playbackInfo, ready.playbackRequestId)
    }

    /** The variant the player should report in diagnostics, when it is known. */
    fun activeVariant(): VideoVariant? = qualityVariants.firstOrNull { it.id == (selectedVariantId ?: ORIGINAL_VARIANT_ID) }

    fun variantFor(variantId: String): VideoVariant? = qualityVariants.firstOrNull { it.id == variantId }

    private fun resetQualityState() {
        qualityFetchJob?.cancel()
        qualityFetchJob = null
        qualityVariants = emptyList()
        selectedVariantId = null
        qualitySwitchRequestId = null
        _quality.value = PlayerQualityState()
        _qualityMessage.value = null
    }

    private fun startQualityFetch(playbackInfo: PlaybackInfo, playbackRequestId: Long) {
        qualityFetchJob?.cancel()
        val ref = playbackInfo.resolverVideoId
        if (ref.isNullOrBlank()) {
            _quality.value = PlayerQualityState()
            return
        }
        _quality.value = PlayerQualityState(isFetching = true)
        qualityFetchJob = viewModelScope.launch {
            // A video that is still being transcoded gains its alternatives during playback,
            // so the answer is asked again a bounded number of times instead of staying hidden
            // until the viewer leaves the player.
            var processingPolls = 0
            while (true) {
                val result = playbackRepository.fetchVideoVariants(ref)
                if (playbackRequestId != playbackRequestCounter) return@launch
                if (result == VideoVariantsResult.Processing && processingPolls < MAX_PROCESSING_POLLS) {
                    processingPolls++
                    delay(PROCESSING_POLL_INTERVAL_MS)
                    if (playbackRequestId != playbackRequestCounter) return@launch
                    continue
                }
                qualityVariants = variantsFor(result)
                _quality.value = when (result) {
                    is VideoVariantsResult.Failed -> PlayerQualityState(
                        qualityUnavailableMessage = context.getString(R.string.player_error_quality_unavailable)
                    )

                    else -> PlayerQualityState(options = qualityOptionsFor(result, selectedVariantId))
                }
                return@launch
            }
        }
    }

    fun toggleFavorite() {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        val newFav = !ready.item.isFavorite
        val updatedItem = ready.item.copy(isFavorite = newFav)
        _uiState.value = ready.copy(item = updatedItem)
        if (runCatching { java.util.UUID.fromString(updatedItem.id) }.isSuccess) {
            viewModelScope.launch {
                val result = libraryRepository.toggleFavorite(updatedItem.id, newFav)
                if (result.isFailure) {
                    // Only the flag is reverted, and only for the same film: the
                    // player may already show another one when the failure arrives.
                    _uiState.update { state ->
                        val current = state as? PlayerUiState.Ready
                        if (current?.item?.id == updatedItem.id) {
                            current.copy(item = current.item.copy(isFavorite = !newFav))
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    fun onExitPlayer(currentPositionMs: Long, reportingSessionId: Long? = null) {
        reportingSessionId?.let { _reportingSessionId.value = it }
        finalizePlayback(currentPositionMs, isEnded = false)
        _reportingSessionId.value?.let { playbackReporter.stopSession(currentPositionMs, it) }
    }

    /**
     * Writes the final progress of the current playback once.
     *
     * The exit handler and the composition disposal both report the end of a
     * playback, so the write is guarded per playback. The write of a playback does
     * not block the finalisation of the next one, and the completion is only
     * reported after the write finished.
     */
    private fun finalizePlayback(positionMs: Long, isEnded: Boolean) {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        val playbackId = ready.playbackRequestId
        if (finalizingPlaybackId == playbackId || finalizedPlaybackId == playbackId) return
        finalizingPlaybackId = playbackId
        lastPlaybackPositionMs = positionMs
        val sequence = progressSequence.incrementAndGet()
        (persistenceScope ?: viewModelScope).launch {
            val stored = runCatching {
                persistTelegramProgress(ready.item, positionMs, isEnded, sequence)
            }
            if (stored.isFailure) {
                Log.w(PERF_TAG, "The final progress write failed")
            }
            finalizedPlaybackId = playbackId
            finalizingPlaybackId = null
            // The completion belongs to this playback. A playback that started in the
            // meantime does not inherit the completion of the previous one.
            if ((_uiState.value as? PlayerUiState.Ready)?.playbackRequestId == playbackId) {
                _finalizationCompleted.value = stored.isSuccess
            }
        }
    }

    /**
     * Keeps the last known playback position so that it can still be reported and persisted
     * when the view model is cleared without a regular exit from the player.
     */
    fun updatePlaybackPosition(positionMs: Long, isPlaying: Boolean = false) {
        if (positionMs >= 0L) lastPlaybackPositionMs = positionMs
        if (!isPlaying) return
        // The playback plays now, so a start that the resume dialog held back is
        // reported at the position the viewer actually watches from.
        val canSeek = pendingStartCanSeek ?: return
        pendingStartCanSeek = null
        playbackReporter.reportStart(positionMs, canSeek, _reportingSessionId.value)
    }

    override fun onCleared() {
        super.onCleared()
        clearOwnedSession()
    }

    /**
     * Releases the session of this view model.
     *
     * The view model clears itself through this path, so the cleanup of a view
     * model that is discarded is covered by the same code.
     */
    internal fun clearOwnedSession() {
        val positionMs = lastPlaybackPositionMs
        val ready = _uiState.value as? PlayerUiState.Ready
        val playbackId = ready?.playbackRequestId
        val shouldPersist = playbackId != null &&
            finalizingPlaybackId != playbackId &&
            finalizedPlaybackId != playbackId
        if (shouldPersist) {
            finalizingPlaybackId = playbackId
        }
        val sequence = if (shouldPersist) progressSequence.incrementAndGet() else 0L
        // The view model scope is cancelled right after this callback, so the persistence work
        // runs in the application scope whenever one is available.
        val scope = persistenceScope
        if (scope != null) {
            scope.launch {
                // The session id of this view model is passed, so a cleared view model
                // cannot stop a session that started after it.
                _reportingSessionId.value?.let { playbackReporter.stopSession(positionMs, it) }
                if (ready != null && shouldPersist) {
                    val stored = runCatching {
                        persistTelegramProgress(ready.item, positionMs, isEnded = false, sequence = sequence)
                    }
                    if (stored.isFailure) {
                        Log.w(PERF_TAG, "The final progress write failed")
                    }
                    finalizedPlaybackId = playbackId
                    finalizingPlaybackId = null
                }
            }
        } else {
            _reportingSessionId.value?.let { playbackReporter.stopSession(positionMs, it) }
        }
    }

    /**
     * Reports the start of the playback once the player is ready.
     *
     * A playback that waits for the resume answer has not started: the report is
     * kept until the playback plays (see [pendingStartCanSeek]).
     */
    fun onPlaybackReady(positionMs: Long, canSeek: Boolean, sessionId: Long?) {
        val pendingResume = (_uiState.value as? PlayerUiState.Ready)?.pendingResumePositionMs
        if (pendingResume != null && pendingResume > 0L) {
            pendingStartCanSeek = canSeek
        } else {
            playbackReporter.reportStart(positionMs, canSeek, sessionId)
        }
    }

    fun onResumeDialogHandled() {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        _uiState.value = ready.copy(pendingResumePositionMs = null)
    }

    suspend fun checkpointTelegramProgress(positionMs: Long) {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        val sequence = progressSequence.incrementAndGet()
        persistTelegramProgress(ready.item, positionMs, isEnded = false, sequence = sequence)
    }

    /**
     * Writes the local progress as soon as playback pauses or the app goes to the
     * background, without waiting for the periodic tick or the final exit.
     */
    fun checkpointProgressOnPause(positionMs: Long) {
        val ready = _uiState.value as? PlayerUiState.Ready ?: return
        val sequence = progressSequence.incrementAndGet()
        val scope = persistenceScope ?: viewModelScope
        scope.launch {
            val stored = runCatching {
                persistTelegramProgress(ready.item, positionMs, isEnded = false, sequence = sequence)
            }
            if (stored.isFailure) Log.w(PERF_TAG, "The pause progress write failed")
        }
    }

    /**
     * Writes the progress of a playback.
     *
     * The write uses the account the playback belongs to, so a late write of a
     * finished playback does not land in the account that signed in meanwhile.
     */
    private suspend fun persistTelegramProgress(
        item: TvItem,
        positionMs: Long,
        isEnded: Boolean,
        sequence: Long? = null
    ) {
        val writeSequence = sequence ?: progressSequence.incrementAndGet()
        val accountKey = playbackOwner?.accountKey
        progressWriteMutex.withLock {
            // A slower older write must never overwrite a newer checkpoint.
            if (writeSequence < progressWrittenSequence.get()) return@withLock
            val key = PersistedProgressKey(
                itemId = item.id,
                positionMs = positionMs,
                isEnded = isEnded,
                accountKey = accountKey
            )
            if (key == lastPersistedProgressKey) {
                progressWrittenSequence.set(maxOf(progressWrittenSequence.get(), writeSequence))
                return@withLock
            }
            persistPlaybackProgress(
                item = item,
                positionMs = positionMs,
                isEnded = isEnded,
                accountKey = accountKey,
                telegramProgressStore = telegramProgressStore
            )
            lastPersistedProgressKey = key
            progressWrittenSequence.set(writeSequence)
        }
    }

    /**
     * Records a playback in the watch history of the account that owns it.
     *
     * A failed write is logged; it must not take the playback down.
     */
    private suspend fun recordWatchHistory(item: TvItem) {
        val store = watchHistoryStore ?: return
        val stored = runCatching {
            store.recordWatch(item, accountKey = playbackOwner?.accountKey)
        }
        if (stored.isFailure) {
            Log.w(PERF_TAG, "The watch history write failed")
        }
    }
}

private data class PersistedProgressKey(
    val itemId: String,
    val positionMs: Long,
    val isEnded: Boolean,
    val accountKey: String?
)

/**
 * Reports the session the next film is about to replace.
 *
 * A top-level extension (not a member) so [PlayerViewModel] stays within the detekt
 * TooManyFunctions budget: it reads only the view model's public and internal surface.
 */
private fun PlayerViewModel.reportOutgoingPlaybackQuality() {
    val ready = uiState.value as? PlayerUiState.Ready ?: return
    val metrics = runCatching {
        technicalInfoProvider?.invoke(ready.playbackInfo, ready.resolverLatencyMs)
    }.getOrNull() ?: return
    reportPlaybackQuality(ready, metrics)
}

/**
 * Sends one quality report per reporting session.
 *
 * The guard keys on [PlayerUiState.Ready.qualitySessionId] because that is exactly what the
 * backend deduplicates on (`ON CONFLICT (device_id, session_id) DO NOTHING`): the first
 * report wins there, so a premature second one would silently discard the final numbers.
 */
internal class PlaybackQualityReporter(
    private val playbackRepository: PlaybackRepository
) {
    private var lastReportedSessionId: String? = null

    fun reset() {
        lastReportedSessionId = null
    }

    fun report(
        ready: PlayerUiState.Ready,
        metrics: PlaybackTechnicalInfo,
        owner: SessionIdentity?,
        scope: CoroutineScope
    ) {
        if (lastReportedSessionId == ready.qualitySessionId) return
        val sessionOwner = owner ?: return
        lastReportedSessionId = ready.qualitySessionId
        val v1 = buildPlaybackQualityV1(ready.qualitySessionId, metrics)
        val v2 = if (metrics.isPlaybackQualityV2Complete()) {
            buildPlaybackQualityV2(ready.qualitySessionId, metrics)
        } else {
            null
        }
        scope.launch {
            val version = playbackRepository.playbackQualityMetricsVersion(sessionOwner)
            val result = if (version >= 2 && v2 != null) {
                playbackRepository.reportPlaybackQualityV2(v2, sessionOwner)
            } else {
                // A v2 server also accepts the unchanged v1 report when a required
                // v2 counter (such as dropped frames) was not measured.
                playbackRepository.reportPlaybackQuality(v1, sessionOwner)
            }
            if (result.isFailure) Log.w("PlaybackPerf", "Playback quality report failed")
        }
    }
}
