//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  KeyBar.kt
//
//  Latching modifier chips plus the keys a soft keyboard cannot send. Latching
//  (tap Cmd, tap a key, tap Cmd again) rather than hold-to-chord, so Cmd-Shift-4
//  is possible one finger at a time.

package am.resonator.kontrolator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import am.resonator.kontrolator.core.CH9329

@Composable
fun KeyBar(
    latchedModifiers: Int,
    onToggleModifier: (Int) -> Unit,
    onTapKey: (CH9329.Key) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .background(Color.Black.copy(alpha = 0.45f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModifierKey("⌘", CH9329.Modifiers.LEFT_GUI, latchedModifiers, onToggleModifier)
        ModifierKey("⌃", CH9329.Modifiers.LEFT_CONTROL, latchedModifiers, onToggleModifier)
        ModifierKey("⌥", CH9329.Modifiers.LEFT_ALT, latchedModifiers, onToggleModifier)
        ModifierKey("⇧", CH9329.Modifiers.LEFT_SHIFT, latchedModifiers, onToggleModifier)

        SpecialKey("esc") { onTapKey(CH9329.Key.ESCAPE) }
        SpecialKey("tab") { onTapKey(CH9329.Key.TAB) }
        SpecialKey("⏎") { onTapKey(CH9329.Key.ENTER) }
        SpecialKey("del") { onTapKey(CH9329.Key.FORWARD_DELETE) }

        SpecialKey("←") { onTapKey(CH9329.Key.LEFT_ARROW) }
        SpecialKey("↓") { onTapKey(CH9329.Key.DOWN_ARROW) }
        SpecialKey("↑") { onTapKey(CH9329.Key.UP_ARROW) }
        SpecialKey("→") { onTapKey(CH9329.Key.RIGHT_ARROW) }
    }
}

@Composable
private fun ModifierKey(
    label: String,
    modifierBit: Int,
    latchedModifiers: Int,
    onToggle: (Int) -> Unit,
) {
    val latched = latchedModifiers and modifierBit != 0
    KeyCap(
        label = label,
        background = if (latched) Color.White else Color.White.copy(alpha = 0.15f),
        foreground = if (latched) Color.Black else Color.White,
    ) { onToggle(modifierBit) }
}

@Composable
private fun SpecialKey(label: String, onTap: () -> Unit) {
    KeyCap(
        label = label,
        background = Color.White.copy(alpha = 0.15f),
        foreground = Color.White,
        onTap = onTap,
    )
}

@Composable
private fun KeyCap(
    label: String,
    background: Color,
    foreground: Color,
    onTap: () -> Unit,
) {
    Text(
        text = label,
        color = foreground,
        fontSize = 16.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .padding(end = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .clickable(onClick = onTap)
            .defaultMinSize(minWidth = 44.dp, minHeight = 34.dp)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}
