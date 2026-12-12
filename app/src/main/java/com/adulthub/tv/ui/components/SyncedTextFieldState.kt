package com.adulthub.tv.ui.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow

@Composable
internal fun rememberSyncedTextFieldState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val state = remember { TextFieldState(value) }
    val currentOnValueChange = rememberUpdatedState(onValueChange)
    var lastReportedText by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        // A ViewModel echo may arrive after the next keystroke. Preserve that edit.
        if (value != lastReportedText) {
            lastReportedText = value
            if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { text ->
            if (text != lastReportedText) {
                lastReportedText = text
                currentOnValueChange.value(text)
            }
        }
    }
    return state
}
