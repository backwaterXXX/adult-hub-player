package com.adulthub.tv.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The D-pad behaviour of the docked catalog filter panel, driven the way a remote drives it.
 *
 * These call the production rules the panel is built on, so a re-entry, a list that changes under
 * the cursor, and a BACK press are asserted as decisions about where the focus goes and what value
 * a row reports, not as strings in a source file.
 */
class CatalogFilterPanelFocusTest {

    private val allLabel = "Wszystkie"
    private val choices = listOf(
        FilterChoice("g1", "Dramat"),
        FilterChoice("g2", "Erotyczny"),
        FilterChoice("g3", "Komedia")
    )

    private fun rows(isLoading: Boolean = false, query: String = ""): List<FilterPanelRow> =
        filterPanelRows(allLabel, filterPanelVisibleChoices(choices, query), isLoading)

    private fun anchoredIndex(rows: List<FilterPanelRow>, anchor: FilterPanelAnchor): Int {
        val index = (anchor as FilterPanelAnchor.Row).rowIndex
        assertTrue("anchor $index is outside a list of ${rows.size} rows", index in rows.indices)
        return index
    }

    @Test
    fun `entering puts the cursor on the option that is already chosen`() {
        val rows = rows()

        assertEquals(2, anchoredIndex(rows, filterPanelEntryAnchor(rows, "g2")))
        assertEquals("g2", rows[anchoredIndex(rows, filterPanelEntryAnchor(rows, "g2"))].id)
    }

    @Test
    fun `entering with no choice lands on the first reachable row`() {
        val rows = rows()
        val index = anchoredIndex(rows, filterPanelEntryAnchor(rows, null))

        assertEquals(0, index)
        assertEquals(FILTER_PANEL_ALL_ROW_ID, rows[index].id)
    }

    @Test
    fun `every reopening focuses the current choice, not where the viewer left the cursor`() {
        val first = rows()
        assertEquals(1, anchoredIndex(first, filterPanelEntryAnchor(first, "g1")))

        // The viewer picks the last option, backs out, changes the sort, and opens the panel again.
        val again = rows()
        val secondIndex = anchoredIndex(again, filterPanelEntryAnchor(again, "g3"))
        assertEquals(3, secondIndex)
        assertNotEquals(anchoredIndex(first, filterPanelEntryAnchor(first, "g1")), secondIndex)
    }

    @Test
    fun `a choice missing from the current list still gets a focusable row`() {
        val rows = rows(query = "Komedia")

        assertEquals(0, anchoredIndex(rows, filterPanelEntryAnchor(rows, "gone")))
    }

    @Test
    fun `entering while the options load focuses the only control on screen`() {
        val loadingRows = rows(isLoading = true)
        assertEquals(emptyList<FilterPanelRow>(), loadingRows)
        assertEquals(FilterPanelAnchor.Search, filterPanelEntryAnchor(loadingRows, "g2"))

        // The list arrives while the panel is open: the entry request does not fire again, and the
        // cursor is not left on a row that vanished.
        assertEquals(FilterPanelAnchor.None, filterPanelRetainedAnchor(rows(), FilterPanelCursor()))
    }

    @Test
    fun `an empty or filtered-out list keeps the reset row under the cursor`() {
        val emptyCatalog = filterPanelRows(allLabel, emptyList(), isLoading = false)
        assertEquals(1, emptyCatalog.size)
        assertEquals(0, anchoredIndex(emptyCatalog, filterPanelEntryAnchor(emptyCatalog, null)))

        val noMatches = rows(query = "nie istnieje")
        assertEquals(FILTER_PANEL_ALL_ROW_ID, noMatches[anchoredIndex(noMatches, filterPanelEntryAnchor(noMatches, "g2"))].id)
        assertTrue(filterPanelShowsNoMatches(isLoading = false, visibleChoiceCount = 0))
    }

