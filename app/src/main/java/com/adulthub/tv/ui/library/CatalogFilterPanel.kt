package com.adulthub.tv.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.TvInlineEditState
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.components.rememberTvInlineEditState
import com.adulthub.tv.ui.theme.CardSurface
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextSecondary

/**
 * Frames a cursor hand-off keeps asking for, long enough to outlast the slide a closing panel animates.
 */
private const val FOCUS_HANDOFF_FRAMES = 32

/**
 * Hands the D-pad to [requester] once its node is on screen.
 *
 * A focus request issued while the target node is not attached yet is dropped, which is what made
 * the old filter window impossible to enter. Arming the request instead of scheduling it means the
 * cursor arrives as soon as the control exists, with no wait a slow television could miss.
 *
 * The placement is recorded whether or not the request is armed, because the two cases the panel
 * serves are different: a control that has to be composed first is served by its first placement,
 * while a control that never left the layout - the `Filtry` button the cursor returns to - is placed
 * again on the very same pixels, and a placement that did not move is not reported. Only a hook that
 * was there while the control waited knows that it is on screen, so arming the request late is enough
 * to serve it at once.
 *
 * The request is asked for again on every frame the cursor has not moved, bounded by
 * [FOCUS_HANDOFF_FRAMES], because the cursor can still be held by the surface that is handing it over:
 * panel controls that are sliding off the screen keep their own edge wall up until the animation is
 * done, and a request landing inside that window has to be made again once the way is clear.
 */
@Composable
internal fun Modifier.focusOnAttach(
    requester: FocusRequester,
    armed: Boolean,
    onServed: () -> Unit = {}
): Modifier {
    var placed by remember(requester) { mutableStateOf(false) }
    LaunchedEffect(armed, placed) {
        if (armed && placed) {
            var framesLeft = FOCUS_HANDOFF_FRAMES
            while (!runCatching { requester.requestFocus() }.getOrDefault(false) && framesLeft-- > 0) {
                withFrameMillis { }
            }
            onServed()
        }
    }
    return then(Modifier.onGloballyPositioned { if (!placed) placed = true })
}

/**
 * The catalog option picker as a panel docked into the screen layout, with the movie list beside it.
 *
 * It keeps the header, the search box, the option rows and the close action of the window it
 * replaces; only the placement changes. A `Dialog` is a separate window that dims the screen and
 * takes the D-pad across a window boundary, and on a television that hand-off could be lost, which
 * is why the filter used to be unreachable after pressing OK.
 */
@Composable
internal fun CatalogFilterPanel(
    title: String,
    options: List<FilterChoice>,
    selectedId: String?,
    isLoading: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val queryState = remember(title) { TextFieldState() }
    val query = queryState.text.toString()
    val allLabel = stringResource(R.string.library_filter_all)
    val searchFocus = remember(title) { FocusRequester() }
    val searchInteraction = remember(title) { MutableInteractionSource() }
    val editState = rememberTvInlineEditState(title)
    val listState = rememberLazyListState()
    val rowFocusRequesters = remember(title) { mutableMapOf<String, FocusRequester>() }
    var cursorRow by remember(title) { mutableStateOf(FilterPanelCursor()) }
    var panelHasFocus by remember(title) { mutableStateOf(false) }

    val visibleChoices = remember(options, query) { filterPanelVisibleChoices(options, query) }
    val rows = remember(visibleChoices, allLabel, isLoading) {
        filterPanelRows(allLabel, visibleChoices, isLoading)
    }
    // Owned here because the controls that serve the cursor are the ones that have to hand it back.
    var anchor by remember(title) { mutableStateOf<FilterPanelAnchor>(FilterPanelAnchor.None) }
    filterPanelAnchor(
        title = title,
        rows = rows,
        selectedId = selectedId,
        panelHasFocus = panelHasFocus,
        cursorRow = cursorRow,
        anchor = anchor,
        listState = listState,
        rowFocusRequesters = rowFocusRequesters,
        editState = editState,
        onDismiss = onDismiss,
        onAnchorChanged = { anchor = it }
    )

    Column(
        modifier = modifier
            .width(FILTER_PANEL_WIDTH_DP.dp)
            .fillMaxHeight()
            .padding(vertical = 8.dp)
            .background(SurfaceDark, RoundedCornerShape(12.dp))
            .border(2.dp, NeonPink, RoundedCornerShape(12.dp))
            .testTag(FILTER_PANEL_TEST_TAG)
            .onFocusChanged { panelHasFocus = it.hasFocus }
            .focusProperties {
                // The grid must not take the cursor away mid-operation; BACK and Close are the exits.
                onExit = { cancelFocusChange() }
            }
            .focusGroup()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FilterPanelHeader(title)
        FilterPanelSearchField(
            query = query,
            queryState = queryState,
            editState = editState,
            searchFocus = searchFocus,
            searchInteraction = searchInteraction,
            armedForFocus = anchor == FilterPanelAnchor.Search,
            onFocusServed = { anchor = FilterPanelAnchor.None }
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (isLoading) {
                FilterPanelLoading()
            } else {
                FilterPanelOptionList(
                    rows = rows,
                    selectedId = selectedId,
                    listState = listState,
                    rowFocusRequesters = rowFocusRequesters,
                    armedRowIndex = (anchor as? FilterPanelAnchor.Row)?.rowIndex,
                    showNoMatches = filterPanelShowsNoMatches(isLoading, visibleChoices.size),
                    onSelect = onSelect,
                    onRowFocused = { rowId, index -> cursorRow = cursorRow.focused(rowId, index) },
                    onRowUnfocused = { rowId -> cursorRow = cursorRow.blurred(rowId) },
                    onFocusServed = { anchor = FilterPanelAnchor.None }
                )
            }
        }
        FilterPanelCloseButton(onDismiss)
    }
}

