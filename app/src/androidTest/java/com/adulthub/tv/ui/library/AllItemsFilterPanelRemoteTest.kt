package com.adulthub.tv.ui.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.AdultHubTvTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The band the harness gives to the list and to the docked panel together. */
private const val HARNESS_ROW_TAG = "tv-harness-row"

/** The width of the television safe area the library tab is laid out for. */
private const val TELEVISION_WIDTH_DP = 960

/** The side padding the tab keeps inside that width. */
private const val TAB_SIDE_PADDING_DP = 48

/** Slack a layout pass may round a boundary by. */
private const val EDGE_SLACK_PX = 2f

/**
 * Drives the filter panel the library tab docks at the right edge, with the keys a remote sends.
 *
 * The controls used to be a window floating over the movie grid: the cursor could stay on a card the
 * window was covering, and the filters were unreachable from it. The harness below is the tab's shape, a
 * top bar with the `Filtry` button above a row that carries the list and, docked into that same row, the
 * one filter surface that is open. Every case presses a real key and asserts where the cursor ended up
 * and where the panel sits beside the list.
 *
 * BACK is absent for the reason given in `CatalogFilterPanelRemoteTest`: it reaches the app through the
 * activity's dispatcher, so its order of operations is asserted on the JVM by `CatalogFilterPanelFocusTest`.
 */
