package com.adulthub.tv.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.CardSurface
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextSecondary

internal enum class CatalogFilter { GENRE, STUDIO, PERFORMER }

internal data class FilterChoice(val id: String, val name: String)

@Composable
internal fun AllItemsSideFilterPanel(
    state: AllItemsTabState,
    firstFocusRequester: FocusRequester,
    pickerFocusRequesters: Map<CatalogFilter, FocusRequester>,
    onFocusChanged: (Boolean) -> Unit,
    onExitDirection: (FocusDirection) -> Boolean,
    onToggleFavorites: () -> Unit,
    onToggleUnwatched: () -> Unit,
    onSelectQuality: (QualityTier) -> Unit,
    onDurationFilterChange: (DurationFilter) -> Unit,
    onOpenPicker: (CatalogFilter) -> Unit
) {
    Column(
        modifier = Modifier
            .width(248.dp)
            .fillMaxHeight()
            .padding(bottom = 16.dp)
            .background(CardSurface, RoundedCornerShape(12.dp))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .focusProperties {
                onExit = {
                    if (onExitDirection(requestedFocusDirection)) {
                        cancelFocusChange()
                    }
                }
            }
            .focusGroup()
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterToggleButton(
            label = stringResource(R.string.library_filter_favorites),
            selected = state.favoritesOnly,
            onClick = onToggleFavorites,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(firstFocusRequester)
        )
        FilterToggleButton(
            label = stringResource(R.string.library_filter_unwatched),
            selected = state.unwatchedOnly,
            onClick = onToggleUnwatched,
            modifier = Modifier.fillMaxWidth()
        )

        Text(
            text = stringResource(R.string.library_filters_quality_label),
            fontSize = 11.sp,
            color = TextSecondary
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            QualityTier.entries.filter { it != QualityTier.ALL }.forEach { tier ->
                FilterToggleButton(
                    label = stringResource(tier.labelRes),
                    selected = state.quality == tier,
                    onClick = { onSelectQuality(state.quality.toggled(tier)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Text(
            text = stringResource(
                R.string.library_filter_duration,
                stringResource(state.durationFilter.labelRes)
            ),
            fontSize = 11.sp,
            color = TextSecondary
        )
        DurationFilter.entries.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                pair.forEach { filter ->
                    FilterToggleButton(
                        label = stringResource(filter.labelRes),
                        selected = state.durationFilter == filter,
                        onClick = { onDurationFilterChange(filter) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        val allLabel = stringResource(R.string.library_filter_all)
        listOf(
            Triple(CatalogFilter.GENRE, R.string.library_filter_genre, state.selectedGenre?.name),
            Triple(CatalogFilter.STUDIO, R.string.library_filter_studio, state.selectedStudio?.name),
            Triple(CatalogFilter.PERFORMER, R.string.library_filter_performer, state.selectedPerformer?.name)
        ).forEach { (picker, labelRes, selectedName) ->
            TvSecondaryButton(
                onClick = { onOpenPicker(picker) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .focusRequester(pickerFocusRequesters.getValue(picker))
            ) {
                Text(stringResource(labelRes, selectedName ?: allLabel), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun FilterToggleButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusRequester = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }
    var restoreFocusAfterToggle by remember { mutableStateOf(false) }
    var previousSelected by remember { mutableStateOf(selected) }
    LaunchedEffect(selected, isFocused) {
        if (selected != previousSelected) {
            previousSelected = selected
            if (restoreFocusAfterToggle) {
                restoreFocusAfterToggle = false
                runCatching { focusRequester.requestFocus() }
            }
        } else if (!isFocused) {
            restoreFocusAfterToggle = false
        }
    }
    val buttonModifier = modifier
        .height(34.dp)
        .focusRequester(focusRequester)
        .onFocusChanged { isFocused = it.isFocused }
    val handleClick: () -> Unit = {
        if (isFocused) restoreFocusAfterToggle = true
        onClick()
    }
    if (selected) {
        TvPrimaryButton(onClick = handleClick, modifier = buttonModifier) {
            Text(text = label, fontSize = 12.sp)
        }
    } else {
        TvSecondaryButton(onClick = handleClick, modifier = buttonModifier) {
            Text(text = label, fontSize = 12.sp)
        }
    }
}

@Composable
internal fun CatalogFilterDialog(
    title: String,
    options: List<FilterChoice>,
    selectedId: String?,
    isLoading: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit
) {
    var query by remember(title) { mutableStateOf("") }
    val filterListHint = stringResource(R.string.library_filter_list_hint)
    val searchFocus = remember(title) { FocusRequester() }
    val searchInteraction = remember(title) { MutableInteractionSource() }
    val isSearchFocused by searchInteraction.collectIsFocusedAsState()
    var isSearchEditing by remember(title) { mutableStateOf(false) }
    var searchEditorHadFocus by remember(title) { mutableStateOf(false) }
    val searchEditFocus = remember(title) { FocusRequester() }
    LaunchedEffect(title) { runCatching { searchFocus.requestFocus() } }
    LaunchedEffect(isSearchEditing) {
        if (isSearchEditing) runCatching { searchEditFocus.requestFocus() }
    }
    val filteredOptions = remember(options, query) {
        options.filter { it.name.contains(query, ignoreCase = true) }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .width(720.dp)
                .heightIn(max = 680.dp)
                .background(SurfaceDark, RoundedCornerShape(18.dp))
                .border(2.dp, NeonPink, RoundedCornerShape(18.dp))
                .padding(24.dp)
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = NeonPink, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(14.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardSurface, RoundedCornerShape(10.dp))
                    .border(
                        width = if (isSearchFocused) 2.dp else 1.dp,
                        color = if (isSearchFocused) NeonPink else Color.White.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(10.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .then(
                        if (isSearchEditing) {
                            Modifier
                        } else {
                            Modifier
                                .focusRequester(searchFocus)
                                .clickable(
                                    interactionSource = searchInteraction,
                                    indication = null,
                                    onClick = {
                                        searchEditorHadFocus = false
                                        isSearchEditing = true
                                    }
                                )
                        }
                    )
            ) {
                if (isSearchEditing) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                        interactionSource = searchInteraction,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(searchEditFocus)
                            .onFocusChanged {
                                if (it.isFocused) {
                                    searchEditorHadFocus = true
                                } else if (searchEditorHadFocus) {
                                    searchEditorHadFocus = false
                                    isSearchEditing = false
                                }
                            },
                        decorationBox = { inner ->
                            if (query.isEmpty()) {
                                Text(filterListHint, color = Color.White.copy(alpha = 0.45f), fontSize = 16.sp)
                            }
                            inner()
                        }
                    )
                } else {
                    Text(
                        query.ifEmpty { filterListHint },
                        color = if (query.isEmpty()) Color.White.copy(alpha = 0.45f) else Color.White,
                        fontSize = 16.sp
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            if (isLoading) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    LoadingIndicator(message = stringResource(R.string.library_loading_filters))
                }
            } else {
                LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                    item(key = "all") {
                        FilterOptionButton(stringResource(R.string.library_filter_all), isSelected = selectedId == null) { onSelect(null) }
                    }
                    items(filteredOptions, key = { it.id }) { choice ->
                        FilterOptionButton(choice.name, isSelected = selectedId == choice.id) { onSelect(choice.id) }
                    }
                    if (filteredOptions.isEmpty()) {
                        item(key = "empty") {
                            Text(stringResource(R.string.library_filter_no_matches), color = TextSecondary)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            TvSecondaryButton(onClick = onDismiss, modifier = Modifier.height(40.dp)) {
                Text(stringResource(R.string.library_action_close))
            }
        }
    }
}

@Composable
private fun FilterOptionButton(label: String, isSelected: Boolean, onClick: () -> Unit) {
    if (isSelected) {
        TvPrimaryButton(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).height(42.dp)) {
            Text(label, maxLines = 1)
        }
    } else {
        TvSecondaryButton(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).height(42.dp)) {
            Text(label, maxLines = 1)
        }
    }
}
