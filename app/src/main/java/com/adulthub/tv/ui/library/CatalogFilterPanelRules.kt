package com.adulthub.tv.ui.library

import androidx.compose.ui.focus.FocusDirection

// Focus rules of the filter panel docked at the right edge of the library tab.
//
// The picker used to be a `Dialog`, which is a separate window: the D-pad request that opens it
// could be issued before that window was attached, so the focus stayed in the grid and the viewer
// could not reach the options at all. The controls used to float over the list in an overlay, which
// put the cursor in front of the cards it was filtering. These are the decisions the docked panel
// makes about where the remote cursor goes and what the layout gives up for it, written as plain
// functions over the key that was pressed so `testTvDebugUnitTest` can drive them the same way a
// remote drives the screen.

/** Which catalog list a filter button opens. */
internal enum class CatalogFilter { GENRE, STUDIO, PERFORMER }

internal data class FilterChoice(val id: String, val name: String)

/**
 * Key of the row that clears the filter. Empty rather than `null`, because a `null` row key has to
 * keep meaning "the D-pad is not on any row" in [filterPanelRetainedAnchor].
 */
internal const val FILTER_PANEL_ALL_ROW_ID = ""

/**
 * Width of the docked panel. The panel shares the row with the list, so it stays under half of the
 * television safe area and the grid keeps readable cards beside it.
 */
internal const val FILTER_PANEL_WIDTH_DP = 312

/**
 * Semantics tag of the docked panel's own surface, so a screen test can say where the panel is rather
 * than where one of its buttons happens to be.
 */
internal const val FILTER_PANEL_TEST_TAG = "tv-filter-panel"

/** One focusable row of the option list. */
internal data class FilterPanelRow(val id: String, val label: String)

/**
 * The option row the cursor sits on, empty when it is on the search box or the close button.
 *
 * Typing in the search box rebuilds the option list underneath the cursor, so the panel has to know
 * when the cursor is no longer on a row at all.
 */
internal data class FilterPanelCursor(val rowId: String? = null, val rowIndex: Int = -1) {
    /** The row the cursor arrived on becomes the tracked one. */
    fun focused(rowId: String, rowIndex: Int): FilterPanelCursor = FilterPanelCursor(rowId, rowIndex)

    /**
     * A row the cursor left stops the tracking, but only when it was the tracked row. The two
     * callbacks of a row-to-row move can arrive in either order, and either way the tracking has to
     * end up on the row the cursor is actually on.
     */
    fun blurred(rowId: String): FilterPanelCursor = if (this.rowId == rowId) FilterPanelCursor() else this
}

/** Where the panel puts the D-pad. */
internal sealed interface FilterPanelAnchor {
    /** Focus the option row at [rowIndex]; the list is scrolled there first. */
    data class Row(val rowIndex: Int) : FilterPanelAnchor

    /** Focus the search box: the only control that exists while the list has nothing to offer. */
    data object Search : FilterPanelAnchor

    /** Leave the D-pad exactly where it is. */
    data object None : FilterPanelAnchor
}

/** What a BACK press consumes inside the panel. */
internal enum class FilterPanelBack { CLOSE_SUB_OPTION, CLOSE_PANEL }

/** The rows the panel shows: nothing while loading, otherwise the reset row followed by the list. */
internal fun filterPanelRows(
    allLabel: String,
    visibleChoices: List<FilterChoice>,
    isLoading: Boolean
): List<FilterPanelRow> {
    if (isLoading) return emptyList()
    return listOf(FilterPanelRow(FILTER_PANEL_ALL_ROW_ID, allLabel)) +
        visibleChoices.map { FilterPanelRow(it.id, it.name) }
}

/** Search box filter over the loaded names, blank query meaning "show everything". */
internal fun filterPanelVisibleChoices(choices: List<FilterChoice>, query: String): List<FilterChoice> {
    if (query.isBlank()) return choices
    return choices.filter { it.name.contains(query, ignoreCase = true) }
}

internal fun filterPanelShowsNoMatches(isLoading: Boolean, visibleChoiceCount: Int): Boolean = !isLoading && visibleChoiceCount == 0

/**
 * Anchor for the moment the panel opens: the entry that is already chosen when it is on the list,
 * the first entry otherwise, and the search box when nothing is selectable yet.
 */
internal fun filterPanelEntryAnchor(rows: List<FilterPanelRow>, selectedId: String?): FilterPanelAnchor {
    if (rows.isEmpty()) return FilterPanelAnchor.Search
    val wanted = selectedId ?: FILTER_PANEL_ALL_ROW_ID
    val index = rows.indexOfFirst { it.id == wanted }
    return FilterPanelAnchor.Row(if (index >= 0) index else 0)
}

/**
 * Anchor for a list that changed underneath a focused D-pad: the same entry when it survived, the
 * entry that took its place when it did not. Returns [FilterPanelAnchor.None] when the cursor sat
 * on the search box or the close button, so refreshing the list cannot pull focus out of a field
 * the viewer is typing into.
 */
internal fun filterPanelRetainedAnchor(
    rows: List<FilterPanelRow>,
    cursor: FilterPanelCursor
): FilterPanelAnchor {
    val focusedRowId = cursor.rowId ?: return FilterPanelAnchor.None
    return if (rows.isEmpty()) {
        FilterPanelAnchor.Search
    } else {
        val index = rows.indexOfFirst { it.id == focusedRowId }
        FilterPanelAnchor.Row(if (index >= 0) index else cursor.rowIndex.coerceIn(0, rows.lastIndex))
    }
}

