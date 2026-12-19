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
fun MobileLibraryScreen(
    vm: LibraryViewModel,
    initialCategoryId: String?,
    onItem: (String) -> Unit,
    onPlay: (String) -> Unit,
    onPerson: (String, String) -> Unit,
    isCurrentDestination: Boolean = true
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    var hasBeenCurrentDestination by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isCurrentDestination) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) vm.refreshVisible()
            hasBeenCurrentDestination = true
        }
    }
    // The tab lives in the view model only: it is restored from the SavedStateHandle after
    // process death, and the saved per-tab focus item is written for the tab that is shown.
    val tab = state.selectedTab
    LaunchedEffect(initialCategoryId) { if (!initialCategoryId.isNullOrBlank()) vm.openCategory(initialCategoryId) }
    MobilePage(stringResource(R.string.nav_library), horizontalPadding = 12.dp, verticalPadding = 6.dp, contentGap = 4.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.widthIn(min = maxWidth).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LibraryTab.entries.forEach { option ->
                    TextButton(onClick = { vm.selectTab(option) }) {
                        Text(stringResource(option.titleRes), color = if (option == tab) NeonPink else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        when (tab) {
            LibraryTab.ALL -> MobileAllItemsTab(vm = vm, allState = state.allState, onItem = onItem, onPlay = onPlay)
            LibraryTab.RANDOM -> MobileRandomTab(vm = vm, randomState = state.randomState, onItem = onItem, onPlay = onPlay)
            LibraryTab.CATEGORIES -> MobileCategoriesTab(vm = vm, categoriesState = state.categoriesState, onItem = onItem)
            LibraryTab.ACTORS -> MobileActorsTab(vm = vm, actorsState = state.actorsState, onPerson = onPerson)
            LibraryTab.STUDIOS -> MobileStudiosTab(vm = vm, studiosState = state.studiosState, onItem = onItem)
            LibraryTab.CHANNELS -> MobileChannelsTab(vm = vm, channelsState = state.channelsState, onPlay = onPlay)
        }
    }
}
