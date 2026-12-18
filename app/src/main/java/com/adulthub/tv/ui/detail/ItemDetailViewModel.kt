package com.adulthub.tv.ui.detail

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.artworkUrlWithWidth
import com.adulthub.tv.data.api.withArtworkRefresh
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ItemFilter
import com.adulthub.tv.data.model.ShuffleContextMode
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPersonRole
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.ui.components.userFacingMessage
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ItemDetailUiState(
    val item: TvItem? = null,
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val similarItems: List<TvItem> = emptyList(),
    val isLoadingSimilar: Boolean = false,
    val isFavorite: Boolean = false,
    val isChangingHidden: Boolean = false,
    val hiddenError: String? = null,
    val artworkRevision: Long = 0L
)

sealed interface ItemDetailNavEvent {
    data class NavigateToPlayer(val itemId: String, val resume: Boolean? = null) : ItemDetailNavEvent
    data class NavigateToItemDetail(val itemId: String) : ItemDetailNavEvent
    data class NavigateToPersonDetail(val personId: String, val personName: String) : ItemDetailNavEvent
    data object NavigateBack : ItemDetailNavEvent
}

class ItemDetailViewModel(
    private val libraryRepository: LibraryRepository,
    private val clientManager: AdultHubClientManager,
    private val settingsDataStore: SettingsDataStore? = null,
    private val context: Application
) : ViewModel() {

    private val _uiState = MutableStateFlow(ItemDetailUiState())
    val uiState: StateFlow<ItemDetailUiState> = _uiState.asStateFlow()

    private val _navEvents = MutableSharedFlow<ItemDetailNavEvent>()
    val navEvents: SharedFlow<ItemDetailNavEvent> = _navEvents.asSharedFlow()

    private var currentItemId: String? = null
    private var randomNavigationInFlight = false
    private var loadJob: Job? = null
    private var similarJob: Job? = null

    fun loadDetails(itemId: String, refresh: Boolean = false) {
        if (!refresh && currentItemId == itemId && _uiState.value.item != null) return
        val sameItem = currentItemId == itemId && _uiState.value.item != null
        currentItemId = itemId
        loadJob?.cancel()
        similarJob?.cancel()
        val owner = clientManager.currentSessionIdentity()

        loadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = !sameItem,
                    errorMessage = null,
                    isLoadingSimilar = sameItem && it.isLoadingSimilar
                )
            }
            val itemResult = libraryRepository.getItemDetails(itemId)
            if (currentItemId != itemId || owner != clientManager.currentSessionIdentity()) return@launch
            val loadedItem = itemResult.getOrNull()
            _uiState.update { state ->
                itemResult.fold(
                    onSuccess = { item ->
                        state.copy(
                            item = item,
                            isFavorite = item.isFavorite,
                            isLoading = false,
                            errorMessage = null,
                            artworkRevision = if (refresh) state.artworkRevision + 1L else state.artworkRevision
                        )
                    },
                    onFailure = { error ->
                        if (state.item != null) {
                            // A failed background refresh keeps the already visible details.
                            state.copy(isLoading = false, errorMessage = null)
                        } else {
                            state.copy(
                                isLoading = false,
                                errorMessage = error.userFacingMessage(context, R.string.library_error_movie_details)
                            )
                        }
                    }
                )
            }
            if (loadedItem != null && !loadedItem.isTelegram) {
                loadSimilar(itemId, owner)
            }
        }
    }

    private fun loadSimilar(itemId: String, owner: com.adulthub.tv.data.api.SessionIdentity?) {
        similarJob?.cancel()
        similarJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingSimilar = true) }
            val similarResult = libraryRepository.getSimilarItems(itemId, limit = 12)
            // The screen may already show another item, or another account may be
            // active, when the answer arrives.
            if (currentItemId != itemId || owner != clientManager.currentSessionIdentity()) return@launch
            _uiState.update { state ->
                state.copy(
                    similarItems = similarResult.getOrDefault(emptyList()),
                    isLoadingSimilar = false
                )
            }
        }
    }

    fun toggleFavorite() {
        val currentItem = _uiState.value.item ?: return
        if (currentItem.isTelegram) return
        val newFavorite = !_uiState.value.isFavorite

        // Optimistic update
        _uiState.update { it.copy(isFavorite = newFavorite) }

        viewModelScope.launch {
            val result = libraryRepository.toggleFavorite(currentItem.id, newFavorite)
            if (result.isFailure) {
                // Revert on failure, but never the favorite flag of another item.
                _uiState.update { state ->
                    if (state.item?.id == currentItem.id) state.copy(isFavorite = !newFavorite) else state
                }
            }
        }
    }

    fun toggleHidden() {
        val state = _uiState.value
        val item = state.item ?: return
        if (item.isTelegram || state.isChangingHidden) return
        val hidden = !item.isHidden
        _uiState.update { it.copy(isChangingHidden = true, hiddenError = null) }
        viewModelScope.launch {
            val result = libraryRepository.setVideoHidden(item.id, hidden)
            _uiState.update { current ->
                if (current.item?.id != item.id) {
                    current.copy(isChangingHidden = false)
                } else {
                    current.copy(
                        item = if (result.isSuccess) current.item.copy(isHidden = hidden) else current.item,
                        isChangingHidden = false,
                        hiddenError = result.exceptionOrNull()?.userFacingMessage(context, R.string.library_hide_failed)
                    )
                }
            }
        }
    }

    fun toggleWatched() {
        val currentItem = _uiState.value.item ?: return
        val newPlayed = !currentItem.isPlayed

        // Optimistic update of the watched flag only, so a favorite toggled in the
        // meantime is not overwritten.
        _uiState.update { state ->
            val item = state.item
            if (item?.id == currentItem.id) state.copy(item = item.copy(isPlayed = newPlayed)) else state
        }

        viewModelScope.launch {
            val watchedStateId = if (currentItem.isTelegram) {
                currentItem.providerVideoId ?: currentItem.id
            } else {
                currentItem.id
            }
            val result = libraryRepository.markAsPlayed(watchedStateId, newPlayed)
            if (result.isFailure) {
                // Revert the flag instead of the whole item snapshot.
                _uiState.update { state ->
                    val item = state.item
                    if (item?.id == currentItem.id) {
                        state.copy(item = item.copy(isPlayed = currentItem.isPlayed))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun playMovie() {
        navigateToPlayer(resume = false)
    }

    fun resumeMovie() {
        navigateToPlayer(resume = true)
    }

    private fun navigateToPlayer(resume: Boolean) {
        val item = _uiState.value.item ?: return
        viewModelScope.launch {
            _navEvents.emit(ItemDetailNavEvent.NavigateToPlayer(item.id, resume))
        }
    }

    fun excludeTag(tag: String) {
        viewModelScope.launch {
            settingsDataStore?.excludeTag(tag)
        }
    }

    fun playRandomContextual(mode: ShuffleContextMode = ShuffleContextMode.DEFAULT) {
        if (randomNavigationInFlight) return
        randomNavigationInFlight = true
        val current = _uiState.value.item
        viewModelScope.launch {
            try {
                when (mode) {
                    ShuffleContextMode.DEFAULT -> navigateToRandom()

                    ShuffleContextMode.UNWATCHED -> {
                        val random = libraryRepository.getRandomItemFiltered(
                            excludeItemId = current?.id,
                            filters = setOf(ItemFilter.IS_UNPLAYED)
                        ).getOrNull()
                        if (random != null) {
                            _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(random.id))
                        } else {
                            navigateToRandom()
                        }
                    }

                    ShuffleContextMode.SAME_PERFORMER -> {
                        val actor = current?.people?.filter { it.type == "Actor" || it.type == null }?.shuffled()?.firstOrNull()
                        val actorUuid = actor?.let { runCatching { UUID.fromString(it.id) }.getOrNull() }
                        val random = if (actorUuid != null) {
                            libraryRepository.getRandomItemFiltered(
                                excludeItemId = current.id,
                                personIds = listOf(actorUuid)
                            ).getOrNull()
                        } else {
                            null
                        }
                        if (random != null) {
                            _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(random.id))
                        } else {
                            navigateToRandom()
                        }
                    }

                    ShuffleContextMode.SAME_CATEGORY -> {
                        val genre = current?.genres?.shuffled()?.firstOrNull()
                        val random = if (!genre.isNullOrBlank()) {
                            libraryRepository.getRandomItemFiltered(
                                excludeItemId = current.id,
                                genres = listOf(genre)
                            ).getOrNull()
                        } else {
                            null
                        }
                        if (random != null) {
                            _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(random.id))
                        } else {
                            navigateToRandom()
                        }
                    }
                }
            } finally {
                randomNavigationInFlight = false
            }
        }
    }

    fun playRandom() {
        if (randomNavigationInFlight) return
        randomNavigationInFlight = true
        viewModelScope.launch {
            try {
                navigateToRandom()
            } finally {
                randomNavigationInFlight = false
            }
        }
    }

    private suspend fun navigateToRandom() {
        val current = _uiState.value.item
        val random = libraryRepository.getRandomItem(excludeItemId = current?.id).getOrNull()
        if (random != null) {
            _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(random.id))
        } else {
            val candidate = _uiState.value.similarItems.shuffled().firstOrNull()
            if (candidate != null) {
                _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(candidate.id))
            }
        }
    }

    fun onSimilarMovieClicked(item: TvItem) {
        viewModelScope.launch {
            _navEvents.emit(ItemDetailNavEvent.NavigateToItemDetail(item.id))
        }
    }

    fun onCastPersonClicked(person: TvPersonRole) {
        viewModelScope.launch {
            _navEvents.emit(ItemDetailNavEvent.NavigateToPersonDetail(person.id, person.name))
        }
    }

    fun getBackdropImageUrl(item: TvItem): String {
        val base = clientManager.currentServerUrl?.trimEnd('/') ?: ""
        val revision = _uiState.value.artworkRevision
        if (!item.backdropUrl.isNullOrBlank()) {
            val backdrop = item.backdropUrl.trim()
            val url = if (backdrop.startsWith("http://", ignoreCase = true) || backdrop.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
                backdrop
            } else {
                "$base/${backdrop.trimStart('/')}"
            }
            return withArtworkRefresh(artworkUrlWithWidth(url, DETAIL_ARTWORK_WIDTH), revision)
        }
        if (!item.posterUrl.isNullOrBlank()) {
            val poster = item.posterUrl.trim()
            val url = if (poster.startsWith("http://", ignoreCase = true) || poster.startsWith("https://", ignoreCase = true) || base.isEmpty()) {
                poster
            } else {
                "$base/${poster.trimStart('/')}"
            }
            return withArtworkRefresh(artworkUrlWithWidth(url, DETAIL_ARTWORK_WIDTH), revision)
        }
        return if (base.isNotEmpty()) {
            withArtworkRefresh(
                artworkUrlWithWidth("$base/api/v1/artwork/video/${item.id}/backdrop", DETAIL_ARTWORK_WIDTH),
                revision
            )
        } else {
            ""
        }
    }

    fun getItemImageUrl(item: TvItem): String =
        withArtworkRefresh(clientManager.getItemImageUrl(item), _uiState.value.artworkRevision)

    private companion object {
        /** The detail hero fills the screen, so it asks for the largest derivative. */
        const val DETAIL_ARTWORK_WIDTH = 1280
    }

    fun getPersonImageUrl(personId: String): String = clientManager.getPersonImageUrl(personId, maxWidth = DETAIL_ARTWORK_WIDTH)
}