@RunWith(AndroidJUnit4::class)
class AllItemsFilterPanelRemoteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val strings = InstrumentationRegistry.getInstrumentation().targetContext
    private val filtersLabel = strings.getString(R.string.library_filters_button)
    private val favoritesLabel = strings.getString(R.string.library_filter_favorites)
    private val unwatchedLabel = strings.getString(R.string.library_filter_unwatched)
    private val allLabel = strings.getString(R.string.library_filter_all)
    private val genreLabel = strings.getString(R.string.library_filter_genre, allLabel)
    private val studioLabel = strings.getString(R.string.library_filter_studio, allLabel)
    private val performerLabel = strings.getString(R.string.library_filter_performer, allLabel)
    private val genreTitle = strings.getString(R.string.library_choose_genre)
    private val closeLabel = strings.getString(R.string.library_action_close)

    private val filtersButtonFocus = FocusRequester()
    private val panelFirstFocus = FocusRequester()
    private val gridFocus = FocusRequester()
    private val pickerFocusRequesters = CatalogFilter.entries.associateWith { FocusRequester() }

    /** The genre list the docked option list is given, in the order the tab hands it over. */
    private val genreOptions = listOf(
        FilterChoice("g1", "Drama"),
        FilterChoice("g2", "Erotic"),
        FilterChoice("g3", "Comedy")
    )

    private fun showLibraryTab(startSelected: String? = "g2") {
        composeRule.setContent {
            AdultHubTvTheme {
                LibraryHarness(startSelected = startSelected)
            }
        }
        composeRule.waitForIdle()
    }

    /**
     * The library tab with the panel docked into its row: the list keeps the space the panel did not
     * take, exactly one filter surface occupies the slot, and the cursor hand-offs run on the same
     * production rules the tab uses. The row is as wide as the television safe area rather than as wide
     * as the emulator window, so the list is the neighbour a remote finds on a television.
     */
    @Composable
    private fun LibraryHarness(startSelected: String?) {
        var filtersOpen by remember { mutableStateOf(false) }
        var picker by remember { mutableStateOf<CatalogFilter?>(null) }
        var focusPanel by remember { mutableStateOf(false) }
        var returnToTrigger by remember { mutableStateOf(false) }
        var awaitingPicker by remember { mutableStateOf<CatalogFilter?>(null) }
        var selected by remember { mutableStateOf(startSelected) }
        var state by remember { mutableStateOf(AllItemsTabState()) }
        val slot = filterPanelSlot(filtersOpen, picker)
        val handCursorOver: (FilterPanelExit) -> Boolean = { exit ->
            when (exit) {
                FilterPanelExit.TO_TRIGGER -> {
                    returnToTrigger = true
                    filtersOpen = false
                }

                FilterPanelExit.TO_GRID, FilterPanelExit.STAY -> Unit
            }
            filterControlsExitConsumed(exit)
        }

        // The emulator window is a phone while the library tab is a television, and the phone window is
        // narrower than the docked panel: laid out at the window width the list collapses to nothing and
        // the cursor has no neighbour to walk to. The tab is laid out at the width it is designed for,
        // with the padding it uses on a television.
        Column(
            modifier = Modifier
                .requiredWidth(TELEVISION_WIDTH_DP.dp)
                .fillMaxHeight()
                .padding(horizontal = TAB_SIDE_PADDING_DP.dp)
        ) {
            FiltersTrigger(
                open = filtersOpen,
                armedToReturn = returnToTrigger,
                onServed = { returnToTrigger = false },
                onOpen = {
                    focusPanel = true
                    filtersOpen = true
                },
                onClose = {
                    returnToTrigger = true
                    filtersOpen = false
                }
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag(HARNESS_ROW_TAG),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ListColumn(modifier = Modifier.weight(1f))
                AnimatedVisibility(
                    visible = slot != FilterPanelSlot.NONE,
                    enter = slideInHorizontally { fullWidth -> fullWidth } + fadeIn(),
                    exit = slideOutHorizontally { fullWidth -> fullWidth } + fadeOut(),
                    modifier = Modifier.fillMaxHeight()
                ) {
                    val opened = picker
                    if (opened != null) {
                        DockedPicker(
                            selected = selected,
                            onPick = { id ->
                                selected = id
                                awaitingPicker = opened
                                picker = null
                            },
                            onDismiss = {
                                awaitingPicker = opened
                                picker = null
                            }
                        )
                    } else {
                        DockedControls(
                            state = state,
                            focusFirst = focusPanel,
                            onFirstServed = { focusPanel = false },
                            pickerToFocus = awaitingPicker,
                            onPickerFocusServed = { awaitingPicker = null },
                            onExitEdge = { direction ->
                                controlsEdgeOf(direction)?.let { edge ->
                                    handCursorOver(filterControlsExit(edge, hasGridItems = true))
                                } ?: true
                            },
                            onOpenPicker = { catalogFilter -> picker = catalogFilter },
                            onToggleFavorites = { state = state.copy(favoritesOnly = !state.favoritesOnly) },
                            onToggleUnwatched = { state = state.copy(unwatchedOnly = !state.unwatchedOnly) }
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun FiltersTrigger(
        open: Boolean,
        armedToReturn: Boolean,
        onServed: () -> Unit,
        onOpen: () -> Unit,
        onClose: () -> Unit
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvSecondaryButton(
                onClick = { if (open) onClose() else onOpen() },
                modifier = Modifier
                    .height(36.dp)
                    .focusRequester(filtersButtonFocus)
                    .focusOnAttach(filtersButtonFocus, armed = armedToReturn, onServed = onServed)
            ) {
                Text(filtersLabel)
            }
        }
    }

    @Composable
    private fun ListColumn(modifier: Modifier = Modifier) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TvSecondaryButton(onClick = {}, modifier = Modifier.focusRequester(gridFocus)) {
                Text("Poster")
            }
            TvSecondaryButton(onClick = {}) {
                Text("Second card")
            }
        }
    }

    @Composable
    private fun DockedControls(
        state: AllItemsTabState,
        focusFirst: Boolean,
        onFirstServed: () -> Unit,
        pickerToFocus: CatalogFilter?,
        onPickerFocusServed: () -> Unit,
        onExitEdge: (FocusDirection) -> Boolean,
        onOpenPicker: (CatalogFilter) -> Unit,
        onToggleFavorites: () -> Unit,
        onToggleUnwatched: () -> Unit
    ) {
        AllItemsSideFilterPanel(
            state = state,
            firstFocusRequester = panelFirstFocus,
            pickerFocusRequesters = pickerFocusRequesters,
            focusFirstControl = focusFirst,
            onFocusFirstServed = onFirstServed,
            pickerToFocus = pickerToFocus,
            onPickerFocusServed = onPickerFocusServed,
            // The rules say which edge the panel keeps and which one the key finishes walking itself.
            onExitDirection = onExitEdge,
            onToggleFavorites = onToggleFavorites,
            onToggleUnwatched = onToggleUnwatched,
            onSelectQuality = {},
            onDurationFilterChange = {},
            onOpenPicker = onOpenPicker
        )
    }

    @Composable
    private fun DockedPicker(
        selected: String?,
        onPick: (String?) -> Unit,
        onDismiss: () -> Unit
    ) {
        CatalogFilterPanel(
            title = genreTitle,
            options = genreOptions,
            selectedId = selected,
            isLoading = false,
            onDismiss = onDismiss,
            onSelect = onPick,
            modifier = Modifier.fillMaxHeight()
        )
    }

    private fun controlsEdgeOf(direction: FocusDirection): FilterPanelEdge? = when (direction) {
        FocusDirection.Up -> FilterPanelEdge.UP
        FocusDirection.Down -> FilterPanelEdge.DOWN
        FocusDirection.Left -> FilterPanelEdge.LEFT
        FocusDirection.Right -> FilterPanelEdge.RIGHT
        else -> null
    }

    private fun openFiltersPanel() {
        showLibraryTab()
        select(filtersLabel)
    }

    private fun pressOn(label: String, key: Key) {
        composeRule.onNode(hasText(label)).performKeyInput { pressKey(key) }
        composeRule.waitForIdle()
    }

    /** TV components are activated through their semantics action, the way a remote select lands. */
    private fun select(label: String) {
        composeRule.onNode(hasText(label) and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
    }

    private fun pressDownOnFocusedControl() {
        composeRule.onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        composeRule.waitForIdle()
    }

    private fun hasFocusOn(label: String): Boolean = runCatching {
        composeRule.onNode(hasText(label)).assertIsFocused()
    }.isSuccess

    /** Walks the D-pad down from wherever the cursor is until [label] has it, and returns the presses. */
    private fun walkDownTo(label: String, maxSteps: Int): Int {
        repeat(maxSteps) { step ->
            if (hasFocusOn(label)) return step
            pressDownOnFocusedControl()
        }
        error("the cursor never reached \"$label\"")
    }

    /**
     * Puts the cursor on the first catalog button. The buttons are walked from the bottom because a
     * section above them is a row of buttons, and the remote lands on the closest one, not on the first.
     */
    private fun focusFirstCatalogButton() {
        walkDownTo(performerLabel, maxSteps = 12)
        pressOn(performerLabel, Key.DirectionUp)
        composeRule.onNodeWithText(studioLabel).assertIsFocused()
        pressOn(studioLabel, Key.DirectionUp)
        composeRule.onNodeWithText(genreLabel).assertIsFocused()
    }

    private fun boundsOf(label: String): Rect = composeRule.onNode(hasText(label)).fetchSemanticsNode().boundsInRoot

    /** The docked panel's own surface, not one of the controls inside it. */
    private fun panelBounds(): Rect = composeRule.onNodeWithTag(FILTER_PANEL_TEST_TAG).fetchSemanticsNode().boundsInRoot

    /** The band the list and the docked panel share, i.e. the space the panel has to fill. */
    private fun rowBounds(): Rect = composeRule.onNodeWithTag(HARNESS_ROW_TAG).fetchSemanticsNode().boundsInRoot

    /** [dp] in pixels, plus the rounding slack of a layout pass. */
    private fun insetPx(dp: Float): Float = dp * strings.resources.displayMetrics.density + EDGE_SLACK_PX

    /** The docked controls give up 16 dp under their own background, so they stop that far short. */
    private fun panelBottomInsetPx(): Float = insetPx(16f)

    @Test
    fun pressingFiltersDocksThePanelAtTheRightEdgeAndTakesTheCursor() {
        openFiltersPanel()

        // OK on the button puts the cursor on the first control instead of leaving it on the cards.
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()
        composeRule.onNodeWithText("Poster").assertIsNotFocused()

        // The panel is docked beside the list rather than over it, and fills the height the row has.
        val panel = panelBounds()
        val list = boundsOf("Poster")
        val row = rowBounds()
        val coversList = panel.left < list.right && list.left < panel.right &&
            panel.top < list.bottom && list.top < panel.bottom
        assertFalse("the panel covers the list: $panel vs $list", coversList)
        assertTrue("the panel is not beside the list: $panel vs $list", panel.left >= list.right)
        assertTrue("the panel stops short of the edge of its space: $panel vs $row", panel.right >= row.right - EDGE_SLACK_PX)
        assertTrue("the panel does not fill the height it has: $panel vs $row", panel.bottom >= row.bottom - panelBottomInsetPx())
        assertTrue("the panel does not start at the top of its space: $panel vs $row", panel.top <= row.top + EDGE_SLACK_PX)
        assertTrue("the last control is inside the panel: $panel", panel.contains(boundsOf(performerLabel).center))
    }

    @Test
    fun theRemoteWalksDownEveryFilterControlOfThePanel() {
        openFiltersPanel()
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()

        val presses = walkDownTo(performerLabel, maxSteps = 12)

        // Quality and duration sections sit in between, so the catalog buttons are not one press away.
        assertTrue("the catalog buttons were only $presses presses away", presses > 3)
        pressOn(performerLabel, Key.DirectionUp)
        composeRule.onNodeWithText(studioLabel).assertIsFocused()
    }

    @Test
    fun theDockedControlsKeepTheCursorAtTheirRightEdge() {
        openFiltersPanel()

        pressOn(favoritesLabel, Key.DirectionRight)
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()
        composeRule.onNodeWithText("Poster").assertIsNotFocused()

        // Down still walks the options, and the panel keeps the cursor at its own edge afterwards.
        pressOn(favoritesLabel, Key.DirectionDown)
        composeRule.onNodeWithText(unwatchedLabel).assertIsFocused()
        pressOn(unwatchedLabel, Key.DirectionRight)
        composeRule.onNodeWithText(unwatchedLabel).assertIsFocused()
    }

    @Test
    fun leftHandsTheCursorToTheListAndKeepsThePanelDocked() {
        openFiltersPanel()

        pressOn(favoritesLabel, Key.DirectionLeft)

        // The list is the neighbour on the left, so the key walks the cursor there itself and the
        // panel stays docked beside it instead of closing behind the cursor.
        composeRule.onNodeWithText("Poster").assertIsFocused()
        composeRule.onNodeWithText(performerLabel).assertExists()
    }

    @Test
    fun reopeningThePanelPutsTheCursorBackInsideIt() {
        openFiltersPanel()
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()

        select(filtersLabel)
        composeRule.onNodeWithText(filtersLabel).assertIsFocused()

        select(filtersLabel)
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()
        composeRule.onNodeWithText("Poster").assertIsNotFocused()
    }

    @Test
    fun togglingAFilterKeepsTheCursorOnTheControlThatWasPressed() {
        openFiltersPanel()

        select(favoritesLabel)

        // Applying a filter rebuilds the panel around the cursor, which has to stay on the control.
        composeRule.onNodeWithText(favoritesLabel).assertIsFocused()
    }

    @Test
    fun openingACatalogListFromThePanelFocusesTheOptionChosenNow() {
        openFiltersPanel()
        focusFirstCatalogButton()

        select(genreLabel)

        // The option list takes the same docked slot and the cursor arrives on the chosen entry at once.
        composeRule.onNodeWithText(genreTitle).assertExists()
        composeRule.onNodeWithText("Erotic").assertIsFocused()
        composeRule.onNodeWithText(favoritesLabel).assertDoesNotExist()
    }

    @Test
    fun closingACatalogListHandsTheCursorBackToTheButtonThatOpenedIt() {
        openFiltersPanel()
        focusFirstCatalogButton()
        select(genreLabel)
        composeRule.onNodeWithText("Erotic").assertIsFocused()

        select(closeLabel)

        // Back onto the button the viewer came from, with the controls still docked in the same slot.
        composeRule.onNodeWithText(genreLabel).assertIsFocused()
        composeRule.onNodeWithText(favoritesLabel).assertExists()
        composeRule.onNodeWithText(genreTitle).assertDoesNotExist()
    }
}
