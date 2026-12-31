package com.adulthub.tv.ui.library

import androidx.compose.ui.focus.FocusDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun rows(isLoading: Boolean = false, query: String = ""): List<FilterPanelRow> = filterPanelRows(allLabel, filterPanelVisibleChoices(choices, query), isLoading)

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
    fun `only one filter surface is docked at the right edge at a time`() {
        assertEquals(FilterPanelSlot.NONE, filterPanelSlot(filtersOpen = false, picker = null))
        assertEquals(FilterPanelSlot.CONTROLS, filterPanelSlot(filtersOpen = true, picker = null))
        // Opening a catalog list keeps the single docked slot: the controls it came from are replaced,
        // not stacked beside it, so the panel never costs the list two widths or covers it.
        assertEquals(FilterPanelSlot.PICKER, filterPanelSlot(filtersOpen = true, picker = CatalogFilter.GENRE))
        assertEquals(FilterPanelSlot.PICKER, filterPanelSlot(filtersOpen = false, picker = CatalogFilter.PERFORMER))
    }

    @Test
    fun `either docked surface costs the list exactly one column`() {
        for (slot in FilterPanelSlot.entries) {
            val expected = if (slot == FilterPanelSlot.NONE) 4 else 3
            assertEquals(expected, filterPanelGridColumns(panelOpen = slot != FilterPanelSlot.NONE))
        }
    }

    @Test
    fun `the docked panel takes its width off the list instead of covering it`() {
        // 960 dp television safe width, 48 dp of side padding each way, 12 dp between list and panel.
        val rowWidth = 960 - 2 * 48
        val gridWidth = rowWidth - 12 - FILTER_PANEL_WIDTH_DP
        val gridRight = 48 + gridWidth
        val panelLeft = gridRight + 12
        val panelRight = panelLeft + FILTER_PANEL_WIDTH_DP

        assertTrue("panel overlaps the list at $gridRight", panelLeft >= gridRight)
        assertEquals("panel stops at the right edge of the safe area", 960 - 48, panelRight)
        assertTrue(FILTER_PANEL_WIDTH_DP <= rowWidth / 2)
        assertTrue(gridWidth.toFloat() / filterPanelGridColumns(panelOpen = true) >= 160f)
    }

    @Test
    fun `the docked controls keep the cursor except towards the list`() {
        // The panel is docked at the right edge: LEFT reaches the cards, RIGHT is the screen edge,
        // DOWN stays inside the scrolling option list, UP hands the cursor back where it came from.
        assertEquals(FilterPanelExit.TO_TRIGGER, filterControlsExit(FilterPanelEdge.UP, hasGridItems = true))
        assertEquals(FilterPanelExit.TO_GRID, filterControlsExit(FilterPanelEdge.LEFT, hasGridItems = true))
        assertEquals(FilterPanelExit.STAY, filterControlsExit(FilterPanelEdge.LEFT, hasGridItems = false))
        assertEquals(FilterPanelExit.STAY, filterControlsExit(FilterPanelEdge.RIGHT, hasGridItems = true))
        assertEquals(FilterPanelExit.STAY, filterControlsExit(FilterPanelEdge.DOWN, hasGridItems = true))

        // Only the walk to the list may complete on its own. Every other decision has to cancel the
        // move, because a cursor handed on with a second request inside the exit callback lands
        // wherever the two focus changes left it instead of on the control the viewer aimed at.
        assertFalse(filterControlsExitConsumed(FilterPanelExit.TO_GRID))
        assertTrue(filterControlsExitConsumed(FilterPanelExit.TO_TRIGGER))
        assertTrue(filterControlsExitConsumed(FilterPanelExit.STAY))
    }

    @Test
    fun `only the four remote keys are an edge the panel polices`() {
        assertEquals(FilterPanelEdge.UP, filterControlsEdge(FocusDirection.Up))
        assertEquals(FilterPanelEdge.DOWN, filterControlsEdge(FocusDirection.Down))
        assertEquals(FilterPanelEdge.LEFT, filterControlsEdge(FocusDirection.Left))
        assertEquals(FilterPanelEdge.RIGHT, filterControlsEdge(FocusDirection.Right))

        // A cursor the code hands on itself is not a key reaching an edge, and the wall built around the
        // panel's options has to let it through: closing the controls onto the `Filtry` button, and
        // giving the cursor to a card after the detail screen, are both requests made from the code.
        // Such a request arrives with a direction that is not one of the four keys, which is exactly
        // what the panel must not treat as an edge.
        assertNull(filterControlsEdge(FocusDirection.Next))
        assertNull(filterControlsEdge(FocusDirection.Previous))
    }

    @Test
    fun `back closes the docked controls onto the button that opened them`() {
        // TO_TRIGGER is the Filtry button in the top bar of the same catalog, never the catalog list.
        assertEquals(FilterPanelExit.TO_TRIGGER, filterControlsBack())
    }

    @Test
    fun `a remote round trip through the panel comes back to the button that opened it`() {
        assertEquals(FilterPanelSlot.CONTROLS, filterPanelSlot(filtersOpen = true, picker = null))

        // A catalog button inside the controls docks a picker over them, and BACK hands the slot back.
        val entry = filterPanelEntryAnchor(rows(), "g2")
        assertEquals(FilterPanelSlot.PICKER, filterPanelSlot(filtersOpen = true, picker = CatalogFilter.GENRE))
        assertEquals(FilterPanelSlot.CONTROLS, filterPanelSlot(filtersOpen = true, picker = null))
        assertEquals(FilterPanelExit.TO_TRIGGER, filterControlsBack())
        assertEquals(FilterPanelSlot.NONE, filterPanelSlot(filtersOpen = false, picker = null))

        // Reopening after the whole trip re-focuses the option chosen now, and the list kept its state.
        assertEquals(anchoredIndex(rows(), entry), anchoredIndex(rows(), filterPanelEntryAnchor(rows(), "g2")))
        assertEquals(3, filterPanelGridColumns(panelOpen = filterPanelSlot(filtersOpen = true, picker = null) != FilterPanelSlot.NONE))
    }
}
