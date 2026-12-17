//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ModelSheet.kt
//
//  Which model plans the next step, opened from the model pill in the control
//  screen's top bar. Two levels, one sheet:
//
//  - the hosted models the selected pilotator offers (its `models` verb), with
//    what a step costs in turns where the ledger prices it; "auto" leaves the
//    choice to the service;
//  - the other backends saved on the Model screen (another node, an HTTPS
//    model with the person's own key), so switching does not mean leaving
//    the control screen.
//
//  The choice applies from the next request on; the reply's own model line
//  (in the conversation) always says who actually answered.

package am.resonator.kontrolator.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import am.resonator.kontrolator.core.pilotator.BackendConfig
import am.resonator.kontrolator.core.pilotator.HostedModel

@Composable
fun ModelSheet(
    settings: BackendConfig.Settings,
    models: List<HostedModel>,
    chosenModel: String,
    error: String?,
    onRefresh: () -> Unit,
    onChooseModel: (String) -> Unit,
    onSelectBackend: (String) -> Unit,
    onClose: () -> Unit,
) {
    val selected = settings.selected
    BackHandler(onBack = onClose)
    LaunchedEffect(selected.id) { onRefresh() }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0D))
            .clickable(enabled = true, onClick = {})
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Model", color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(
                    "Choose the model for the next step.",
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            SheetPill("close", onClick = onClose)
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selected is BackendConfig.Hosted) {
                SectionTitle(selected.name)
                Text(
                    "Each AI action costs ½ turn. A task may take several actions.",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    "${selected.name} is your own model, reached over HTTPS with your key; it answers every step itself.",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            val others = settings.backends.filter { it.id != selected.id }
            if (others.isNotEmpty()) {
                SectionTitle("Other backends")
                for (b in others) {
                    Choice(
                        title = b.name,
                        detail = when (b) {
                            is BackendConfig.Hosted -> "hosted · ½ turn per AI action"
                            is BackendConfig.Https -> "${b.model} · ${b.host}"
                        },
                        selected = false,
                        onClick = { onSelectBackend(b.id) },
                    )
                }
            }
        }
    }
}

/**
 * What a model is good for, measured rather than implied by the order of the
 * list (2026-10-02, the same task on the XPS rig: Sonnet done in 2 steps for 2
 * turns, Opus 3 steps for 7.5, Llama 2 steps at ~30 s each, Qwen 3 steps for
 * 1.5). Unknown ids get no hint rather than a guess.
 */
private fun hintFor(id: String): String? = when {
    id.startsWith("claude-sonnet") -> "best value for most screens"
    id.startsWith("claude-opus") -> "for hard screens, costs more per step"
    id.startsWith("llama") -> "cheap but slow"
    id.startsWith("qwen") -> "cheap and quick"
    else -> null
}

private fun formatTurns(t: Double): String {
    val n = if (t == Math.floor(t)) t.toLong().toString() else t.toString()
    return if (t == 1.0) "1 turn" else "$n turns"
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.6f),
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun Choice(title: String, detail: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotEmpty()) {
                Text(detail, color = Color.White.copy(alpha = 0.6f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (selected) Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun SheetPill(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.16f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
