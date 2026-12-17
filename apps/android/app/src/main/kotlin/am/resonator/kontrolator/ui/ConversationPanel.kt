//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ConversationPanel.kt
//
//  The pilotator conversation as one scrollable surface over the camera area:
//  what you said, what it observed and thought, what it said back — and the
//  current plan (or its question, or an error) inline as the newest message,
//  with Run / Cancel right there. Nothing about the exchange is ever behind
//  anything else; the panel owns the whole space between the bars and keeps
//  the latest item scrolled into view.
//
//  While open it also swallows touches, which is what keeps the trackpad
//  underneath from firing during a plan; collapse it to get the trackpad back.

package am.resonator.kontrolator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import am.resonator.kontrolator.pilotator.PilotatorController
import am.resonator.kontrolator.core.pilotator.Action
import am.resonator.kontrolator.core.pilotator.Plan
import am.resonator.kontrolator.core.pilotator.PlanJson
import am.resonator.kontrolator.core.pilotator.Risk

@Composable
fun ConversationPanel(
    turns: List<PilotatorController.Turn>,
    state: PilotatorController.State,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
    onClear: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    // Chat-style: the list is anchored at the bottom (reverseLayout), so the
    // newest item — and its Run / OK buttons — is always in view even when it
    // is taller than the panel; history is a scroll up. A change snaps back.
    LaunchedEffect(turns.size, state) {
        listState.animateScrollToItem(0)
    }

    Column(
        modifier
            .fillMaxSize()
            // Opaque, not a wash over the video: a conversation is read, and
            // reading a plan through a moving camera image is what made the
            // Run button hard to find. The live view is one collapse away.
            .background(Color(0xFF0B0B0D))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Pilotator", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            HeaderButton("clear", onClear)
            Spacer(Modifier.width(8.dp))
            HeaderButton("▾ hide", onCollapse)
        }

        LazyColumn(
            state = listState,
            reverseLayout = true,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp, top = 6.dp),
        ) {
            item { TrailingItem(state, onRun, onCancel, onDismissError) }
            items(turns.asReversed()) { turn -> TurnRow(turn) }
        }
    }
}

@Composable
private fun HeaderButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.15f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun TurnRow(turn: PilotatorController.Turn) {
    val isQuestion = turn.fromPilotator && turn.text.trimEnd().endsWith("?")
    val isAside = turn.fromPilotator && turn.text.startsWith("(")
    when {
        !turn.fromPilotator -> Text(
            "you: ${turn.text}",
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.bodyMedium,
        )
        // A question is the one line that needs an answer — make it unmissable.
        isQuestion -> Text(
            "◆ ${turn.text}",
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
        )
        isAside -> Text(
            turn.text,
            color = Color.White.copy(alpha = 0.55f),
            style = MaterialTheme.typography.bodySmall,
        )
        else -> Text(
            "◆ ${turn.text}",
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.95f),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun TrailingItem(
    state: PilotatorController.State,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
) {
    when (state) {
        is PilotatorController.State.Preview -> PlanCard(state.plan, null, state.reply, state, onRun, onCancel)
        is PilotatorController.State.NeedsConfirm -> PlanCard(state.plan, null, null, state, onRun, onCancel)
        is PilotatorController.State.Running -> PlanCard(state.plan, state.index, null, state, onRun, onCancel)
        is PilotatorController.State.Error -> ErrorCard(state.message, onDismissError)
        is PilotatorController.State.Listening -> StatusLine(state.partial?.let { "hearing: $it" } ?: "listening…")
        is PilotatorController.State.Thinking -> StatusLine(
            if (state.step > 0) "step ${state.step + 1}: looking at the result…" else "thinking…",
        )
        PilotatorController.State.Capturing -> StatusLine("looking at the screen…")
        PilotatorController.State.Admitting -> StatusLine("connecting to the pilotator…")
        is PilotatorController.State.Speaking -> StatusLine("speaking…")
        PilotatorController.State.Idle -> Unit
    }
}

@Composable
private fun StatusLine(text: String) {
    Text(text, color = Color.White.copy(alpha = 0.5f), style = MaterialTheme.typography.bodySmall)
}

/** The current step as a message: reasoning, spoken line, actions, buttons. */
@Composable
private fun PlanCard(
    plan: Plan,
    runningIndex: Int?,
    info: PilotatorController.ReplyInfo?,
    state: PilotatorController.State,
    onRun: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xF0101418))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (plan.risk == Risk.HIGH) {
            Text(
                "⚠ This step may be destructive or irreversible.",
                color = Color(0xFFFF9F0A),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (plan.observe.isNotBlank()) {
            Text("◇ ${plan.observe}", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
        }
        if (plan.think.isNotBlank()) {
            Text("→ ${plan.think}", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
        }
        Text(plan.say.ifBlank { "(no explanation)" }, color = Color.White, style = MaterialTheme.typography.bodyLarge)
        if (plan.continues) {
            Text(
                "Not done yet — after this step the pilotator looks again and continues on its own.",
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                style = MaterialTheme.typography.labelSmall,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            plan.actions.forEachIndexed { index, action ->
                val current = runningIndex == index
                val done = runningIndex != null && index < runningIndex
                Text(
                    (if (current) "▶ " else if (done) "✓ " else "· ") + describe(action),
                    color = when {
                        current -> MaterialTheme.colorScheme.primary
                        done -> Color.White.copy(alpha = 0.45f)
                        else -> Color.White.copy(alpha = 0.85f)
                    },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (plan.actions.isEmpty()) {
                Text("No actions — just an answer.", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
            }
        }

        info?.let {
            Text(
                "${it.provider}/${it.model} · ${it.tokensIn}/${it.tokensOut} tok · ${it.serverMillis} ms",
                color = Color.White.copy(alpha = 0.4f),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            when (state) {
                is PilotatorController.State.Running ->
                    OutlinedButton(onClick = onCancel) { Text("Stop") }

                is PilotatorController.State.NeedsConfirm -> {
                    Button(onClick = onRun) { Text("Yes, run it") }
                    OutlinedButton(onClick = onCancel) { Text("No") }
                }

                else -> {
                    Button(onClick = onRun, enabled = plan.actions.isNotEmpty()) { Text("Run") }
                    OutlinedButton(onClick = onCancel) { Text(if (plan.actions.isEmpty()) "OK" else "Cancel") }
                }
            }
        }
    }
}

@Composable
private fun ErrorCard(message: String, onDismiss: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xF0101418))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Pilotator", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
        Text(message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = onDismiss) { Text("OK") }
    }
}

private fun describe(action: Action): String = when (action) {
    is Action.Say -> "say “${action.text}”"
    is Action.Type -> "type “${action.text.replace("\n", "⏎")}”"
    is Action.Key -> "key " + (PlanJson.modifierNames(action.modifiers) + action.key.name).joinToString("+")
    is Action.ModifierTap -> "key " + PlanJson.modifierNames(action.modifiers).joinToString("+")
    is Action.Point -> "point %.0f%%, %.0f%%".format(action.x * 100, action.y * 100)
    is Action.Wait -> "wait ${action.millis} ms"
    is Action.Click -> "click ${PlanJson.buttonName(action.button)}"
    is Action.Move -> "move ${action.dx},${action.dy}"
    is Action.Scroll -> "scroll ${action.dy}"
}
