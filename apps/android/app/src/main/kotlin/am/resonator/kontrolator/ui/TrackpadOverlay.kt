//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  TrackpadOverlay.kt
//
//  The transparent layer over the camera feed that turns touches into pointer
//  input. Hand-rolled over pointerInput because the gesture set is defined by
//  touch COUNT (two-finger tap, two-finger drag) and the stock detectors have no
//  vocabulary for that.
//
//  Mapping (parity with the iOS overlay):
//    drag            → relative mouse move
//    tap             → left click
//    two-finger tap  → right click
//    two-finger drag → wheel

package am.resonator.kontrolator.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput

@Composable
fun TrackpadOverlay(
    onMove: (dx: Float, dy: Float) -> Unit,
    onScroll: (dy: Float) -> Unit,
    onLeftClick: () -> Unit,
    onRightClick: () -> Unit,
    onGestureEnded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            val tapTimeoutMillis = viewConfiguration.longPressTimeoutMillis

            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val startedAt = down.uptimeMillis
                var maxPointers = 1
                var previousCount = 1
                var previousCentroid = down.position
                var travelled = Offset.Zero
                var dragging = false

                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }

                    if (pressed.isEmpty()) {
                        val endedAt = event.changes.maxOf { it.uptimeMillis }
                        // A short touch that never left the slop is a click; the
                        // finger count picks the button.
                        if (!dragging && endedAt - startedAt <= tapTimeoutMillis) {
                            if (maxPointers >= 2) onRightClick() else onLeftClick()
                        }
                        onGestureEnded()
                        event.changes.forEach { it.consume() }
                        break
                    }

                    maxPointers = maxOf(maxPointers, pressed.size)
                    var centroid = Offset.Zero
                    for (change in pressed) centroid += change.position
                    centroid /= pressed.size.toFloat()

                    if (pressed.size == previousCount) {
                        val delta = centroid - previousCentroid
                        travelled += delta
                        // The wire protocol wants increments past the tap slop —
                        // like a pan recognizer, movement before the slop is
                        // trigger, not travel.
                        if (!dragging && travelled.getDistance() > touchSlop) dragging = true
                        if (dragging && (delta.x != 0f || delta.y != 0f)) {
                            if (pressed.size >= 2) {
                                onScroll(delta.y)
                            } else {
                                onMove(delta.x, delta.y)
                            }
                        }
                    }
                    // A finger landed or lifted: rebase so the centroid jump does
                    // not become a cursor jump.
                    previousCount = pressed.size
                    previousCentroid = centroid
                    event.changes.forEach { it.consume() }
                }
            }
        },
    )
}
