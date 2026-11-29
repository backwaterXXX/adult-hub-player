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
internal fun MobileTaxonomyFilterMenus(
    tabState: AllItemsTabState,
    onLoadGenres: () -> Unit,
    onLoadStudios: () -> Unit,
    onLoadPerformers: () -> Unit,
    onSelectGenre: (TvCategory?) -> Unit,
    onSelectStudio: (TvStudio?) -> Unit,
    onSelectPerformer: (TvPerson?) -> Unit
) {
    var genreMenu by rememberSaveable { mutableStateOf(false) }
    var studioMenu by rememberSaveable { mutableStateOf(false) }
    var performerMenu by rememberSaveable { mutableStateOf(false) }

    Box {
        TextButton(onClick = {
            onLoadGenres()
            genreMenu = true
        }) { Text(tabState.selectedGenre?.name ?: stringResource(R.string.mobile_genre)) }
        DropdownMenu(expanded = genreMenu, onDismissRequest = { genreMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_genres)) }, onClick = {
                onSelectGenre(null)
                genreMenu = false
            })
            tabState.genres.forEach { genre ->
                DropdownMenuItem(text = { Text(genre.name) }, onClick = {
                    onSelectGenre(genre)
                    genreMenu = false
                })
            }
        }
    }
    Box {
        TextButton(onClick = {
            onLoadStudios()
            studioMenu = true
        }) { Text(tabState.selectedStudio?.name ?: stringResource(R.string.mobile_studio)) }
        DropdownMenu(expanded = studioMenu, onDismissRequest = { studioMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_studios)) }, onClick = {
                onSelectStudio(null)
                studioMenu = false
            })
            tabState.studios.forEach { studio ->
                DropdownMenuItem(text = { Text(studio.name) }, onClick = {
                    onSelectStudio(studio)
                    studioMenu = false
                })
            }
        }
    }
    Box {
        TextButton(onClick = {
            onLoadPerformers()
            performerMenu = true
        }) { Text(tabState.selectedPerformer?.name ?: stringResource(R.string.mobile_performer)) }
        DropdownMenu(expanded = performerMenu, onDismissRequest = { performerMenu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mobile_all_performers)) }, onClick = {
                onSelectPerformer(null)
                performerMenu = false
            })
            tabState.performers.forEach { performer ->
                DropdownMenuItem(text = { Text(performer.name) }, onClick = {
                    onSelectPerformer(performer)
                    performerMenu = false
                })
            }
        }
    }
}
