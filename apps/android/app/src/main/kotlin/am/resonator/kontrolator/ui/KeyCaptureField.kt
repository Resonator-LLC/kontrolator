//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  KeyCaptureField.kt
//
//  An invisible text field whose only job is to raise the soft keyboard and
//  forward every keystroke to the target. It never accumulates text: what the
//  operator types goes to the target machine, not into the phone.
//
//  A zero-width sentinel keeps the field non-empty so backspace still reaches
//  us — an empty field reports no deletion. Password keyboard type keeps the IME
//  from suggesting, auto-correcting or learning what is typed at a target.

package am.resonator.kontrolator.ui

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

private const val SENTINEL = "\u200B"

@Composable
fun KeyCaptureField(
    isFocused: Boolean,
    onFocusLost: () -> Unit,
    onCharacter: (Char) -> Unit,
    onBackspace: () -> Unit,
    onReturn: () -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(SENTINEL.length))) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    LaunchedEffect(isFocused) {
        if (isFocused) {
            focusRequester.requestFocus()
            keyboard?.show()
        } else {
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    BasicTextField(
        value = value,
        onValueChange = { new ->
            val text = new.text
            if (!text.contains(SENTINEL)) {
                // The sentinel is gone — the IME deleted backwards through it.
                onBackspace()
            }
            for (character in text) {
                when (character) {
                    SENTINEL.single() -> Unit
                    '\n', '\r' -> onReturn()
                    else -> onCharacter(character)
                }
            }
            // Never let the field hold text — the target is the only place these
            // characters should appear — and keep the caret behind the sentinel
            // so the next deletion is observable too.
            value = TextFieldValue(SENTINEL, TextRange(SENTINEL.length))
        },
        keyboardOptions = KeyboardOptions(
            // Password keyboards do not suggest, swipe or learn — every key
            // press arrives as the character it is.
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
        ),
        modifier = Modifier
            .size(1.dp)
            .alpha(0f)
            .focusRequester(focusRequester)
            .onFocusChanged { state ->
                if (!state.isFocused && isFocused) onFocusLost()
            },
    )
}
