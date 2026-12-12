package com.adulthub.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField as TouchOutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.ui.theme.CardSurface
import com.adulthub.tv.ui.theme.CardSurfaceFocused
import com.adulthub.tv.ui.theme.FocusBorder
import com.adulthub.tv.ui.theme.TextMuted
import com.adulthub.tv.ui.theme.TextPrimary
import com.adulthub.tv.ui.theme.TextSecondary

@Composable
fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    hint: String = "",
    password: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onDone: ((String) -> Unit)? = null
) {
    val fieldState = rememberSyncedTextFieldState(value, onValueChange)
    val onKeyboardAction = onDone?.let { submit ->
        KeyboardActionHandler { submit(fieldState.text.toString()) }
    }
    if (LocalTouchUi.current) {
        TouchTextField(fieldState, label, modifier.fillMaxWidth(), hint, password, keyboardOptions, onKeyboardAction)
        return
    }
    var isFocused by remember { mutableStateOf(false) }
    val editState = rememberTvInlineEditState()

    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (isFocused || editState.isEditing) FocusBorder else TextSecondary,
            modifier = Modifier.padding(bottom = 6.dp)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    color = if (isFocused) CardSurfaceFocused else CardSurface,
                    shape = RoundedCornerShape(8.dp)
                )
                .border(
                    width = if (isFocused) 2.dp else 1.dp,
                    color = if (isFocused) FocusBorder else Color(0xFF333333),
                    shape = RoundedCornerShape(8.dp)
                )
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            if (editState.isEditing) {
                val editorModifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(editState.editFocusRequester)
                    .onFocusChanged {
                        isFocused = it.isFocused
                        editState.onEditorFocusChanged(it.isFocused)
                    }
                val editorStyle = TextStyle(color = TextPrimary, fontSize = 16.sp)
                val cursor = SolidColor(FocusBorder)
                val decorator = TextFieldDecorator { innerTextField ->
                    Box {
                        if (fieldState.text.isEmpty() && hint.isNotEmpty()) {
                            Text(text = hint, style = TextStyle(color = TextMuted, fontSize = 16.sp))
                        }
                        innerTextField()
                    }
                }
                if (password) {
                    BasicSecureTextField(
                        state = fieldState,
                        modifier = editorModifier,
                        textStyle = editorStyle,
                        cursorBrush = cursor,
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        keyboardOptions = keyboardOptions,
                        onKeyboardAction = onKeyboardAction,
                        decorator = decorator
                    )
                } else {
                    BasicTextField(
                        state = fieldState,
                        modifier = editorModifier,
                        textStyle = editorStyle,
                        cursorBrush = cursor,
                        keyboardOptions = keyboardOptions,
                        onKeyboardAction = onKeyboardAction,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        decorator = decorator
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { editState.startEditing() }
                        .onFocusChanged { isFocused = it.isFocused }
                ) {
                    val displayValue = if (password) "•".repeat(value.length) else value
                    Text(
                        text = displayValue.ifEmpty { hint },
                        style = TextStyle(
                            color = if (displayValue.isEmpty()) TextMuted else TextPrimary,
                            fontSize = 16.sp
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun TouchTextField(
    state: TextFieldState,
    label: String,
    modifier: Modifier,
    hint: String,
    password: Boolean,
    keyboardOptions: KeyboardOptions,
    onKeyboardAction: KeyboardActionHandler?
) {
    if (password) {
        OutlinedSecureTextField(
            state = state,
            modifier = modifier,
            label = { androidx.compose.material3.Text(label) },
            placeholder = if (hint.isEmpty()) null else ({ androidx.compose.material3.Text(hint) }),
            textObfuscationMode = TextObfuscationMode.Hidden,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction
        )
    } else {
        TouchOutlinedTextField(
            state = state,
            modifier = modifier,
            label = { androidx.compose.material3.Text(label) },
            placeholder = if (hint.isEmpty()) null else ({ androidx.compose.material3.Text(hint) }),
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            lineLimits = TextFieldLineLimits.SingleLine
        )
    }
}
