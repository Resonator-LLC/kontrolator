//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PilotatorBar.kt
//
//  The strip at the bottom of chat mode: freeze the screen, ask the pilotator by
//  voice or text. The ear is one control with two gestures — HOLD to say one
//  instruction (sent when you let go), TAP to turn conversation mode on or off.
//  The field's placeholder is the only place the whole pipeline
//  (admitting → capturing → thinking → running) is visible at a glance.

package am.resonator.kontrolator.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import am.resonator.kontrolator.pilotator.PilotatorController

@Composable
fun PilotatorBar(
    state: PilotatorController.State,
    handsFree: Boolean,
    hasSnapshot: Boolean,
    onAsk: (String) -> Unit,
    onSnapshot: () -> Unit,
    onToggleHandsFree: () -> Unit,
    /** The ear is being held: start listening for one instruction. */
    onHoldStart: () -> Unit,
    /** The ear was let go: send what was heard. */
    onHoldEnd: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf("") }
    // A question from the pilotator is a Preview with no actions, and its answer
    // is meant to be typed right here — so that state is not "busy". Treating
    // it as busy disabled this field exactly when the person needed it, and
    // the reply went elsewhere.
    val asking = state is PilotatorController.State.Preview && state.plan.actions.isEmpty()
    val busy = state !is PilotatorController.State.Idle &&
        state !is PilotatorController.State.Error &&
        !asking
    val listening = state is PilotatorController.State.Listening

    Row(
        modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Shutter: freeze the background on this frame, ask about it
        // whenever. Lit while frozen; tap again to go live.
        Pill(
            label = "📷",
            active = hasSnapshot,
            onClick = onSnapshot,
        )

        Box(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (draft.isEmpty()) {
                Text(
                    when (state) {
                        is PilotatorController.State.Listening -> state.partial ?: "Listening…"
                        is PilotatorController.State.Thinking ->
                            if (state.step > 0) "Step ${state.step + 1}: looking at the result…"
                            else "Thinking about “${state.instruction.take(40)}”…"
                        PilotatorController.State.Capturing -> "Looking at the screen…"
                        PilotatorController.State.Admitting -> "Connecting to the pilotator…"
                        is PilotatorController.State.Running ->
                            "Running ${state.index + 1}/${state.plan.actions.size}" +
                                (if (state.plan.continues) ", then looking again…" else "…")
                        is PilotatorController.State.Speaking -> state.text
                        is PilotatorController.State.NeedsConfirm -> "Say yes to run it"
                        else -> if (hasSnapshot) "Ask about the frozen frame…" else "Tell the pilotator what to do…"
                    },
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 14.sp,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                cursorBrush = SolidColor(Color.White),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (draft.isNotBlank()) {
                        onAsk(draft)
                        draft = ""
                    }
                }),
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (busy && state !is PilotatorController.State.Listening) {
            Pill(label = "✕", active = false, onClick = onCancel)
        } else if (draft.isNotBlank()) {
            Pill(label = "Ask", active = true, onClick = { onAsk(draft); draft = "" })
        }

        // Hands-free toggle pulses while on.
        val pulse = rememberInfiniteTransition(label = "hands-free")
        val alpha by pulse.animateFloat(
            initialValue = 1f, targetValue = 0.45f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "pulse",
        )
        // A full 48 dp target: this is the button hit by feel while looking at
        // the monitor. The pulse rides on the icon only, so the tap target
        // itself never fades.
        //
        // One control, two gestures, told apart by how long the finger stays:
        // lifted within the long-press timeout it is a TAP (conversation mode
        // on/off); still down after it, it is a HOLD (listen until released).
        // A hand-rolled gesture rather than detectTapGestures, whose long-press
        // callback has no "released" event to end the turn on.
        val toggle by rememberUpdatedState(onToggleHandsFree)
        val holdStart by rememberUpdatedState(onHoldStart)
        val holdEnd by rememberUpdatedState(onHoldEnd)
        var held by remember { mutableStateOf(false) }
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(
                    if (handsFree || held) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.15f),
                )
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        // 1 = lifted in time (a tap), 0 = the gesture was
                        // cancelled (scrolled away), null = still down (a hold).
                        val early = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            if (waitForUpOrCancellation() != null) 1 else 0
                        }
                        if (early == 1) toggle()
                        if (early != null) return@awaitEachGesture
                        held = true
                        holdStart()
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            held = false
                            holdEnd()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text("👂", fontSize = 20.sp, modifier = Modifier.alpha(if (handsFree) alpha else 1f))
        }
    }
}

@Composable
private fun Pill(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (active) Color.Black else Color.White,
        fontSize = 14.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (active) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.15f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}
