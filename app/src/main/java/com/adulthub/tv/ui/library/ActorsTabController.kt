package com.adulthub.tv.ui.library

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.TvPersonPage
import com.adulthub.tv.diagnostics.AppLog
import com.adulthub.tv.ui.components.userFacingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns the Actors tab: the paged person list, the letter and photo filters, and the
 * debounced server search.
 */
internal class ActorsTabController(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<LibraryUiState>,
    private val personRepository: PersonRepository,
    private val context: Application
) {

    private var actorsLoadJob: Job? = null
    private var actorSearchJob: Job? = null

    /** Guards against a cancelled load leaving the tab in its loading state for good. */
    private var actorsLoadGeneration = 0

    fun loadActors(reset: Boolean = true) {
        val current = uiState.value.actorsState
        if (!reset && (!current.hasMore || current.isLoadingMore || actorsLoadJob?.isActive == true)) return
        if (reset) actorsLoadJob?.cancel()
        val generation = ++actorsLoadGeneration
        actorsLoadJob = scope.launch {
            uiState.update { state -> state.withActorsLoading(reset) }
            val requestState = uiState.value.actorsState
            val startIndex = if (reset) 0 else requestState.allPersons.size
            val pageSize = 100
            val result = try {
                personRepository.getPersonsPage(
                    startIndex = startIndex,
                    limit = pageSize,
                    searchTerm = requestState.searchQuery.takeIf(String::isNotBlank),
                    nameStartsWith = requestState.selectedLetter?.toString(),
                    photoOnly = requestState.onlyWithPhoto,
                    sort = requestState.sortMode.apiSort,
                    direction = requestState.sortMode.apiDirection
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // A throwable escaping here used to strand the tab on its spinner.
                AppLog.e(ACTORS_TAG, "Actor page failed: ${error.javaClass.simpleName}: ${error.message}")
                Result.failure(error)
            }
            if (generation != actorsLoadGeneration) return@launch
            uiState.update { state -> state.withActorsResult(result, reset, startIndex) }
        }
    }

    fun cancel() {
        actorsLoadGeneration += 1
        actorsLoadJob?.cancel()
        actorsLoadJob = null
        actorSearchJob?.cancel()
        actorSearchJob = null
    }

    fun refreshVisible() {
        if (uiState.value.actorsState.allPersons.isNotEmpty()) loadActors(reset = true)
    }

    fun loadMoreActors() = loadActors(reset = false)

    fun selectAlphabetLetter(letter: Char?) {
        uiState.update { state ->
            val updatedLetter = if (state.actorsState.selectedLetter == letter) null else letter
            val filtered = filterActors(state.actorsState.allPersons, updatedLetter, state.actorsState.onlyWithPhoto, state.actorsState.searchQuery)
            state.copy(
                actorsState = state.actorsState.copy(
                    selectedLetter = updatedLetter,
                    filteredPersons = filtered
                )
            )
        }
        loadActors(reset = true)
    }

    fun toggleOnlyWithPhoto() {
        uiState.update { state ->
            val newOnly = !state.actorsState.onlyWithPhoto
            val filtered = filterActors(state.actorsState.allPersons, state.actorsState.selectedLetter, newOnly, state.actorsState.searchQuery)
            state.copy(
                actorsState = state.actorsState.copy(
                    onlyWithPhoto = newOnly,
                    filteredPersons = filtered
                )
            )
        }
        // The photo filter runs server side so every page honours it, not just the loaded ones.
        loadActors(reset = true)
    }

    fun setActorSort(mode: ActorSort) {
        uiState.update { state ->
            state.copy(actorsState = state.actorsState.copy(sortMode = mode))
        }
        loadActors(reset = true)
    }

    fun toggleActorFiltersVisible() {
        uiState.update { state ->
            state.copy(
                actorsState = state.actorsState.copy(
                    filtersVisible = !state.actorsState.filtersVisible
                )
            )
        }
    }

    fun setActorSearchQuery(query: String) {
        uiState.update { state ->
            val filtered = filterActors(state.actorsState.allPersons, state.actorsState.selectedLetter, state.actorsState.onlyWithPhoto, query)
            state.copy(
                actorsState = state.actorsState.copy(
                    searchQuery = query,
                    filteredPersons = filtered
                )
            )
        }
        // The query is a server side filter, so one request per keystroke would cancel the
        // previous page for a result that is already obsolete.
        actorSearchJob?.cancel()
        actorSearchJob = scope.launch {
            delay(ACTOR_SEARCH_DEBOUNCE_MS)
            loadActors(reset = true)
        }
    }

    private fun LibraryUiState.withActorsLoading(reset: Boolean): LibraryUiState = copy(
        actorsState = actorsState.copy(
            isLoading = reset,
            isLoadingMore = !reset,
            errorMessage = null,
            allPersons = if (reset) emptyList() else actorsState.allPersons,
            filteredPersons = if (reset) emptyList() else actorsState.filteredPersons,
            hasMore = if (reset) true else actorsState.hasMore,
            totalCount = if (reset) 0 else actorsState.totalCount
        )
    )

    private fun LibraryUiState.withActorsResult(
        result: Result<TvPersonPage>,
        reset: Boolean,
        startIndex: Int
    ): LibraryUiState {
        val actors = actorsState
        return result.fold(
            onSuccess = { page ->
                // Pages arrive in the server's sort order (name, video count or photo
                // count); a local re-sort here would flatten every non-name sort.
                val combined = (if (reset) emptyList() else actors.allPersons)
                    .plus(page.persons)
                    .distinctBy(TvPerson::id)
                val filtered = filterActors(
                    combined,
                    actors.selectedLetter,
                    actors.onlyWithPhoto,
                    actors.searchQuery
                )
                copy(
                    actorsState = actors.copy(
                        allPersons = combined,
                        filteredPersons = filtered,
                        totalCount = page.totalRecordCount,
                        isLoading = false,
                        isLoadingMore = false,
                        hasMore = startIndex + page.persons.size < page.totalRecordCount,
                        errorMessage = null
                    )
                )
            },
            onFailure = { error ->
                copy(
                    actorsState = actors.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        errorMessage = error.userFacingMessage(context, R.string.library_error_actors)
                    )
                )
            }
        )
    }

    private companion object {
        const val ACTOR_SEARCH_DEBOUNCE_MS = 300L
        const val ACTORS_TAG = "ActorsTab"
    }
}
