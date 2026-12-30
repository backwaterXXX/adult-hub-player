package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.tv.material3.Text
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.AdultHubTvTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the docked catalog filter panel with the keys a remote sends, on a real device.
 *
 * The panel replaced a `Dialog`, and the failure guarded here is the hand-off: the D-pad request used
 * to be issued while the option list did not exist yet, so pressing OK left the cursor in the movie
 * grid. Each case presses a real key and asserts where the cursor ended up.
 *
 * BACK is deliberately absent: it reaches the app through the activity's dispatcher rather than as a
 * key event on a node, so its order of operations is covered on the JVM by `CatalogFilterPanelFocusTest`.
 */
@RunWith(AndroidJUnit4::class)
class CatalogFilterPanelRemoteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val genreOptions = listOf(
        FilterChoice("g1", "Drama"),
        FilterChoice("g2", "Erotic"),
        FilterChoice("g3", "Comedy")
    )

    /**
     * The screen shape the panel lives in: a focusable column of cards on the left with the picker
     * button among them, and the option list docked in the same row once that button is pressed.
     * Choosing an option closes the panel, exactly as the library tab wires it.
     */
    private fun showLibraryWithPicker(startSelected: String?) {
        composeRule.setContent {
            AdultHubTvTheme {
                var open by remember { mutableStateOf(false) }
                var selected by remember { mutableStateOf(startSelected) }
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvSecondaryButton(onClick = { open = true }) { Text("Choose genre") }
                            TvSecondaryButton(onClick = { open = false }) { Text("Poster") }
                        }
                    }
                    if (open) {
                        CatalogFilterPanel(
                            title = "Genre",
                            options = genreOptions,
                            selectedId = selected,
                            isLoading = false,
                            onDismiss = { open = false },
                            onSelect = {
                                selected = it
                                open = false
                            }
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openPicker() {
        select("Choose genre")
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

    @Test
    fun pressingThePickerButtonPutsTheCursorOnTheChosenOption() {
        showLibraryWithPicker(startSelected = "g2")
        composeRule.onNodeWithText("Genre").assertDoesNotExist()

        openPicker()

        composeRule.onNodeWithText("Genre").assertIsDisplayed()
        composeRule.onNodeWithText("Erotic").assertIsFocused()
        // The card column beside the panel must not keep the cursor from before the panel opened.
        composeRule.onNodeWithText("Poster").assertIsNotFocused()
    }

    @Test
    fun theArrowKeysWalkThroughTheOptions() {
        showLibraryWithPicker(startSelected = "g1")
        openPicker()
        composeRule.onNodeWithText("Drama").assertIsFocused()

        pressOn("Drama", Key.DirectionDown)
        composeRule.onNodeWithText("Erotic").assertIsFocused()

        pressOn("Erotic", Key.DirectionUp)
        composeRule.onNodeWithText("Drama").assertIsFocused()
    }

    @Test
    fun theCardsBesideThePanelNeverTakeTheCursor() {
        showLibraryWithPicker(startSelected = "g1")
        openPicker()

        pressOn("Drama", Key.DirectionRight)

        composeRule.onNodeWithText("Poster").assertIsNotFocused()
        composeRule.onNodeWithText("Drama").assertIsFocused()
    }

    @Test
    fun everyOpeningPutsTheCursorOnTheOptionThatIsChosenNow() {
        showLibraryWithPicker(startSelected = null)
        openPicker()
        composeRule.onNodeWithText("All").assertIsFocused()

        // The viewer picks an option, which closes the panel, and opens the picker again afterwards.
        select("Comedy")
        composeRule.onNodeWithText("Genre").assertDoesNotExist()

        openPicker()
        composeRule.onNodeWithText("Comedy").assertIsFocused()

        // The panel's own control closes it and the next opening is served the same way.
        select("Close")
        composeRule.onNodeWithText("Genre").assertDoesNotExist()

        openPicker()
        composeRule.onNodeWithText("Comedy").assertIsFocused()
    }
}
