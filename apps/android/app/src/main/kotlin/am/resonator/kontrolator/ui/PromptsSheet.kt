//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PromptsSheet.kt
//
//  What Kontrolator is looking at, and the exact prompt the pilotator will use.
//
//  The prompts are skills stored as RDF in the pilotator's resonator node
//  (docs/skills/kontrolator-skills.ttl is the seed). This sheet fetches them
//  with the `scenarios` verb and shows each one VERBATIM — the text here is the
//  text the planner splices into the system prompt, so nobody has to take the
//  model's behaviour on trust. Choosing a row sets target.os_hint on every
//  request from then on.

package am.resonator.kontrolator.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import am.resonator.kontrolator.core.pilotator.Scenario

private sealed class Load {
    data object Loading : Load()
    data class Loaded(val scenarios: List<Scenario>) : Load()
    data class Failed(val message: String) : Load()
}

/**
 * Full-screen, opaque: the prompt is read, and reading a paragraph through a
 * moving camera image is what made the conversation panel hard to use.
 */
@Composable
fun PromptsSheet(
    current: String,
    fetch: suspend () -> Result<List<Scenario>>,
    onChoose: (String) -> Unit,
    onClose: () -> Unit,
) {
    // An overlay: system Back closes it, not the app.
    BackHandler(onBack = onClose)
    var load by remember { mutableStateOf<Load>(Load.Loading) }
    var attempt by remember { mutableStateOf(0) }
    var expanded by remember(current) { mutableStateOf<String?>(current) }

    LaunchedEffect(attempt) {
        load = Load.Loading
        load = fetch().fold(
            onSuccess = { Load.Loaded(it) },
            // Shown, never swallowed: an empty list and a failed fetch must not
            // look the same, or "the pilotator has no prompts" and "the pilotator
            // is unreachable" read identically.
            onFailure = { Load.Failed(it.message ?: "the pilotator did not answer") },
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0D))
            // Swallow touches so nothing reaches the trackpad underneath.
            .clickable(enabled = true, onClick = {})
            // The "use" pills sat under the navigation bar in landscape.
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Prompts", color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(
                    "What Kontrolator is looking at decides the prompt the pilotator uses. " +
                        "The text below is exactly what it is sent.",
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Pill("close", onClose)
        }

        when (val state = load) {
            Load.Loading -> Centered("Asking the pilotator for its prompts…")
            is Load.Failed -> Column(
                Modifier.fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Could not load the prompts", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text(state.message, color = Color.White.copy(alpha = 0.7f), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Pill("try again") { attempt++ }
            }
            is Load.Loaded -> if (state.scenarios.isEmpty()) {
                Centered("The pilotator has no prompts stored. It will plan without screen guidance.")
            } else {
                LazyColumn(
                    Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.scenarios, key = { it.key }) { scenario ->
                        ScenarioRow(
                            scenario = scenario,
                            selected = scenario.key == current,
                            expanded = expanded == scenario.key,
                            onToggle = { expanded = if (expanded == scenario.key) null else scenario.key },
                            onChoose = { onChoose(scenario.key) },
                        )
                    }
                    item { Spacer(Modifier.size(24.dp)) }
                }
            }
        }
    }
}

@Composable
private fun ScenarioRow(
    scenario: Scenario,
    selected: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onChoose: () -> Unit,
) {
    val accent = Color(0xFF4FD1C5)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = if (selected) 0.10f else 0.05f))
            .border(1.dp, if (selected) accent else Color.Transparent, RoundedCornerShape(14.dp))
            .clickable(onClick = onToggle)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    scenario.label,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    buildString {
                        append(scenario.key)
                        append(" · ")
                        append(if (scenario.pointerWithheld) "keyboard only" else "keyboard + pointer")
                        append(" · ")
                        append(
                            if (scenario.observations == 0) "guidance only, not measured"
                            else "${scenario.observations} rig measurements"
                        )
                    },
                    color = Color.White.copy(alpha = 0.55f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            if (selected) {
                Text("in use", color = Color.Black, fontSize = 12.sp, modifier = Modifier
                    .clip(RoundedCornerShape(50)).background(accent).padding(horizontal = 10.dp, vertical = 4.dp))
            } else {
                Pill("use", onChoose)
            }
        }
        if (expanded) {
            Text(
                scenario.prompt.ifBlank { "(this scenario adds no text to the prompt)" },
                color = Color.White.copy(alpha = 0.85f),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        } else {
            Text("▸ show the prompt", color = accent, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Pill(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Color.White,
        fontSize = 13.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

@Composable
private fun Centered(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium)
    }
}
