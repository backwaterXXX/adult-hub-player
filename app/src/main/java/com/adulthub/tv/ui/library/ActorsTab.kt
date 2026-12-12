package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.PersonCard
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.components.TvTextField
import com.adulthub.tv.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged

/** Compact icon toggle used on the actors search row. */
@Composable
private fun ActorIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    if (selected) {
        TvPrimaryButton(onClick = onClick, modifier = Modifier.height(36.dp)) {
            Icon(imageVector = icon, contentDescription = contentDescription, modifier = Modifier.size(18.dp))
        }
    } else {
        TvSecondaryButton(onClick = onClick, modifier = Modifier.height(36.dp)) {
            Icon(imageVector = icon, contentDescription = contentDescription, modifier = Modifier.size(18.dp))
        }
    }
}

/** Cycles the performer sort order and shows the active mode next to the icon. */
@Composable
private fun ActorSortButton(sortMode: ActorSort, onClick: (ActorSort) -> Unit) {
    TvSecondaryButton(onClick = { onClick(sortMode.next) }, modifier = Modifier.height(36.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Sort,
                contentDescription = stringResource(R.string.library_cd_sort),
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(
                    when (sortMode) {
                        ActorSort.NAME_ASC -> R.string.library_sort_az
                        ActorSort.NAME_DESC -> R.string.library_sort_za
                        ActorSort.VIDEO_COUNT -> R.string.library_sort_videos
                        ActorSort.PHOTO_COUNT -> R.string.library_sort_photos
                    }
                ),
                fontSize = 12.sp
            )
        }
    }
}

/** The ALL and A-Z letter filter chips. */
@Composable
private fun ActorAlphabetRow(selectedLetter: Char?, onSelectLetter: (Char?) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            item {
                ActorLetterChip(
                    label = stringResource(R.string.library_letter_all),
                    selected = selectedLetter == null,
                    onClick = { onSelectLetter(null) }
                )
            }
            items(('A'..'Z').toList()) { letter ->
                ActorLetterChip(
                    label = letter.toString(),
                    selected = selectedLetter == letter,
                    onClick = { onSelectLetter(letter) }
                )
            }
        }
    }
}

@Composable
private fun ActorLetterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        TvPrimaryButton(onClick = onClick, modifier = Modifier.height(34.dp)) {
            Text(text = label, fontSize = 12.sp)
        }
    } else {
        TvSecondaryButton(onClick = onClick, modifier = Modifier.height(34.dp)) {
            Text(text = label, fontSize = 12.sp)
        }
    }
}

@Composable
fun ActorsTab(
    state: ActorsTabState,
    onPersonClick: (TvPerson) -> Unit,
    onSelectLetter: (Char?) -> Unit,
    onToggleOnlyWithPhoto: () -> Unit,
    onSetSort: (ActorSort) -> Unit,
    onToggleFiltersVisible: () -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    getImageUrl: (TvPerson) -> String,
    onSearchQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val alphabet = ('A'..'Z').toList()
    val gridState = rememberLazyGridState()
    val focusRequesterMap = remember { mutableMapOf<String, FocusRequester>() }
    // Stale requesters of a reset list would otherwise stay in the map forever.
    LaunchedEffect(state.allPersons) { focusRequesterMap.clear() }

    LaunchedEffect(state.lastSelectedPersonId) {
        val targetId = state.lastSelectedPersonId ?: return@LaunchedEffect
        val index = state.filteredPersons.indexOfFirst { it.id == targetId }
        if (index >= 0) {
            gridState.scrollToItem(index)
            delay(150L)
            runCatching {
                focusRequesterMap[targetId]?.requestFocus()
            }
        }
    }

    LaunchedEffect(state.selectedLetter, state.searchQuery) {
        gridState.scrollToItem(0)
    }

    LaunchedEffect(gridState, state.filteredPersons.size, state.hasMore, state.errorMessage) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .distinctUntilChanged()
            .collect { lastVisibleIndex ->
                if (
                    lastVisibleIndex != null &&
                    state.filteredPersons.isNotEmpty() &&
                    lastVisibleIndex >= state.filteredPersons.lastIndex - 8 &&
                    state.hasMore &&
                    state.errorMessage == null &&
                    !state.isLoadingMore
                ) {
                    onLoadMore()
                }
            }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 48.dp)
    ) {
        // Search stays short; the row's tail carries the photo filter, the
        // alphabet filter toggle and the sort cycler.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TvTextField(
                value = state.searchQuery,
                onValueChange = onSearchQueryChange,
                label = stringResource(R.string.library_find_a_performer),
                hint = stringResource(R.string.library_performer_name_hint),
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            ActorIconButton(
                icon = Icons.Rounded.PhotoCamera,
                contentDescription = stringResource(R.string.library_cd_photo_only),
                selected = state.onlyWithPhoto,
                onClick = onToggleOnlyWithPhoto
            )
            Spacer(modifier = Modifier.width(6.dp))
            ActorIconButton(
                icon = Icons.Rounded.Tune,
                contentDescription = stringResource(R.string.library_cd_filters),
                selected = state.filtersVisible,
                onClick = onToggleFiltersVisible
            )
            Spacer(modifier = Modifier.width(6.dp))
            ActorSortButton(sortMode = state.sortMode, onClick = onSetSort)
        }
        // Controls: Alphabet chips (hidden when the filter toggle collapses them)
        if (state.filtersVisible) {
            ActorAlphabetRow(selectedLetter = state.selectedLetter, onSelectLetter = onSelectLetter)
        }

        // Subtitle / count
        Text(
            text = pluralStringResource(
                R.plurals.library_showing_performers,
                state.totalCount,
                state.filteredPersons.size,
                state.totalCount
            ),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        when {
            state.isLoading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(message = stringResource(R.string.library_loading_actors))
                }
            }

            state.errorMessage != null && state.allPersons.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    ErrorMessage(
                        message = state.errorMessage,
                        onRetry = onRetry,
                        modifier = Modifier.fillMaxWidth(0.5f)
                    )
                }
            }

            state.isEmpty -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.library_no_performers_matching_filter),
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextSecondary
                    )
                }
            }

            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(6),
                    state = gridState,
                    contentPadding = PaddingValues(top = 8.dp, bottom = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize().focusRestorer()
                ) {
                    items(
                        items = state.filteredPersons,
                        key = { it.id }
                    ) { person ->
                        val requester = remember(person.id) {
                            focusRequesterMap.getOrPut(person.id) { FocusRequester() }
                        }
                        PersonCard(
                            person = person,
                            imageUrl = getImageUrl(person),
                            onClick = { onPersonClick(person) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(requester)
                        )
                    }
                    if (state.isLoadingMore) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                LoadingIndicator(message = stringResource(R.string.library_loading_more_actors))
                            }
                        }
                    }
                    if (state.errorMessage != null && state.allPersons.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = state.errorMessage,
                                    color = TextSecondary
                                )
                                TvSecondaryButton(onClick = onLoadMore) {
                                    Text(text = stringResource(R.string.action_retry))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