    @Test
    fun `a list that reloads keeps the cursor on the same option`() {
        val rows = rows()
        val refreshed = rows(query = "")

        assertEquals(
            anchoredIndex(rows, filterPanelRetainedAnchor(rows, FilterPanelCursor("g2", 2))),
            anchoredIndex(refreshed, filterPanelRetainedAnchor(refreshed, FilterPanelCursor("g2", 2)))
        )
    }

    @Test
    fun `an option removed under the cursor moves it to the row that took its place`() {
        val shrunk = filterPanelRows(
            allLabel,
            listOf(FilterChoice("g1", "Dramat"), FilterChoice("g3", "Komedia")),
            isLoading = false
        )

        val index = anchoredIndex(shrunk, filterPanelRetainedAnchor(shrunk, FilterPanelCursor("g2", 2)))
        assertEquals("g3", shrunk[index].id)
    }

    @Test
    fun `a long list is scrolled to and focused on its last entry`() {
        val many = (1..200).map { FilterChoice("id$it", "Option $it") }
        val rows = filterPanelRows(allLabel, many, isLoading = false)

        assertEquals(rows.lastIndex, anchoredIndex(rows, filterPanelEntryAnchor(rows, "id200")))
    }

    @Test
    fun `a reload never pulls the cursor out of the search field or the close button`() {
        assertEquals(FilterPanelAnchor.None, filterPanelRetainedAnchor(rows(), FilterPanelCursor()))
    }

    @Test
    fun `a cursor that left the rows is not tracked on a row any more`() {
        val onRow = FilterPanelCursor().focused("g2", 2)

        // The row the viewer came from reports the loss either before or after the search box takes
        // the cursor, and both orders have to end with no row tracked.
        assertNull(onRow.blurred("g2").rowId)
        assertEquals(FilterPanelAnchor.None, filterPanelRetainedAnchor(rows(), onRow.blurred("g2")))
        assertEquals("g2", onRow.blurred("g1").rowId)
        assertEquals("g3", onRow.focused("g3", 3).blurred("g2").rowId)
        assertEquals(FilterPanelCursor(), onRow.blurred("g2"))
    }

    @Test
    fun `back collapses the expanded search editor before it closes the panel`() {
        assertEquals(FilterPanelBack.CLOSE_SUB_OPTION, filterPanelBack(subOptionExpanded = true))
        assertEquals(FilterPanelBack.CLOSE_PANEL, filterPanelBack(subOptionExpanded = false))
    }

    @Test
    fun `the reset row clears the filter and is the highlighted one when nothing is chosen`() {
        assertNull(filterPanelRowSelection(FILTER_PANEL_ALL_ROW_ID))
        assertEquals("g1", filterPanelRowSelection("g1"))
        assertEquals(FILTER_PANEL_ALL_ROW_ID, filterPanelHighlightedRowId(null))
        assertEquals("g2", filterPanelHighlightedRowId("g2"))
    }

    @Test
    fun `searching narrows the rows without inventing options`() {
        assertEquals(choices, filterPanelVisibleChoices(choices, "  "))
        assertEquals(listOf("g2"), filterPanelVisibleChoices(choices, "EROty").map { it.id })
        assertEquals(
            listOf(allLabel, "Erotyczny", "Komedia"),
            filterPanelVisibleChoices(choices, "o").let { filterPanelRows(allLabel, it, false).map { row -> row.label } }
        )
    }

    @Test
    fun `the panel keeps the same rows and labels as the window it replaces`() {
        assertEquals(listOf(allLabel) + choices.map { it.name }, rows().map { it.label })
    }

    @Test
    fun `the docked panel leaves the list beside it readable`() {
        assertEquals(4, filterPanelGridColumns(pickerOpen = false))
        assertEquals(3, filterPanelGridColumns(pickerOpen = true))

        // 960 dp panel width budget, 48 dp of side padding each way, 12 dp between list and panel.
        val gridWidth = 960f - 2 * 48f - 12f - FILTER_PANEL_WIDTH_DP
        assertTrue(gridWidth / filterPanelGridColumns(pickerOpen = true) >= 160f)
        assertTrue(FILTER_PANEL_WIDTH_DP <= (960 - 2 * 48) / 2)
    }
}