@Composable
private fun FilterPanelHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.headlineSmall,
        color = NeonPink,
        fontWeight = FontWeight.Bold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun FilterPanelLoading() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        LoadingIndicator(message = stringResource(R.string.library_loading_filters))
    }
}

@Composable
private fun FilterPanelCloseButton(onDismiss: () -> Unit) {
    TvSecondaryButton(
        onClick = onDismiss,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
    ) {
        Text(stringResource(R.string.library_action_close))
    }
}

/**
 * The panel's cursor: where the D-pad goes when the panel opens, when the option list changes
 * underneath it, and when BACK collapses the expanded search editor.
 *
 * The panel only exists while a picker is open, so entry is requested once per opening and never
 * while the viewer is already working inside the list. BACK is claimed here too, which puts it ahead
 * of the library's own handler: the first press collapses the editor, the next hands the picker back.
 */
@Composable
private fun filterPanelAnchor(
    title: String,
    rows: List<FilterPanelRow>,
    selectedId: String?,
    panelHasFocus: Boolean,
    cursorRow: FilterPanelCursor,
    anchor: FilterPanelAnchor,
    listState: LazyListState,
    rowFocusRequesters: MutableMap<String, FocusRequester>,
    editState: TvInlineEditState,
    onDismiss: () -> Unit,
    onAnchorChanged: (FilterPanelAnchor) -> Unit
) {
    // One entry request per opening, so a re-entry after sorting or after a result never lands
    // wherever the cursor happened to be left.
    LaunchedEffect(title) { onAnchorChanged(filterPanelEntryAnchor(rows, selectedId)) }

    // A list that reloads or filters underneath the cursor keeps it on the same entry. Typing in the
    // search box rebuilds this very list, so a cursor that left the rows must stay where it is.
    LaunchedEffect(rows, panelHasFocus) {
        if (panelHasFocus) onAnchorChanged(filterPanelRetainedAnchor(rows, cursorRow))
    }

    LaunchedEffect(rows) {
        rowFocusRequesters.keys.retainAll(rows.mapTo(mutableSetOf()) { it.id })
    }

    LaunchedEffect(anchor) {
        applyFilterPanelAnchor(anchor, rows, listState, rowFocusRequesters, onAnchorChanged)
    }

    BackHandler {
        when (filterPanelBack(editState.isEditing)) {
            FilterPanelBack.CLOSE_SUB_OPTION -> {
                editState.stopEditing()
                onAnchorChanged(FilterPanelAnchor.Search)
            }

            FilterPanelBack.CLOSE_PANEL -> onDismiss()
        }
    }
}

