package com.adulthub.tv.ui.components

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.adulthub.tv.ui.theme.AdultHubTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Covers the shared inline-edit state machine used by every TV text field: the field shows its
 * hint until it is activated, then hands focus to an editor that accepts D-pad/keyboard input.
 */
@RunWith(AndroidJUnit4::class)
class TvTextFieldEditingTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun theFieldShowsTheHintUntilItIsActivated() {
        composeRule.setContent {
            AdultHubTvTheme {
                TvTextField(
                    value = "",
                    onValueChange = {},
                    label = "Query",
                    hint = "Search"
                )
            }
        }

        composeRule.onNodeWithText("Search").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test
    fun activatingTheFieldAcceptsTypedText() {
        val value = mutableStateOf("")
        composeRule.setContent {
            AdultHubTvTheme {
                TvTextField(
                    value = value.value,
                    onValueChange = { value.value = it },
                    label = "Query",
                    hint = "Search"
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("Search") and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()

        composeRule.onNode(hasSetTextAction()).performTextInput("matrix")
        composeRule.waitForIdle()

        assertEquals("matrix", value.value)

        composeRule.runOnIdle { value.value = "" }
        composeRule.onNode(hasSetTextAction()).performTextInput("alien")
        composeRule.waitForIdle()

        assertEquals("alien", value.value)
    }
}
