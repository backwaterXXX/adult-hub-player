package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.AdultHubTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The width of the television safe area the library tab is laid out for. */
private const val TELEVISION_WIDTH_DP = 960

/**
 * Drives the Random tab with the keys a remote sends, on the production tab composable.
 *
 * The random grid has no automatic pagination: a viewer who walks to the end of it has to find a
 * focusable `Load More Movies` tile, and a walk that stops short of it is the failure this tab keeps
 * hitting - a sample emptied by filters, or a refill that stopped early, used to leave the grid with
 * no next step at all. Every case here presses a real key or the semantics action a remote `OK`
 * produces, so the affordance is checked where it is actually laid out.
 *
 * BACK is absent for the reason given in `CatalogFilterPanelRemoteTest`: it reaches the app through the
 * activity's dispatcher, so its order of operations is asserted on the JVM instead.
 */
@RunWith(AndroidJUnit4::class)
class RandomTabRemoteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val strings = InstrumentationRegistry.getInstrumentation().targetContext
    private val shuffleLabel = strings.getString(R.string.library_shuffle)
    private val surpriseLabel = strings.getString(R.string.home_play_random)
    private val loadMoreLabel = strings.getString(R.string.library_load_more_movies)
    private val loadingMoreLabel = strings.getString(R.string.library_loading_more_movies)
    private val emptyLabel = strings.getString(R.string.library_random_empty)
    private val retryLabel = strings.getString(R.string.action_retry)

    /** The harness button the cursor starts on, so the walk into the tab is a real D-pad walk. */
    private val entryLabel = "Cursor entry"
    private val entryFocus = FocusRequester()

    private var shuffles = 0
    private var surprises = 0
    private var moreRequests = 0
    private var retries = 0
    private var sortRequests = 0

    private fun showRandomTab(state: AllItemsTabState, random: Boolean = true) {
        composeRule.setContent {
            AdultHubTvTheme {
                // The emulator window is a phone while the tab is a television: laid out at the phone
                // width the grid loses its columns and the cursor has no neighbour to walk to.
                Column(
                    modifier = Modifier
                        .requiredWidth(TELEVISION_WIDTH_DP.dp)
                        .fillMaxHeight()
                ) {
                    TvSecondaryButton(
                        onClick = {},
                        modifier = Modifier
                            .height(36.dp)
                            .focusRequester(entryFocus)
                            .focusOnAttach(entryFocus, armed = true)
                    ) {
                        Text(entryLabel)
                    }
                    AllItemsTab(
                        state = state,
                        modifier = Modifier.weight(1f),
                        isRandom = random,
                        onMovieClick = {},
                        onLoadMore = { moreRequests += 1 },
                        onRetry = { retries += 1 },
                        onSortChange = { _, _ -> sortRequests += 1 },
                        onToggleFavorites = {},
                        onToggleUnwatched = {},
                        onSelectGenre = {},
                        onSelectStudio = {},
                        onSelectPerformer = {},
                        onLoadGenres = {},
                        onLoadStudios = {},
                        onLoadPerformers = {},
                        onSurpriseMe = { surprises += 1 },
                        getImageUrl = { item -> "https://example.test/${item.id}.jpg" },
                        onShuffle = { shuffles += 1 }
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun sample(items: Int, hasMore: Boolean = true, isLoadingMore: Boolean = false) = AllItemsTabState(
        items = (1..items).map { TvItem(id = "m-$it", title = "Movie $it") },
        rawItems = (1..items).map { TvItem(id = "m-$it", title = "Movie $it") },
        totalCount = if (hasMore) 500 else items,
        startIndex = 0,
        nextStartIndex = items,
        hasMore = hasMore,
        isLoadingMore = isLoadingMore
    )

    /** The remote `OK`: TV components are activated through their semantics action. */
    private fun select(label: String) {
        composeRule.onNode(hasText(label) and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
    }

    private fun hasFocusOn(label: String): Boolean = runCatching {
        composeRule.onNodeWithText(label).assertIsDisplayed()
        composeRule.onNode(hasText(label) and isFocused()).assertExists()
    }.isSuccess

    /** Walks the D-pad down from wherever the cursor is until [label] has it. */
    private fun walkDownTo(label: String, maxSteps: Int) {
        repeat(maxSteps) {
            if (hasFocusOn(label)) return
            composeRule.onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
            composeRule.waitForIdle()
        }
        error("the cursor never reached \"$label\"")
    }

    @Test
    fun theRandomTabGivesTheRemoteOneConsciousRefreshAndNoSortControl() {
        showRandomTab(sample(items = 6))

        select(shuffleLabel)

        assertEquals(1, shuffles)
        // The sample already is the surprise, so the tab keeps exactly one conscious-refresh control.
        // A second `Surprise me` here would be a second draw path with its own seed handling.
        composeRule.onNodeWithText(surpriseLabel).assertDoesNotExist()
        assertEquals(0, surprises)
        // The order is random by definition, so neither the sort button nor its direction may show.
        composeRule.onNodeWithText("Sort:", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText(strings.getString(R.string.library_sort_order_desc)).assertDoesNotExist()
        assertEquals(0, sortRequests)
    }

    @Test
    fun theSurpriseControlBelongsToTheOtherTabAndStaysReachableThere() {
        showRandomTab(sample(items = 6), random = false)

        select(surpriseLabel)

        // The Random tab has no `Surprise me`, and the tab it does belong to keeps it: the two
        // affordances are separate entry points, each wired to the filters of the tab showing it.
        assertEquals(1, surprises)
        assertEquals(0, shuffles)
    }

    @Test
    fun theCursorWalksTheGridToTheLoadMoreTileAndOkAsksForTheNextSample() {
        showRandomTab(sample(items = 6))

        walkDownTo(loadMoreLabel, maxSteps = 24)
        select(loadMoreLabel)

        assertEquals(1, moreRequests)
        // The tile is a full-width stop after the last card, so it cannot be walked past sideways.
        composeRule.onNodeWithText(loadMoreLabel).assertIsDisplayed()
    }

    @Test
    fun anExhaustedCatalogueTakesTheWayForwardAwayInsteadOfOfferingADeadPress() {
        showRandomTab(sample(items = 6, hasMore = false))

        composeRule.onNodeWithText(loadMoreLabel).assertDoesNotExist()
        composeRule.onNodeWithText("Movie 6").assertIsDisplayed()
        assertEquals(0, moreRequests)
    }

    @Test
    fun aFilterThatEmptiedEveryLoadedPageStillOffersTheWayForward() {
        // Exactly what the tab reports when a filter matches nothing in the pages walked so far while
        // the catalogue is bigger: the grid is empty, the walk is not finished.
        showRandomTab(AllItemsTabState(items = emptyList(), rawItems = emptyList(), totalCount = 500, hasMore = true))

        composeRule.onNodeWithText(emptyLabel).assertIsDisplayed()
        select(loadMoreLabel)

        assertEquals(1, moreRequests)
    }

    @Test
    fun whileTheNextSampleIsLoadingTheTileReportsItInsteadOfAcceptingAnotherPress() {
        showRandomTab(sample(items = 6, isLoadingMore = true))

        composeRule.onNodeWithText(loadMoreLabel).assertDoesNotExist()
        composeRule.onNodeWithText(loadingMoreLabel).assertIsDisplayed()
        assertEquals(0, moreRequests)
    }

    @Test
    fun aFailedLoadHandsTheTabToRetryInsteadOfAnEmptyGrid() {
        showRandomTab(AllItemsTabState(items = emptyList(), errorMessage = "Failed to load movies", hasMore = true))

        composeRule.onNodeWithText(emptyLabel).assertDoesNotExist()
        composeRule.onNodeWithText(retryLabel).assertIsDisplayed()
        select(retryLabel)

        // Retry on this tab is a fresh draw, which is what a conscious refresh has to be.
        assertEquals(1, retries)
        assertEquals(0, moreRequests)
    }
}
