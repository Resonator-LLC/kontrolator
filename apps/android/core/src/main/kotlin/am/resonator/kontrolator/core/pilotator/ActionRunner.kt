//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ActionRunner.kt
//
//  Executes a Plan on the InputCoordinator — the same coordinator the
//  operator's fingers drive, so every action goes out as the frames a human
//  tap would have produced, over whichever link is active.
//
//  Three rules a runner for a real machine must keep:
//    · paced: a burst of frames is indistinguishable from a stuck key to a
//      slow host; typing gets per-character spacing, actions get gaps.
//    · never latching: a `key` press carries its modifiers for that press
//      only, and the operator's own latched modifiers are cleared first.
//    · cancellable anywhere, and cancellation releases everything — a plan
//      interrupted mid-drag must not leave the button down.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.InputCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ActionRunner(
    private val input: InputCoordinator,
    /** The coordinator's (main-thread) scope. */
    private val scope: CoroutineScope,
    var pacing: Pacing = Pacing(),
    /** Synchronous tracing before delivery, unlike the asynchronous UI events. */
    private val beforeAction: (Action) -> Unit = {},
) {

    data class Pacing(
        val perCharMillis: Long = 30,
        val betweenActionsMillis: Long = 80,
        /** Per-step for a Move: the coordinator splits int8 frames itself. */
        val moveStepMillis: Long = 8,
    )

    sealed class Event {
        data class Started(val plan: Plan) : Event()
        data class Progress(val plan: Plan, val index: Int, val action: Action) : Event()
        data class Skipped(val index: Int, val action: Action, val reason: String) : Event()
        data class Finished(val plan: Plan, val completed: Int) : Event()
        data class Cancelled(val plan: Plan, val at: Int) : Event()
    }

    private val eventsFlow = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val events: SharedFlow<Event> = eventsFlow

    private val runningFlow = MutableStateFlow(false)
    val running: StateFlow<Boolean> = runningFlow

    private var job: Job? = null

    /** Runs `plan`, cancelling any plan still running. */
    fun run(plan: Plan): Job {
        job?.cancel()
        val job = scope.launch {
            runningFlow.value = true
            // Whatever the operator had latched is theirs, not the plan's.
            input.releaseEverything()
            eventsFlow.tryEmit(Event.Started(plan))
            var completed = 0
            try {
                for ((index, action) in plan.actions.withIndex()) {
                    beforeAction(action)
                    eventsFlow.tryEmit(Event.Progress(plan, index, action))
                    when (action) {
                        is Action.Say -> Unit // the controller speaks it
                        is Action.Type -> typeText(index, action)
                        is Action.Key -> {
                            // Held, not instant: the pilotator drives games as well
                            // as menus, and a game samples key state per frame.
                            if (!input.tapHeld(action.key, extraModifiers = action.modifiers)) {
                                eventsFlow.tryEmit(Event.Skipped(index, action, "keyboard report full"))
                            }
                        }
                        is Action.ModifierTap -> input.tapModifiersHeld(action.modifiers)
                        is Action.Point -> input.pointAbsolute(action.x, action.y)
                        is Action.Wait -> delay(action.millis.coerceIn(0, PlanJson.MAX_WAIT_MILLIS))
                        is Action.Click -> input.click(action.button)
                        is Action.Move -> move(action)
                        // Since 0.4.5 a plan's dy is a screen direction: dy > 0 shows
                        // content further DOWN, i.e. the wheel rolls toward the person
                        // (HID negative). One notch per report: libinput ignored a
                        // single 10-notch report (measured 2026-10-05).
                        is Action.Scroll -> input.wheelNotches(-action.dy)
                    }
                    completed = index + 1
                    if (action !is Action.Wait) delay(pacing.betweenActionsMillis)
                }
                eventsFlow.tryEmit(Event.Finished(plan, completed))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                eventsFlow.tryEmit(Event.Cancelled(plan, completed))
                throw cancelled
            } finally {
                // Nothing a plan pressed may outlive it.
                input.releaseEverything()
                runningFlow.value = false
            }
        }
        this.job = job
        return job
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    private suspend fun typeText(index: Int, action: Action.Type) {
        for (character in action.text.take(PlanJson.MAX_TYPE_CHARS)) {
            val ok = when (character) {
                '\n', '\r' -> input.tap(am.resonator.kontrolator.core.CH9329.Key.ENTER)
                '\t' -> input.tap(am.resonator.kontrolator.core.CH9329.Key.TAB)
                else -> input.type(character)
            }
            if (!ok) eventsFlow.tryEmit(Event.Skipped(index, action, "no key for '$character'"))
            delay(pacing.perCharMillis)
        }
    }

    private suspend fun move(action: Action.Move) {
        // Feed the coordinator in target pixels: divide out its sensitivity so
        // the model's dx/dy are not rescaled, and split into short steps so
        // a host that smooths pointer input sees a motion, not a teleport.
        var remainingX = action.dx
        var remainingY = action.dy
        while (remainingX != 0 || remainingY != 0) {
            val stepX = remainingX.coerceIn(-40, 40)
            val stepY = remainingY.coerceIn(-40, 40)
            input.moveCursor(stepX / input.sensitivity, stepY / input.sensitivity)
            remainingX -= stepX
            remainingY -= stepY
            delay(pacing.moveStepMillis)
        }
        input.endGesture()
    }
}
