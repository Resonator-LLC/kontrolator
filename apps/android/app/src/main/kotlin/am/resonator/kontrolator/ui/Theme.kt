//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Theme.kt
//
//  One committed look: dark, because the app is a viewfinder — the UI floats
//  over a camera feed and must never outshine it.

package am.resonator.kontrolator.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF4FD1C5),
    onPrimary = Color(0xFF00201C),
    secondary = Color(0xFF9AB4B0),
    background = Color(0xFF0B0F12),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF101418),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1A2025),
    onSurfaceVariant = Color(0xFFB7C2CB),
    error = Color(0xFFFFB4AB),
)

@Composable
fun KontrolatorTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, content = content)
}
