//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A tap a frame-sampling game can see. Steam Deck, 2026-09-15: ENTER worked in
 * every menu while arrows and WASD never moved Baba, because a tap was down only
 * until the next USB poll.
 */
class HeldTapTest {

    /** Byte 7 of a keyboard frame is the first key slot (header 5 + mods + reserved). */
    private fun firstKey(frame: ByteArray) = frame[7].toInt() and 0xFF

    @Test
    fun theKeyIsDownForTheWholeHoldAndUpOnlyAfterIt() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, backgroundScope)
        link.reset()

        val job = launch { input.tapHeld(CH9329.Key.RIGHT_ARROW, holdMillis = 70) }
        runCurrent()
        assertEquals("only the key-down has gone out", 1, link.keyboardFrames.size)
        assertEquals(CH9329.Key.RIGHT_ARROW.usage, firstKey(link.keyboardFrames[0]))

        advanceTimeBy(69)
        runCurrent()
        assertEquals("still held one millisecond before the hold ends", 1, link.keyboardFrames.size)

        advanceTimeBy(2)
        job.join()
        assertEquals(2, link.keyboardFrames.size)
        assertEquals("released", 0, firstKey(link.keyboardFrames[1]))
    }

    @Test
    fun aCancelledHoldStillReleasesTheKey() = runTest {
        // A key left down on somebody else's machine is the failure that must
        // never happen, and cancelling a plan mid-step is ordinary.
        val link = RecordingLink()
        val input = InputCoordinator(link, backgroundScope)
        link.reset()

        val job = launch { input.tapHeld(CH9329.Key.UP_ARROW, holdMillis = 5_000) }
        runCurrent()
        advanceTimeBy(100)
        job.cancelAndJoin()

        val frames = link.keyboardFrames
        assertTrue("a key-down went out", frames.isNotEmpty())
        assertEquals("the last word to the target is key-up", 0, firstKey(frames.last()))
    }

    @Test
    fun theDefaultHoldSpansSeveralFramesAndStaysUnderAutoRepeat() {
        val frame60Hz = 1000.0 / 60
        assertTrue(InputCoordinator.KEY_HOLD_MILLIS > 3 * frame60Hz)
        assertTrue(InputCoordinator.KEY_HOLD_MILLIS < 250)
    }
}

class ModifierTapTest {
    /** Byte 5 of a keyboard frame is the modifier byte (header 5), byte 7 the first key. */
    private fun mods(frame: ByteArray) = frame[5].toInt() and 0xFF
    private fun firstKey(frame: ByteArray) = frame[7].toInt() and 0xFF

    @Test
    fun aLoneSuperIsAModifierOnlyReportThenAnEmptyOne() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, backgroundScope)
        link.reset()

        val job = launch { input.tapModifiersHeld(CH9329.Modifiers.LEFT_GUI, holdMillis = 50) }
        runCurrent()
        assertEquals(1, link.keyboardFrames.size)
        assertEquals("GUI down", CH9329.Modifiers.LEFT_GUI, mods(link.keyboardFrames[0]))
        assertEquals("and no key with it", 0, firstKey(link.keyboardFrames[0]))

        advanceTimeBy(51)
        job.join()
        assertEquals(2, link.keyboardFrames.size)
        assertEquals("all up", 0, mods(link.keyboardFrames[1]))
    }

    @Test
    fun aCancelledModifierTapStillReleases() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, backgroundScope)
        link.reset()
        val job = launch { input.tapModifiersHeld(CH9329.Modifiers.LEFT_GUI, holdMillis = 5_000) }
        runCurrent()
        advanceTimeBy(100)
        job.cancelAndJoin()
        assertEquals("the last word to the target is all-up", 0, mods(link.keyboardFrames.last()))
    }
}
