package com.adulthub.tv.ui.library

/**
 * Focus rules of the docked catalog filter panel.
 *
 * The picker used to be a `Dialog`, which is a separate window: the D-pad request that opens it
 * could be issued before that window was attached, so the focus stayed in the grid and the viewer
 * could not reach the options at all. These are the decisions the panel makes about where the
 * remote cursor goes, written without Compose so `testTvDebugUnitTest` can drive them the same way
 * a remote drives the screen.
 */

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

internal fun filterPanelShowsNoMatches(isLoading: Boolean, visibleChoiceCount: Int): Boolean =
    !isLoading && visibleChoiceCount == 0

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
internal fun filterPanelBack(subOptionExpanded: Boolean): FilterPanelBack =
    if (subOptionExpanded) FilterPanelBack.CLOSE_SUB_OPTION else FilterPanelBack.CLOSE_PANEL

/** The row id the panel highlights, matching the `null` means "no filter chosen" state. */
internal fun filterPanelHighlightedRowId(selectedId: String?): String = selectedId ?: FILTER_PANEL_ALL_ROW_ID

/** The value a row click reports back: the reset row clears the filter with `null`. */
internal fun filterPanelRowSelection(rowId: String): String? = rowId.takeIf { it != FILTER_PANEL_ALL_ROW_ID }

/**
 * Grid columns beside the panel.
 *
 * The panel is part of the row, so the grid hands over a column instead of being covered: at the
 * 960 dp television width with the usual 48 dp side padding, three columns still leave ~169 dp cards
 * next to the 312 dp panel. The unobstructed layout keeps its four columns.
 */
internal fun filterPanelGridColumns(pickerOpen: Boolean): Int = if (pickerOpen) 3 else 4