/** BACK closes the expanded search editor first, and only then the panel itself. */
internal fun filterPanelBack(subOptionExpanded: Boolean): FilterPanelBack = if (subOptionExpanded) FilterPanelBack.CLOSE_SUB_OPTION else FilterPanelBack.CLOSE_PANEL

/** The row id the panel highlights, matching the `null` means "no filter chosen" state. */
internal fun filterPanelHighlightedRowId(selectedId: String?): String = selectedId ?: FILTER_PANEL_ALL_ROW_ID

/** The value a row click reports back: the reset row clears the filter with `null`. */
internal fun filterPanelRowSelection(rowId: String): String? = rowId.takeIf { it != FILTER_PANEL_ALL_ROW_ID }

/**
 * Grid columns beside the docked panel.
 *
 * The panel is part of the row, so the grid hands over a column instead of being covered: at the
 * 960 dp television width with the usual 48 dp side padding, three columns still leave ~170 dp cards
 * next to the 312 dp panel. The unobstructed layout keeps its four columns.
 */
internal fun filterPanelGridColumns(panelOpen: Boolean): Int = if (panelOpen) 3 else 4

/** The docked surface at the right edge of the library tab. Only one of them can be docked. */
internal enum class FilterPanelSlot {
    /** Nothing docked, so the list has the whole row to itself. */
    NONE,

    /** The filter controls, opened with OK on the `Filtry` button. */
    CONTROLS,

    /** The option list of one catalog, opened from a catalog button inside [CONTROLS]. */
    PICKER
}

/**
 * Which surface is docked. The picker wins over the controls, so opening a catalog list never takes
 * two panel widths off the grid and never leaves a second surface to cover it.
 */
internal fun filterPanelSlot(filtersOpen: Boolean, picker: CatalogFilter?): FilterPanelSlot = when {
    picker != null -> FilterPanelSlot.PICKER
    filtersOpen -> FilterPanelSlot.CONTROLS
    else -> FilterPanelSlot.NONE
}

/** A D-pad key that pushed the cursor against the edge of the docked filter controls. */
internal enum class FilterPanelEdge { UP, DOWN, LEFT, RIGHT }

/** Where the docked filter controls put the cursor when a key reaches their edge. */
internal enum class FilterPanelExit {
    /** Close the panel and give the cursor back to the button that opened it. */
    TO_TRIGGER,

    /** Let the key walk the cursor to the list beside the panel and keep the panel docked. */
    TO_GRID,

    /** Keep the cursor inside the panel. */
    STAY
}

/**
 * The edge the cursor was pushed against, or `null` when it is leaving for a reason the panel does
 * not police.
 *
 * Only the four D-pad keys aim at an edge. A request the code issues itself - closing the panel onto the
 * `Filtry` button that opened it, or handing the cursor to a card once the viewer came back from the
 * detail screen - arrives with a direction that is not one of the four keys. Those are not edges, and a
 * wall that swallowed them cancels the panel's own exit: the cursor is held inside a panel that is
 * already sliding off the screen, and the button the viewer pressed to close the filters never lights up.
 */
internal fun filterControlsEdge(direction: FocusDirection): FilterPanelEdge? = when (direction) {
    FocusDirection.Up -> FilterPanelEdge.UP
    FocusDirection.Down -> FilterPanelEdge.DOWN
    FocusDirection.Left -> FilterPanelEdge.LEFT
    FocusDirection.Right -> FilterPanelEdge.RIGHT
    else -> null
}

/**
 * The edges of the docked filter controls.
 *
 * The panel is docked at the right edge, so the list it filters is to its left and the screen edge is
 * to its right: LEFT is the way to the list, RIGHT is a wall. DOWN is a wall too, because the panel
 * scrolls through its own options and nothing below it may take the cursor mid-operation. UP hands the
 * cursor back to the `Filtry` button in the top bar, which is what the floating window did from above.
 */
internal fun filterControlsExit(edge: FilterPanelEdge, hasGridItems: Boolean): FilterPanelExit = when (edge) {
    FilterPanelEdge.UP -> FilterPanelExit.TO_TRIGGER
    FilterPanelEdge.LEFT -> if (hasGridItems) FilterPanelExit.TO_GRID else FilterPanelExit.STAY
    FilterPanelEdge.DOWN, FilterPanelEdge.RIGHT -> FilterPanelExit.STAY
}

/**
 * Whether [exit] has to stop the key that produced it.
 *
 * [FilterPanelExit.TO_GRID] is the only exit a key may finish on its own: the list is the neighbour
 * the D-pad was aiming at, so the cursor walks there inside the very move that is leaving the panel.
 * Asking for it from inside the exit callback instead would be a second focus change issued in the
 * middle of the first one, and the viewer would end up wherever the two left the cursor. Every other
 * decision keeps the cursor inside the panel, so the move has to be cancelled.
 */
internal fun filterControlsExitConsumed(exit: FilterPanelExit): Boolean = exit != FilterPanelExit.TO_GRID

/**
 * BACK inside the docked filter controls: the panel closes and the cursor goes back to the button that
 * opened it, so the viewer stays in the catalog they were filtering.
 */
internal fun filterControlsBack(): FilterPanelExit = FilterPanelExit.TO_TRIGGER
