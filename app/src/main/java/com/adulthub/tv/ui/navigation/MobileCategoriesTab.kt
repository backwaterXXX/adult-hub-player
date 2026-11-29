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
internal fun MobileCategoriesTab(
    vm: LibraryViewModel,
    categoriesState: com.adulthub.tv.ui.library.CategoriesTabState,
    onItem: (String) -> Unit
) {
    val selected = categoriesState.selectedCategory
    if (selected != null) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { vm.selectCategory(null) }) { Text(stringResource(R.string.mobile_back_all_categories)) }
            Text(selected.name, style = MaterialTheme.typography.titleMedium)
            if (categoriesState.isLoadingCategoryMovies) LinearProgressIndicator(Modifier.fillMaxWidth())
            MobileError(categoriesState.categoryMoviesError ?: categoriesState.errorMessage)
            LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(categoriesState.categoryMovies, key = { it.id }) { item -> MobileMediaPosterCard(item.title, vm.getItemImageUrl(item), itemId = item.id, providerVideoId = item.providerVideoId) { onItem(item.id) } }
                item { if (categoriesState.hasMoreCategoryMovies) TextButton(onClick = vm::loadMoreCategoryMovies) { Text(stringResource(R.string.mobile_load_more)) } }
            }
        }
    } else {
        LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 142.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(categoriesState.categories, key = { it.id }) { category ->
                MobileCatalogTile(category.name, pluralStringResource(R.plurals.mobile_titles_count, category.movieCount, category.movieCount)) { vm.selectCategory(category) }
            }
        }
    }
}
