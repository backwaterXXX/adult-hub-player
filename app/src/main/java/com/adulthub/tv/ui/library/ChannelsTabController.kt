package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.repository.ChannelCatalogPage
import com.adulthub.tv.data.repository.ChannelHistoryPage
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.resolver.VideoDto
import com.adulthub.tv.ui.components.userFacingMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns the Channels tab: the channel list, the paged video list of the selected channel,
 * the fallback to the category listing, and the channel filters and sort order.
 *
 * A duration filter or a duration sort is served by the catalogue endpoint, which selects
 * one channel by its identifier, filters and orders that whole selection and only then pages
 * it. The message history cannot do that: it walks the channel newest message first, so
 * filtering the fetched window would hide matching films behind messages that cannot match.
 */
internal class ChannelsTabController(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<LibraryUiState>,
    private val channelRepository: ChannelRepository,
    private val settingsDataStore: SettingsDataStore?,
    private val context: Application
) {

    private var channelVideosJob: Job? = null
    private var channelsJob: Job? = null
    private var channelsGeneration = 0L

    /** Bumped whenever the shown selection changes, so a delayed answer cannot be applied. */
    private var channelVideosGeneration = 0L

    fun cancel() {
        channelsGeneration += 1
        channelsJob?.cancel()
        channelsJob = null
        channelVideosGeneration += 1
        channelVideosJob?.cancel()
        channelVideosJob = null
    }

    fun refreshVisible() {
        val channel = uiState.value.channelsState.selectedChannel ?: return
        reloadChannelVideos(channel, reset = true)
    }

    fun loadChannels() {
        channelsJob?.cancel()
        val generation = ++channelsGeneration
        channelsJob = scope.launch {
            uiState.update { state ->
                state.copy(channelsState = state.channelsState.copy(isLoading = true, errorMessage = null))
            }
            val result = channelRepository.getCategories()
            if (generation != channelsGeneration) return@launch
            uiState.update { state ->
                val hidden = state.channelsState.hiddenChannelIds
                result.fold(
                    onSuccess = { channels ->
                        val visible = channels.filter { it.id !in hidden }
                        state.copy(
                            channelsState = state.channelsState.copy(
                                channels = visible,
                                isLoading = false
                            )
                        )
                    },
                    onFailure = { error ->
                        state.copy(
                            channelsState = state.channelsState.copy(
                                isLoading = false,
                                errorMessage = error.userFacingMessage(context, R.string.library_error_channels)
                            )
                        )
                    }
                )
            }
        }
    }

    fun hideCurrentChannel() {
        val currentChannel = uiState.value.channelsState.selectedChannel ?: return
        scope.launch {
            settingsDataStore?.hideChannel(currentChannel.id)
            selectChannel(null)
            loadChannels()
        }
    }

    fun setChannelDurationFilter(filter: DurationFilter) {
        applyChannelQueryChange(durationFilter = filter)
    }

    fun setChannelSortMode(mode: ChannelSortMode) {
        applyChannelQueryChange(sortMode = mode)
        scope.launch {
            settingsDataStore?.setChannelSortMode(mode)
        }
    }

    /**
     * Applies a new filter or order. A window the server selected cannot be re-used for the
     * next selection, so it is dropped and re-read; the plain newest-first history keeps
     * working from what it already fetched.
     */
    private fun applyChannelQueryChange(
        durationFilter: DurationFilter = uiState.value.channelsState.durationFilter,
        sortMode: ChannelSortMode = uiState.value.channelsState.sortMode
    ) {
        val channelsState = uiState.value.channelsState
        val channel = channelsState.selectedChannel
        val serverOrdered = usesServerOrderedSelection(durationFilter, sortMode)
        val restartsSelection = serverOrdered != channelsState.serverOrderedVideos ||
            serverOrdered ||
            channel == null
        channelVideosGeneration += 1
        channelVideosJob?.cancel()
        channelVideosJob = null

        uiState.update { state ->
            val cs = state.channelsState
            if (!restartsSelection) {
                state.copy(
                    channelsState = cs.copy(
                        durationFilter = durationFilter,
                        sortMode = sortMode,
                        channelVideos = applyChannelFilters(cs.rawChannelVideos, durationFilter, cs.excludedTags, sortMode)
                    )
                )
            } else {
                state.copy(channelsState = cs.channelSelectionCleared(durationFilter, sortMode, serverOrdered))
            }
        }

        if (channel != null) reloadChannelVideos(channel, reset = true)
    }

    /** Re-filters a server-ordered window after the tag exclusions changed, keeping its order. */
    fun onChannelExcludedTagsChanged(excludedTags: Set<String>) {
        val channelsState = uiState.value.channelsState
        val channel = channelsState.selectedChannel
        if (!channelsState.serverOrderedVideos) {
            uiState.update { state ->
                state.copy(
                    channelsState = state.channelsState.copy(
                        excludedTags = excludedTags,
                        channelVideos = applyChannelFilters(
                            state.channelsState.rawChannelVideos,
                            state.channelsState.durationFilter,
                            excludedTags,
                            state.channelsState.sortMode
                        )
                    )
                )
            }
            return
        }
        uiState.update { state ->
            val cs = state.channelsState
            state.copy(
                channelsState = cs.copy(
                    excludedTags = excludedTags,
                    channelVideos = filterChannelVideos(cs.rawChannelVideos, cs.durationFilter, excludedTags)
                )
            )
        }
        // A page that the exclusions emptied still has unread pages behind it.
        val visible = uiState.value.channelsState.channelVideos
        if (visible.isEmpty() && channelsState.hasMoreVideos) {
            reloadChannelVideos(channel ?: return, reset = false)
        }
    }

    /**
     * Takes the order over from the persisted setting. The stored mode is the one that is
     * shown, so the window is rebuilt the same way an on-device change rebuilds it.
     */
    fun onChannelSortModeChanged(mode: ChannelSortMode) {
        if (uiState.value.channelsState.sortMode == mode) return
        applyChannelQueryChange(sortMode = mode)
    }

    fun selectChannel(channel: TvChannel?) {
        channelVideosJob?.cancel()
        channelVideosGeneration += 1
        uiState.update { state ->
            val cs = state.channelsState
            val serverOrdered = channel != null && usesServerOrderedSelection(cs.durationFilter, cs.sortMode)
            state.copy(
                channelsState = cs.channelSelectionCleared(cs.durationFilter, cs.sortMode, serverOrdered).copy(
                    selectedChannel = channel,
                    lastSelectedChannelId = channel?.id ?: cs.lastSelectedChannelId
                )
            )
        }
        channel?.let { reloadChannelVideos(it, reset = true) }
    }

    fun retrySelectedChannelVideos() {
        val channelsState = uiState.value.channelsState
        val channel = channelsState.selectedChannel ?: return
        val isFirstPage = channelsState.channelVideos.isEmpty()
        if (isFirstPage) {
            channelRepository.invalidateChannelHistory(channel.id)
        }
        reloadChannelVideos(channel, reset = isFirstPage)
    }

    fun loadMoreChannelVideos() {
        val channelsState = uiState.value.channelsState
        val channel = channelsState.selectedChannel ?: return
        if (!channelsState.hasMoreVideos || channelsState.isLoadingMoreVideos || channelsState.isLoadingVideos || channelVideosJob?.isActive == true) return
        reloadChannelVideos(channel, reset = false)
    }

    private fun usesServerOrderedSelection(filter: DurationFilter, mode: ChannelSortMode): Boolean =
        filter != DurationFilter.ALL || mode != ChannelSortMode.LATEST

    private fun ChannelsTabState.channelSelectionCleared(
        durationFilter: DurationFilter,
        sortMode: ChannelSortMode,
        serverOrdered: Boolean
    ): ChannelsTabState = copy(
        durationFilter = durationFilter,
        sortMode = sortMode,
        rawChannelVideos = emptyList(),
        channelVideos = emptyList(),
        channelVideosError = null,
        isLoadingVideos = false,
        isLoadingMoreVideos = false,
        hasMoreVideos = false,
        nextOffsetId = null,
        nextCatalogOffset = null,
        serverOrderedVideos = serverOrdered,
        totalMessageCount = 0
    )

    private fun reloadChannelVideos(channel: TvChannel, reset: Boolean, autoFetchEmptyAttempts: Int = 0) {
        if (uiState.value.channelsState.serverOrderedVideos) {
            loadCatalogPage(channel, reset, autoFetchEmptyAttempts)
        } else {
            loadHistoryPage(channel, reset, autoFetchEmptyAttempts)
        }
    }

    /** Adds a page the server selected and ordered. */
    private fun loadCatalogPage(channel: TvChannel, reset: Boolean, autoFetchEmptyAttempts: Int) {
        val channelsState = uiState.value.channelsState
        if (!reset && (hasPagePending(channelsState) || channelsState.isLoadingVideos)) return
        if (reset) channelVideosJob?.cancel()

        val generation = ++channelVideosGeneration
        channelVideosJob = scope.launch {
            uiState.update { state -> state.withChannelVideosLoading(channel, reset) }
            val snapshot = uiState.value.channelsState
            if (snapshot.selectedChannel?.id != channel.id) return@launch

            val requestedOffset = if (reset) 0 else snapshot.nextCatalogOffset ?: 0
            val pageResult = requestCatalogPage(channel.id, snapshot, requestedOffset)
            if (generation != channelVideosGeneration) return@launch

            if (pageResult.isFailure && reset) {
                channelVideosJob = null
                fallBackToHistory(channel, autoFetchEmptyAttempts)
                return@launch
            }
            applyCatalogPage(channel, pageResult, requestedOffset, reset, generation, autoFetchEmptyAttempts)
        }
    }

    /** The newest request wins here, so a second page waits for the one on the wire. */
    private fun hasPagePending(state: ChannelsTabState): Boolean =
        !state.hasMoreVideos || state.isLoadingMoreVideos || channelVideosJob?.isActive == true

    private suspend fun requestCatalogPage(
        channelId: String,
        snapshot: ChannelsTabState,
        requestedOffset: Int
    ): Result<ChannelCatalogPage> {
        val (windowMin, windowMax) = channelDurationWindowSeconds(snapshot.durationFilter)
        // A shortest-first list has nothing to say about films whose length is unknown, and the
        // server would rank them above every film it does know.
        val minSeconds = if (snapshot.sortMode == ChannelSortMode.SHORTEST) {
            (windowMin ?: 0).coerceAtLeast(1)
        } else {
            windowMin
        }
        return channelRepository.getChannelCatalogPage(
            channelId = channelId,
            offset = requestedOffset,
            limit = CHANNEL_CATALOG_PAGE_SIZE,
            sort = snapshot.sortMode.catalogSort,
            direction = snapshot.sortMode.catalogDirection,
            minDurationSeconds = minSeconds,
            maxDurationSeconds = windowMax
        )
    }

    /**
     * The catalogue cannot answer, so the newest-first history serves the channel with the
     * filters applied to its window, exactly as it did before.
     */
    private fun fallBackToHistory(channel: TvChannel, autoFetchEmptyAttempts: Int) {
        uiState.update { state ->
            if (state.channelsState.selectedChannel?.id != channel.id) return@update state
            state.copy(
                channelsState = state.channelsState.copy(
                    serverOrderedVideos = false,
                    nextCatalogOffset = null,
                    hasMoreVideos = false,
                    nextOffsetId = null
                )
            )
        }
        loadHistoryPage(channel, reset = true, autoFetchEmptyAttempts = autoFetchEmptyAttempts)
    }

    private fun applyCatalogPage(
        channel: TvChannel,
        pageResult: Result<ChannelCatalogPage>,
        requestedOffset: Int,
        reset: Boolean,
        generation: Long,
        autoFetchEmptyAttempts: Int
    ) {
        var shouldAutoFetch = false
        uiState.update { state ->
            if (generation != channelVideosGeneration) return@update state
            if (state.channelsState.selectedChannel?.id != channel.id) return@update state
            pageResult.fold(
                onSuccess = { page -> state.withCatalogPage(page, requestedOffset, reset, autoFetchEmptyAttempts) { shouldAutoFetch = true } },
                onFailure = { error -> state.withCatalogPageFailure(error, reset) }
            )
        }
        if (shouldAutoFetch) {
            channelVideosJob = null
            loadCatalogPage(channel, reset = false, autoFetchEmptyAttempts = autoFetchEmptyAttempts + 1)
        }
    }

    private fun LibraryUiState.withCatalogPage(
        page: ChannelCatalogPage,
        requestedOffset: Int,
        reset: Boolean,
        autoFetchEmptyAttempts: Int,
        onNeedsMore: () -> Unit
    ): LibraryUiState {
        val combined = if (reset) page.videos else channelsState.rawChannelVideos + page.videos
        val distinct = combined.distinctBy { it.providerVideoId.ifBlank { it.id } }
        val filtered = filterChannelVideos(distinct, channelsState.durationFilter, channelsState.excludedTags)
        // Paging advances by the records the server returned, never by the ones kept.
        val hasMore = page.hasMore && page.fetchedCount > 0
        if (filtered.isEmpty() && hasMore && autoFetchEmptyAttempts < MAX_EMPTY_PAGE_REFILLS) {
            onNeedsMore()
        }
        return copy(
            channelsState = channelsState.copy(
                rawChannelVideos = distinct,
                channelVideos = filtered,
                isLoadingVideos = false,
                isLoadingMoreVideos = false,
                channelVideosError = null,
                hasMoreVideos = hasMore,
                nextOffsetId = null,
                nextCatalogOffset = if (hasMore) requestedOffset + page.fetchedCount else null,
                serverOrderedVideos = true,
                totalMessageCount = page.totalCount
            )
        )
    }

    /** Only a later page can end here: a failed first page falls back to the history. */
    private fun LibraryUiState.withCatalogPageFailure(error: Throwable, reset: Boolean): LibraryUiState = copy(
        channelsState = channelsState.copy(
            isLoadingVideos = false,
            isLoadingMoreVideos = false,
            channelVideosError = error.userFacingMessage(
                context,
                if (reset) R.string.library_error_channel_videos else R.string.library_error_more_channel_videos
            )
        )
    )

    private fun loadHistoryPage(channel: TvChannel, reset: Boolean = true, autoFetchEmptyAttempts: Int = 0) {
        if (!reset && hasPagePending(uiState.value.channelsState)) return
        if (reset) channelVideosJob?.cancel()

        val generation = ++channelVideosGeneration
        channelVideosJob = scope.launch {
            uiState.update { state -> state.withChannelVideosLoading(channel, reset) }

            val currentOffset = if (reset) null else uiState.value.channelsState.nextOffsetId
            val historyResult = channelRepository.getChannelHistory(
                channelId = channel.id,
                offsetId = currentOffset,
                limit = CHANNEL_HISTORY_PAGE_SIZE
            )
            if (generation != channelVideosGeneration) return@launch

            // The fallback is a network call, so it is resolved before the state update:
            // update{} re-runs its whole lambda whenever another writer wins the
            // compare-and-set, which would repeat the request.
            val fallbackResult = historyResult.exceptionOrNull()
                ?.takeIf { reset && uiState.value.channelsState.selectedChannel?.id == channel.id }
                ?.let { channelRepository.getCategoryVideos(channelId = channel.id) }
            if (generation != channelVideosGeneration) return@launch

            applyHistoryPage(channel, historyResult, fallbackResult, currentOffset, reset, generation, autoFetchEmptyAttempts)
        }
    }

    private fun applyHistoryPage(
        channel: TvChannel,
        historyResult: Result<ChannelHistoryPage>,
        fallbackResult: Result<List<VideoDto>>?,
        currentOffset: Long?,
        reset: Boolean,
        generation: Long,
        autoFetchEmptyAttempts: Int
    ) {
        var shouldAutoFetch = false
        uiState.update { state ->
            if (generation != channelVideosGeneration) return@update state
            if (state.channelsState.selectedChannel?.id != channel.id) return@update state
            historyResult.fold(
                onSuccess = { page -> state.withHistoryPage(page, reset, currentOffset, autoFetchEmptyAttempts) { shouldAutoFetch = true } },
                onFailure = { error -> state.withHistoryFailure(error, reset, fallbackResult) }
            )
        }
        if (shouldAutoFetch) {
            channelVideosJob = null
            loadHistoryPage(channel, reset = false, autoFetchEmptyAttempts = autoFetchEmptyAttempts + 1)
        }
    }

    private fun LibraryUiState.withChannelVideosLoading(channel: TvChannel, reset: Boolean): LibraryUiState {
        if (channelsState.selectedChannel?.id != channel.id) return this
        return copy(
            channelsState = channelsState.copy(
                isLoadingVideos = reset,
                isLoadingMoreVideos = !reset,
                channelVideosError = if (reset) null else channelsState.channelVideosError
            )
        )
    }

    /**
     * Adds a history page. [onNeedsMore] is called when the page produced no visible
     * videos but more pages exist, so the caller can request the next one.
     */
    private fun LibraryUiState.withHistoryPage(
        page: ChannelHistoryPage,
        reset: Boolean,
        currentOffset: Long?,
        autoFetchEmptyAttempts: Int,
        onNeedsMore: () -> Unit
    ): LibraryUiState {
        val combined = if (reset) {
            page.videos.distinctBy { it.providerVideoId.ifBlank { it.id } }
        } else {
            (channelsState.rawChannelVideos + page.videos).distinctBy { it.providerVideoId.ifBlank { it.id } }
        }
        val filtered = applyChannelFilters(
            combined,
            channelsState.durationFilter,
            channelsState.excludedTags,
            channelsState.sortMode
        )
        val hasMore = page.hasMore && page.nextOffsetId != null && page.nextOffsetId != currentOffset
        if (filtered.isEmpty() && hasMore && autoFetchEmptyAttempts < MAX_EMPTY_PAGE_REFILLS) {
            onNeedsMore()
        }
        return copy(
            channelsState = channelsState.copy(
                rawChannelVideos = combined,
                channelVideos = filtered,
                isLoadingVideos = false,
                isLoadingMoreVideos = false,
                channelVideosError = null,
                hasMoreVideos = hasMore,
                nextOffsetId = page.nextOffsetId,
                nextCatalogOffset = null,
                serverOrderedVideos = false,
                totalMessageCount = page.messageCount
            )
        )
    }

    /**
     * A failed first page falls back to the category listing when that listing was
     * fetched. Later pages only report the error.
     */
    private fun LibraryUiState.withHistoryFailure(
        error: Throwable,
        reset: Boolean,
        fallbackResult: Result<List<VideoDto>>?
    ): LibraryUiState {
        if (!reset) {
            return copy(
                channelsState = channelsState.copy(
                    isLoadingMoreVideos = false,
                    channelVideosError = error.userFacingMessage(context, R.string.library_error_more_channel_videos)
                )
            )
        }
        if (fallbackResult == null) {
            return copy(
                channelsState = channelsState.copy(
                    isLoadingVideos = false,
                    isLoadingMoreVideos = false,
                    channelVideosError = error.userFacingMessage(context, R.string.library_error_channel_videos)
                )
            )
        }
        return fallbackResult.fold(
            onSuccess = { fallbackVideos -> withFallbackVideos(fallbackVideos) },
            onFailure = { fallbackError -> withFallbackFailure(fallbackError) }
        )
    }

    private fun LibraryUiState.withFallbackVideos(fallbackVideos: List<VideoDto>): LibraryUiState {
        val distinct = fallbackVideos.distinctBy { it.providerVideoId.ifBlank { it.id } }
        val sortedFallback = applyChannelFilters(
            distinct,
            channelsState.durationFilter,
            channelsState.excludedTags,
            channelsState.sortMode
        )
        return copy(
            channelsState = channelsState.copy(
                rawChannelVideos = distinct,
                channelVideos = sortedFallback,
                isLoadingVideos = false,
                isLoadingMoreVideos = false,
                channelVideosError = null,
                hasMoreVideos = false,
                nextOffsetId = null,
                nextCatalogOffset = null,
                serverOrderedVideos = false,
                totalMessageCount = distinct.size
            )
        )
    }

    private fun LibraryUiState.withFallbackFailure(fallbackError: Throwable): LibraryUiState = copy(
        channelsState = channelsState.copy(
            rawChannelVideos = emptyList(),
            channelVideos = emptyList(),
            isLoadingVideos = false,
            isLoadingMoreVideos = false,
            channelVideosError = fallbackError.userFacingMessage(context, R.string.library_error_channel_videos),
            hasMoreVideos = false,
            nextOffsetId = null,
            nextCatalogOffset = null,
            serverOrderedVideos = false
        )
    )
}

private const val CHANNEL_HISTORY_PAGE_SIZE = 40

/** The catalogue endpoint caps a page at 100 records; the widest page means the fewest round trips. */
private const val CHANNEL_CATALOG_PAGE_SIZE = 100

/** A page that the filters emptied is refilled automatically this many times. */
private const val MAX_EMPTY_PAGE_REFILLS = 3
