package com.adulthub.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * The "display text until the viewer activates the field, then edit in place" state machine used
 * by every TV text field. It keeps the D-pad focus hand-off in one place: activating the field
 * moves focus into the editor, and the editor leaves edit mode as soon as focus moves away.
 */
@Stable
class TvInlineEditState internal constructor(
    private val savedEditingState: MutableState<Boolean>
) {
    var isEditing by savedEditingState
    var editorHadFocus by mutableStateOf(false)
        private set
    val editFocusRequester = FocusRequester()

    fun startEditing() {
        editorHadFocus = false
        isEditing = true
    }

    /** Collapses the editor back to the display text, for a remote that asks to go back first. */
    fun stopEditing() {
        editorHadFocus = false
        isEditing = false
    }

    fun onEditorFocusChanged(isFocused: Boolean) {
        if (isFocused) {
            editorHadFocus = true
        } else if (editorHadFocus) {
            editorHadFocus = false
            isEditing = false
        }
    }
}

@Composable
fun rememberTvInlineEditState(vararg inputs: Any?): TvInlineEditState {
    val editing = rememberSaveable(*inputs) { mutableStateOf(false) }
    val state = remember(editing) { TvInlineEditState(editing) }
    LaunchedEffect(state.isEditing) {
        if (state.isEditing) runCatching { state.editFocusRequester.requestFocus() }
    }
    return state
}
