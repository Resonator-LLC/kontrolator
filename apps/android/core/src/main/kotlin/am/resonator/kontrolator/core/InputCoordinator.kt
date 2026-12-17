//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  InputCoordinator.kt
//
//  Gestures and keystrokes in, CH9329 frames out. Everything the UI knows about
//  input lives here; the views hold no protocol knowledge and the link holds no
//  gesture knowledge. Behaviour port of the iOS InputCoordinator.swift.
//
//  Two things this has to get right that a naive mapping gets wrong:
//    · MOUSE_REL deltas are int8. A fast swipe is hundreds of points and must be
//      split across frames, not clamped — clamping turns a flick into a stutter.
//    · Touch deltas are fractional. Truncating each one loses slow movement
//      entirely, so the remainder is carried.

package am.resonator.kontrolator.core

import kotlin.math.roundToInt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class InputCoordinator(
    private val link: ControlLink,
    /** Single-threaded scope the coordinator (and its keepalive) run on. */
    private val scope: CoroutineScope,
) {

    private val keyboard = CH9329.KeyboardState()

    /** Points of finger travel per unit of cursor travel. Higher = faster cursor. */
    var sensitivity: Double = 1.6

    /** Scroll notches per point of two-finger travel. */
    var scrollSensitivity: Double = 0.06

    /** Sub-integer movement carried between events so slow drags still move. */
    private var residualX = 0.0
    private var residualY = 0.0
    private var residualScroll = 0.0

    /**
     * Modifiers latch: tap Cmd, tap a key, tap Cmd again to release. Chosen over
     * auto-clearing so a chord like Cmd-Shift-4 is possible one finger at a time.
     */
    private val latchedModifiersFlow = MutableStateFlow(0)
    val latchedModifiers: StateFlow<Int> = latchedModifiersFlow

    /**
     * Buttons currently held down by a gesture (as opposed to a click, which is a
     * press and release in one go).
     */
    var heldButtons: Int = 0
        private set

    // MARK: Held-state keepalive (Addendum C.3)

    /**
     * How often held state is re-asserted (ms). The bridge releases everything
     * after 3 s of silence while something is held, which bounds a stuck key on an
     * abrupt drop to ~3 s — but only if we keep talking. Idempotent by
     * construction: it re-sends the state, not an edge.
     */
    var keepaliveIntervalMillis: Long = 1_000

    private var keepaliveJob: Job? = null

    /** True while anything is down on the target and would stay down if we vanished. */
    val hasHeldState: Boolean
        get() = latchedModifiersFlow.value != 0 || keyboard.anyKeyHeld || heldButtons != 0

    /**
     * Start or stop the keepalive to match what is actually held. Called after every
     * state change rather than by each caller, so a new input path cannot forget it.
     */
    private fun syncKeepalive() {
        if (!hasHeldState) {
            keepaliveJob?.cancel()
            keepaliveJob = null
            return
        }
        if (keepaliveJob != null) return

        keepaliveJob = scope.launch {
            while (isActive) {
                delay(keepaliveIntervalMillis)
                if (!hasHeldState) break
                sendHeldState()
            }
            keepaliveJob = null
        }
    }

    /**
     * Re-assert everything currently down. Safe to repeat: these are absolute state
     * reports, not deltas.
     */
    private fun sendHeldState() {
        val frames = mutableListOf<ByteArray>()
        if (latchedModifiersFlow.value != 0 || keyboard.anyKeyHeld) {
            frames.add(keyboard.frame)
        }
        if (heldButtons != 0) {
            frames.add(CH9329.mouseRelative(buttons = heldButtons))
        }
        if (frames.isEmpty()) return
        link.send(frames)
    }

    // MARK: Pointer

    /** Feed one gesture increment, in points. */
    fun moveCursor(dx: Double, dy: Double, buttons: Int = 0) {
        val scaledX = dx * sensitivity + residualX
        val scaledY = dy * sensitivity + residualY

        val stepX = scaledX.toLong() // rounds toward zero
        val stepY = scaledY.toLong()
        residualX = scaledX - stepX
        residualY = scaledY - stepY

        if (stepX == 0L && stepY == 0L) return
        link.send(relativeFrames(stepX.toInt(), stepY.toInt(), buttons))
    }

    /**
     * Put the pointer at a spot on the target's screen, given as fractions of
     * its width and height (0..1, clamped). One absolute report: where the
     * pointer was, and the host's pointer acceleration, do not matter. No click —
     * [click] after it clicks right there (a zero-movement relative report).
     */
    fun pointAbsolute(fx: Double, fy: Double) {
        fun toUnits(f: Double) = (f.coerceIn(0.0, 1.0) * 4095).roundToInt()
        link.send(CH9329.mouseAbsolute(buttons = heldButtons, x = toUnits(fx), y = toUnits(fy)))
    }

    /** Press and release in one go — a tap. */
    fun click(button: Int) {
        link.send(
            listOf(
                CH9329.mouseRelative(buttons = button),
                CH9329.mouseRelative(buttons = 0),
            ),
        )
    }

    fun pressButton(button: Int) {
        heldButtons = heldButtons or button
        link.send(CH9329.mouseRelative(buttons = heldButtons))
        syncKeepalive()
    }

    fun releaseButtons() {
        heldButtons = 0
        link.send(CH9329.mouseRelative(buttons = 0))
        syncKeepalive()
    }

    /**
     * A plan's scroll: [notches] wheel notches. Positive = wheel up (HID sign).
     *
     * Shape measured 2026-10-05 on GNOME/GTK (XI2 smooth scrolling), reading the
     * top line of a long file by OCR after each trial:
     * - the FIRST wheel report after the scrolling device changes (a local wheel,
     *   or a `point` — absolute device — before a relative-device wheel) is
     *   dropped, whatever its size; the next report moves its full amount
     *   (1 → 6 lines, 3 → 17, 10 → 55); no size threshold up to 15;
     * - a tiny relative MOVE first does not prime it — only a wheel report does.
     * So: one primer notch (the report that may be eaten), a pause, then ONE
     * report carrying all the notches. Verified after `point`: dy 1/3/5/10 →
     * 6/17/28/55 lines. When nothing changed, the primer lands too: one extra
     * notch.
     */
    suspend fun wheelNotches(notches: Int, settleMillis: Long = PRIMER_SETTLE_MILLIS) {
        if (notches == 0) return
        val step = if (notches > 0) 1 else -1
        link.send(CH9329.mouseRelative(buttons = heldButtons, wheel = step)) // the primer
        delay(settleMillis)
        var remaining = notches
        while (remaining != 0) {
            val chunk = remaining.coerceIn(-127, 127)
            link.send(CH9329.mouseRelative(buttons = heldButtons, wheel = chunk))
            remaining -= chunk
        }
    }

    /**
     * Two-finger drag. Positive `dy` (fingers down) scrolls the content down —
     * the direction touch UIs call natural.
     */
    fun scroll(dy: Double) {
        val scaled = dy * scrollSensitivity + residualScroll
        val notches = scaled.toLong()
        residualScroll = scaled - notches
        if (notches == 0L) return

        var remaining = notches.toInt()
        while (remaining != 0) {
            val step = remaining.coerceIn(-127, 127)
            link.send(CH9329.mouseRelative(wheel = step))
            remaining -= step
        }
    }

    /** Drop carried movement — call when a gesture ends so the next one starts clean. */
    fun endGesture() {
        residualX = 0.0
        residualY = 0.0
        residualScroll = 0.0
    }

    // MARK: Keyboard

    /**
     * Type one character, honouring any latched modifiers.
     * Returns false for characters the US layout cannot reach (the caller should
     * not silently pretend it typed something).
     */
    fun type(character: Char): Boolean {
        val press = CH9329.usageFor(character) ?: return false
        return tap(press.key, extraModifiers = if (press.shift) CH9329.Modifiers.LEFT_SHIFT else 0)
    }

    /** Press and release one key with the latched modifiers plus `extraModifiers`. */
    /**
     * A tap the target can SEE: key down, held for [holdMillis], then key up.
     *
     * [tap] sends down and up back to back in one write, so the key is down
     * only until the target's next USB poll — a few milliseconds. Anything
     * driven by key EVENTS (a menu, a text field) gets both edges and acts.
     * Anything that samples keyboard STATE once per frame (a game) never sees
     * the key down. Measured on a Steam Deck, 2026-09-15: ENTER worked in every
     * menu, while arrows and WASD never moved Baba in Baba Is You, and the
     * pilotator concluded twice that the game had lost focus.
     *
     * The key is released even if the caller is cancelled mid-hold: a key
     * left down on somebody else's machine is the one failure that must not
     * happen.
     */
    suspend fun tapHeld(key: CH9329.Key, extraModifiers: Int = 0, holdMillis: Long = KEY_HOLD_MILLIS): Boolean {
        val state = keyboard.copy()
        state.pressModifiers(latchedModifiersFlow.value)
        state.pressModifiers(extraModifiers)
        if (!state.press(key.usage)) return false
        val down = state.frame
        state.release(key.usage)
        state.releaseModifiers(extraModifiers)
        val up = state.frame

        link.send(listOf(down))
        try {
            delay(holdMillis)
        } finally {
            link.send(listOf(up))
        }
        return true
    }

    /**
     * Modifiers pressed and released with no key — a modifier-only report held
     * like [tapHeld], then the release. A lone Super opens the GNOME overview
     * and the Windows Start menu; the release is sent even if cancelled.
     */
    suspend fun tapModifiersHeld(modifiers: Int, holdMillis: Long = KEY_HOLD_MILLIS): Boolean {
        if (modifiers == 0) return false
        val state = keyboard.copy()
        state.pressModifiers(latchedModifiersFlow.value)
        state.pressModifiers(modifiers)
        val down = state.frame
        state.releaseModifiers(modifiers)
        val up = state.frame

        link.send(listOf(down))
        try {
            delay(holdMillis)
        } finally {
            link.send(listOf(up))
        }
        return true
    }

    fun tap(key: CH9329.Key, extraModifiers: Int = 0): Boolean {
        val state = keyboard.copy()
        state.pressModifiers(latchedModifiersFlow.value)
        state.pressModifiers(extraModifiers)
        if (!state.press(key.usage)) return false
        val down = state.frame

        state.release(key.usage)
        state.releaseModifiers(extraModifiers)
        val up = state.frame

        link.send(listOf(down, up))
        return true
    }

    /** Latch or unlatch a modifier (the Cmd/Ctrl/Alt/Shift keys in the bar). */
    fun toggleModifier(modifier: Int) {
        latchedModifiersFlow.value = latchedModifiersFlow.value xor modifier
        // Reflect the latch on the target immediately: holding Cmd should raise the
        // app switcher, not wait for a key that may never come.
        keyboard.releaseAll()
        keyboard.pressModifiers(latchedModifiersFlow.value)
        link.send(keyboard.frame)
        syncKeepalive()
    }

    /** Text for the bridge's display, where the link has one (Addendum E). */
    fun note(text: String) = link.note(text)

    /** Everything up, locally and on the target. */
    fun releaseEverything() {
        latchedModifiersFlow.value = 0
        heldButtons = 0
        keyboard.releaseAll()
        endGesture()
        link.releaseAll()
        syncKeepalive()
    }

    companion object {
        /**
         * After the primer: what is dropped is the first BURST after a device change
         * (notches 12 ms behind the primer were dropped with it), not just one event.
         */
        const val PRIMER_SETTLE_MILLIS = 150L

        /**
         * Longer than several frames at 60 Hz (16.7 ms each) plus a USB poll
         * interval, so a frame-sampling game cannot miss it; short enough that
         * a desktop does not start auto-repeating the key (typically 250 ms+).
         */
        const val KEY_HOLD_MILLIS = 70L
        /**
         * Split a move into as many MOUSE_REL frames as the int8 delta range needs.
         * Pure and static so the splitting rule is testable without a link.
         */
        fun relativeFrames(dx: Int, dy: Int, buttons: Int = 0): List<ByteArray> {
            var remainingX = dx
            var remainingY = dy
            val frames = mutableListOf<ByteArray>()

            while (remainingX != 0 || remainingY != 0) {
                val stepX = remainingX.coerceIn(-127, 127)
                val stepY = remainingY.coerceIn(-127, 127)
                frames.add(CH9329.mouseRelative(buttons = buttons, dx = stepX, dy = stepY))
                remainingX -= stepX
                remainingY -= stepY
            }
            return frames
        }
    }
}
