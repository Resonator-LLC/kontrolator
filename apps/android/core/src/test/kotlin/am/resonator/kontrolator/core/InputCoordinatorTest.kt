//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  InputCoordinatorTest.kt
//
//  The gesture→frame mapping, checked against a link that only records. The
//  keepalive runs on virtual time — strictly better than the iOS tests, which had
//  to sleep for real.

package am.resonator.kontrolator.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingLink : ControlLink {
    override val state = MutableStateFlow<LinkState>(
        LinkState.Ready(BridgeInfo(BridgeInfo.Implementation.PiGadget, targetConnected = true)),
    )
    override val bridgeStatus = MutableStateFlow<BridgeStatus?>(null)
    override val lastError = MutableStateFlow<String?>(null)

    val frames = mutableListOf<ByteArray>()
    var releaseAllCount = 0
        private set

    override val framesSent: StateFlow<Int> get() = MutableStateFlow(frames.size)

    override fun connect() {}
    override fun disconnect() {}
    override fun send(frames: List<ByteArray>) {
        this.frames.addAll(frames)
    }

    override fun releaseAll() {
        releaseAllCount += 1
    }

    data class MouseEvent(val buttons: Int, val dx: Int, val dy: Int, val wheel: Int)

    /** Data bytes of every MOUSE_REL frame sent. */
    val mouseEvents: List<MouseEvent>
        get() = frames.filter { it.size == 11 && it[3].toInt() == 0x05 }.map {
            MouseEvent(
                buttons = it[6].toInt() and 0xFF,
                dx = it[7].toInt(),
                dy = it[8].toInt(),
                wheel = it[9].toInt(),
            )
        }

    val keyboardFrames: List<ByteArray>
        get() = frames.filter { it.size == 14 && it[3].toInt() == 0x02 }

    fun reset() {
        frames.clear()
        releaseAllCount = 0
    }
}

class InputCoordinatorTest {

    // MARK: Delta splitting

    @Test
    fun largeMoveIsSplitAcrossFramesNotClamped() {
        val frames = InputCoordinator.relativeFrames(dx = 300, dy = 0)
        assertEquals(3, frames.size)
        assertEquals("a flick must arrive whole, not clamped to 127", 300, frames.sumOf { it[7].toInt() })
    }

    @Test
    fun negativeLargeMoveSplitsSymmetrically() {
        val frames = InputCoordinator.relativeFrames(dx = -200, dy = -130)
        assertEquals(-200, frames.sumOf { it[7].toInt() })
        assertEquals(-130, frames.sumOf { it[8].toInt() })
    }

    @Test
    fun zeroMoveSendsNothing() {
        assertTrue(InputCoordinator.relativeFrames(dx = 0, dy = 0).isEmpty())
    }

    @Test
    fun everyEmittedMoveIsAWellFormedFrame() {
        for (frame in InputCoordinator.relativeFrames(dx = 500, dy = -500)) {
            assertEquals("57 AB 00 05 05", hex(frame.copyOfRange(0, 5)))
            assertEquals(CH9329.checksum(frame.copyOfRange(0, frame.size - 1)), frame.last())
        }
    }

    // MARK: Residual carrying