@Composable
private fun FilterPanelSearchField(
    query: String,
    queryState: TextFieldState,
    editState: TvInlineEditState,
    searchFocus: FocusRequester,
    searchInteraction: MutableInteractionSource,
    armedForFocus: Boolean,
    onFocusServed: () -> Unit
) {
    val filterListHint = stringResource(R.string.library_filter_list_hint)
    val isSearchFocused by searchInteraction.collectIsFocusedAsState()
    val isEditing = editState.isEditing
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
                if (isEditing) {
                    Modifier
                } else {
                    Modifier
                        .focusRequester(searchFocus)
                        .focusOnAttach(searchFocus, armed = armedForFocus, onServed = onFocusServed)
                        .clickable(
                            interactionSource = searchInteraction,
                            indication = null,
                            onClick = editState::startEditing
                        )
                }
            )
    ) {
        if (isEditing) {
            BasicTextField(
                state = queryState,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                interactionSource = searchInteraction,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(editState.editFocusRequester)
                    .onFocusChanged { editState.onEditorFocusChanged(it.isFocused) },
                decorator = { inner ->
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
}

@Composable
private fun FilterPanelOptionList(
    rows: List<FilterPanelRow>,
    selectedId: String?,
    listState: LazyListState,
    rowFocusRequesters: MutableMap<String, FocusRequester>,
    armedRowIndex: Int?,
    showNoMatches: Boolean,
    onSelect: (String?) -> Unit,
    onRowFocused: (String, Int) -> Unit,
    onRowUnfocused: (String) -> Unit,
    onFocusServed: () -> Unit
) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
    ) {
        itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
            val requester = remember(row.id) { rowFocusRequesters.getOrPut(row.id) { FocusRequester() } }
            FilterPanelOptionButton(
                label = row.label,
                isSelected = row.id == filterPanelHighlightedRowId(selectedId),
                onClick = { onSelect(filterPanelRowSelection(row.id)) },
                armedForFocus = armedRowIndex == index,
                focusRequester = requester,
                onFocusServed = onFocusServed,
                onFocusChanged = { focused ->
                    if (focused) onRowFocused(row.id, index) else onRowUnfocused(row.id)
                }
            )
        }
        if (showNoMatches) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.library_filter_no_matches),
                    color = TextSecondary,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun FilterPanelOptionButton(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    armedForFocus: Boolean,
    focusRequester: FocusRequester,
    onFocusServed: () -> Unit,
    onFocusChanged: (Boolean) -> Unit
) {
    val buttonModifier = Modifier
        .fillMaxWidth()
        .padding(vertical = 3.dp)
        .height(42.dp)
        .focusRequester(focusRequester)
        .focusOnAttach(focusRequester, armed = armedForFocus, onServed = onFocusServed)
        .onFocusChanged { onFocusChanged(it.isFocused) }
    if (isSelected) {
        TvPrimaryButton(onClick = onClick, modifier = buttonModifier) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        TvSecondaryButton(onClick = onClick, modifier = buttonModifier) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Scrolls the anchored entry into view and hands it the D-pad.
 *
 * Only a row needs work here: it may not exist until the list has scrolled to it, and the cursor can
 * only land on it afterwards. The search box is always on screen, so its own [focusOnAttach] hook
 * serves that request. The request stays armed until the cursor actually moved, because a row that the
 * scroll has not composed yet, or that is still mid-recycle, cannot take it: its own [focusOnAttach]
 * hook serves it the moment it is on screen.
 */
private suspend fun applyFilterPanelAnchor(
    anchor: FilterPanelAnchor,
    rows: List<FilterPanelRow>,
    listState: LazyListState,
    rowFocusRequesters: Map<String, FocusRequester>,
    onAnchorChanged: (FilterPanelAnchor) -> Unit
) {
    val rowIndex = (anchor as? FilterPanelAnchor.Row)?.rowIndex
    val row = rowIndex?.let { rows.getOrNull(it) }
    if (rowIndex != null && row != null) {
        listState.scrollToItem(rowIndex)
        val cursorMoved = rowFocusRequesters[row.id]
            ?.let { runCatching { it.requestFocus() }.getOrDefault(false) }
            ?: false
        if (cursorMoved) onAnchorChanged(FilterPanelAnchor.None)
    }
}
