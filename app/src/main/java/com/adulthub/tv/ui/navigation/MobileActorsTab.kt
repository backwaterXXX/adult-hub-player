package com.adulthub.tv.ui.navigation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adulthub.tv.R
import com.adulthub.tv.data.model.ChannelSortMode
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.data.model.SortOrder
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvStudio
import com.adulthub.tv.ui.library.AllItemsTabState
import com.adulthub.tv.ui.library.ChannelsTabState
import com.adulthub.tv.ui.library.LibraryTab
import com.adulthub.tv.ui.library.LibraryViewModel
import com.adulthub.tv.ui.theme.NeonPink

@Composable
internal fun MobileActorsTab(
    vm: LibraryViewModel,
    actorsState: com.adulthub.tv.ui.library.ActorsTabState,
    onPerson: (String, String) -> Unit
) {
    Column {
        OutlinedTextField(actorsState.searchQuery, vm::setActorSearchQuery, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.mobile_find_performer)) }, singleLine = true)
        LazyRow {
            item {
                FilterChip(selected = actorsState.onlyWithPhoto, onClick = vm::toggleOnlyWithPhoto, label = { Text(stringResource(R.string.mobile_photo_only)) })
                FilterChip(selected = actorsState.selectedLetter == null, onClick = { vm.selectAlphabetLetter(null) }, label = { Text(stringResource(R.string.mobile_all)) })
            }
            items(('A'..'Z').toList()) { letter -> FilterChip(selected = actorsState.selectedLetter == letter, onClick = { vm.selectAlphabetLetter(letter) }, label = { Text(letter.toString()) }) }
        }
        MobileError(actorsState.errorMessage)
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(actorsState.filteredPersons, key = { it.id }) { person ->
                MobileMediaPosterCard(person.name, vm.getPersonImageUrl(person)) { onPerson(person.id, person.name) }
            }
            item { if (actorsState.hasMore) TextButton(onClick = vm::loadMoreActors) { Text(stringResource(R.string.mobile_load_more)) } }
        }
    }
}