    @Test
    fun slowDragEventuallyMovesInsteadOfBeingTruncatedAway() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { sensitivity = 0.3 }
        repeat(10) { input.moveCursor(dx = 1.0, dy = 0.0) } // 0.3 px each
        val total = link.mouseEvents.sumOf { it.dx }
        // Ideal arithmetic says 3; 0.3 is not representable in binary, so the carried
        // remainder can land a unit short. Both are fine — vanishing entirely is not.
        assertTrue("fractional movement must accumulate, not vanish", total in 2..3)
    }

    @Test
    fun endGestureDropsCarriedRemainder() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { sensitivity = 0.3 }
        input.moveCursor(dx = 1.0, dy = 0.0)
        input.endGesture()
        link.reset()

        repeat(3) { input.moveCursor(dx = 1.0, dy = 0.0) }
        assertEquals(
            "a new gesture starts from zero, not from the last one's leftovers",
            0,
            link.mouseEvents.sumOf { it.dx },
        )
    }

    @Test
    fun sensitivityScalesMovement() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { sensitivity = 2.0 }
        input.moveCursor(dx = 10.0, dy = -5.0)
        assertEquals(20, link.mouseEvents.first().dx)
        assertEquals(-10, link.mouseEvents.first().dy)
    }

    // MARK: Clicks

    @Test
    fun tapSendsPressThenRelease() = runTest {
        val link = RecordingLink()
        InputCoordinator(link, this).click(CH9329.MouseButtons.LEFT)
        assertEquals(listOf(0x01, 0x00), link.mouseEvents.map { it.buttons })
    }

    @Test
    fun twoFingerTapSendsRightButton() = runTest {
        val link = RecordingLink()
        InputCoordinator(link, this).click(CH9329.MouseButtons.RIGHT)
        assertEquals(listOf(0x02, 0x00), link.mouseEvents.map { it.buttons })
    }

    // MARK: Scroll

    @Test
    fun scrollEmitsWheelOnly() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { scrollSensitivity = 1.0 }
        input.scroll(dy = 3.0)
        val events = link.mouseEvents
        assertEquals(1, events.size)
        assertEquals(3, events.first().wheel)
        assertEquals(0, events.first().dx)
        assertEquals(0, events.first().dy)
    }

    @Test
    fun scrollCarriesFractionsToo() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { scrollSensitivity = 0.4 }
        repeat(5) { input.scroll(dy = 1.0) }
        assertEquals(2, link.mouseEvents.sumOf { it.wheel })
    }

    // MARK: Keyboard

    @Test
    fun typingSendsThePressReleasePair() = runTest {
        val link = RecordingLink()
        assertTrue(InputCoordinator(link, this).type('a'))
        assertEquals(2, link.keyboardFrames.size)
        assertEquals(CH9329.Key.A.usage, link.keyboardFrames[0][7].toInt())
        assertEquals("the key must come back up", 0, link.keyboardFrames[1][7].toInt())
    }

    @Test
    fun uppercaseCarriesShift() = runTest {
        val link = RecordingLink()
        assertTrue(InputCoordinator(link, this).type('A'))
        assertEquals(CH9329.Modifiers.LEFT_SHIFT, link.keyboardFrames[0][5].toInt())
        assertEquals(0, link.keyboardFrames[1][5].toInt())
    }

    @Test
    fun unmappableCharacterIsReportedAndSendsNothing() = runTest {
        val link = RecordingLink()
        assertFalse(InputCoordinator(link, this).type('€'))
        assertTrue(link.frames.isEmpty())
    }

    @Test
    fun latchedModifierAppliesToTheNextKey() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        link.reset()

        assertTrue(input.tap(CH9329.Key.C))
        assertEquals(CH9329.Modifiers.LEFT_GUI, link.keyboardFrames[0][5].toInt())
        assertEquals(CH9329.Key.C.usage, link.keyboardFrames[0][7].toInt())
        assertEquals(
            "a latched modifier stays down after the key comes up",
            CH9329.Modifiers.LEFT_GUI,
            link.keyboardFrames[1][5].toInt(),
        )
        input.releaseEverything()
    }

    @Test
    fun togglingAModifierTellsTheTargetImmediately() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        assertEquals(CH9329.Modifiers.LEFT_GUI, link.keyboardFrames.last()[5].toInt())

        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        assertEquals(0, link.keyboardFrames.last()[5].toInt())
        assertEquals(0, input.latchedModifiers.value)
    }

    @Test
    fun multipleLatchedModifiersCombine() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        input.toggleModifier(CH9329.Modifiers.LEFT_SHIFT)
        link.reset()

        input.tap(CH9329.Key.FOUR)
        assertEquals(0x0A, link.keyboardFrames[0][5].toInt()) // GUI 0x08 | Shift 0x02
        input.releaseEverything()
    }

    @Test
    fun releaseEverythingClearsLatchesAndTellsTheLink() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_CONTROL)
        input.releaseEverything()

        assertEquals(0, input.latchedModifiers.value)
        assertEquals(1, link.releaseAllCount)
    }
}

// MARK: Held-state keepalive (Addendum C.3)

class KeepaliveTest {

    @Test
    fun nothingHeldSendsNoKeepalive() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        advanceTimeBy(5_000)
        assertTrue("an idle client must stay silent", link.frames.isEmpty())
        assertFalse(input.hasHeldState)
    }

    @Test
    fun aLatchedModifierIsReasserted() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        assertTrue(input.hasHeldState)
        link.reset()

        advanceTimeBy(3_500)
        assertTrue(
            "held state must be re-sent, or the bridge releases it after 3 s",
            link.keyboardFrames.size >= 2,
        )
        input.releaseEverything()
    }

    @Test
    fun keepaliveIsIdempotent() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_CONTROL)
        link.reset()
        advanceTimeBy(3_500)

        val frames = link.keyboardFrames
        assertTrue(frames.size >= 2)
        // Every repeat is the same absolute report — never an edge, never a delta.
        assertTrue(frames.all { it.contentEquals(frames[0]) })
        assertEquals(CH9329.Modifiers.LEFT_CONTROL, frames[0][5].toInt())
        input.releaseEverything()
    }

    @Test
    fun unlatchingStopsTheKeepalive() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI)
        advanceTimeBy(1_500)
        input.toggleModifier(CH9329.Modifiers.LEFT_GUI) // released
        assertFalse(input.hasHeldState)
        link.reset()

        advanceTimeBy(5_000)
        assertTrue("nothing held means nothing to re-assert", link.frames.isEmpty())
    }

    @Test
    fun heldButtonIsReasserted() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.pressButton(CH9329.MouseButtons.LEFT)
        assertTrue(input.hasHeldState)
        link.reset()

        advanceTimeBy(3_500)
        val held = link.mouseEvents.filter { it.buttons == 0x01 }
        assertTrue("a held drag button must keep being asserted", held.size >= 2)
        input.releaseEverything()
    }

    @Test
    fun releasingButtonsStopsTheKeepalive() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.pressButton(CH9329.MouseButtons.LEFT)
        advanceTimeBy(1_500)
        input.releaseButtons()
        link.reset()

        advanceTimeBy(5_000)
        assertTrue(link.frames.isEmpty())
    }

    @Test
    fun releaseEverythingStopsTheKeepalive() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_SHIFT)
        input.pressButton(CH9329.MouseButtons.LEFT)
        input.releaseEverything()
        assertFalse(input.hasHeldState)
        link.reset()

        advanceTimeBy(5_000)
        assertTrue("after release-all there is nothing to keep alive", link.frames.isEmpty())
    }

    @Test
    fun keepaliveIntervalFitsInsideTheBridgeReleaseWindow() = runTest {
        // Addendum C.3: the bridge releases after 3 s of held-state silence. The
        // shipped interval must leave room for a couple of lost packets.
        val shipped = InputCoordinator(RecordingLink(), this).keepaliveIntervalMillis
        assertEquals(1_000, shipped)
        assertTrue("three strikes must still fit inside the window", shipped * 3 <= 3_000)
    }
}
