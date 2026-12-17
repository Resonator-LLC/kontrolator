//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329EncoderTest.kt
//
//  The golden vectors come from docs/ble-protocol.md §Test checklist — the same
//  byte strings that were poked at the bridge by hand, and the same vectors the
//  iOS CH9329EncoderTests.swift asserts. If the encoder disagrees with these, the
//  bridge will not move a cursor.

package am.resonator.kontrolator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

class CH9329EncoderTest {

    // MARK: Golden vectors

    @Test
    fun goldenKeyPressA() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        assertEquals("57 AB 00 02 08 00 00 04 00 00 00 00 00 10", hex(state.frame))
    }

    @Test
    fun goldenKeyReleaseAll() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        state.release(CH9329.Key.A.usage)
        assertEquals("57 AB 00 02 08 00 00 00 00 00 00 00 00 0C", hex(state.frame))
    }

    @Test
    fun goldenReset() {
        assertEquals("57 AB 00 0F 00 11", hex(CH9329.reset()))
    }

    @Test
    fun goldenRelativeWiggle() {
        assertEquals("57 AB 00 05 05 01 00 0A 0A 00 21", hex(CH9329.mouseRelative(dx = 10, dy = 10)))
    }

    // MARK: Framing

    @Test
    fun checksumIsSumOfPrecedingBytesTruncated() {
        val frame = CH9329.frame(CH9329.Command.KEYBOARD, byteArrayOf(0, 0, 4, 0, 0, 0, 0, 0))
        assertEquals(CH9329.checksum(frame.copyOfRange(0, frame.size - 1)), frame.last())
    }

    @Test
    fun everyFrameCarriesHeaderAndLength() {
        val frames = listOf(
            CH9329.reset(),
            CH9329.getInfo(),
            CH9329.mouseRelative(dx = -1, dy = -1),
            CH9329.mouseAbsolute(x = 0, y = 0),
            CH9329.KeyboardState().frame,
        )
        for (frame in frames) {
            assertEquals("header: ${hex(frame)}", "57 AB 00", hex(frame.copyOfRange(0, 3)))
            assertEquals(
                "LEN must exclude header, cmd, len, sum: ${hex(frame)}",
                frame.size - 6,
                frame[4].toInt(),
            )
        }
    }

    @Test
    fun getInfoIsEmptyPayload() {
        assertEquals("57 AB 00 01 00 03", hex(CH9329.getInfo()))
    }

    // MARK: Mouse

    @Test
    fun negativeDeltasEncodeAsTwosComplement() {
        val frame = CH9329.mouseRelative(dx = -1, dy = -128, wheel = -1)
        assertEquals("01 00 FF 80 FF", hex(frame.copyOfRange(5, 10)))
    }

    @Test
    fun buttonsAreABitfield() {
        val frame = CH9329.mouseRelative(buttons = CH9329.MouseButtons.LEFT or CH9329.MouseButtons.RIGHT)
        assertEquals(0x03, frame[6].toInt())
    }

    @Test
    fun absoluteCoordinatesAreLittleEndianAndClamped() {
        val frame = CH9329.mouseAbsolute(x = 0x0123, y = 0xFFFF)
        // x = 0x0123 → 23 01; y clamps to 4095 (0x0FFF) → FF 0F
        assertEquals("23 01 FF 0F", hex(frame.copyOfRange(7, 11)))
    }

    // MARK: Keyboard state

    @Test
    fun sixSlotsFillThenPressesAreDropped() {
        val state = CH9329.KeyboardState()
        for (key in listOf(0x04, 0x05, 0x06, 0x07, 0x08, 0x09)) {
            assertTrue(state.press(key))
        }
        assertTrue(state.isFull)
        assertFalse(state.press(0x0A))
        assertEquals(listOf(0x04, 0x05, 0x06, 0x07, 0x08, 0x09), state.slots.toList())
    }

    @Test
    fun repeatedPressDoesNotConsumeASecondSlot() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        state.press(CH9329.Key.A.usage)
        assertEquals(listOf(0x04, 0, 0, 0, 0, 0), state.slots.toList())
    }

    @Test
    fun releaseCompactsRemainingKeys() {
        val state = CH9329.KeyboardState()
        state.press(0x04)
        state.press(0x05)
        state.press(0x06)
        state.release(0x05)
        assertEquals(listOf(0x04, 0x06, 0, 0, 0, 0), state.slots.toList())
    }

    @Test
    fun modifiersRideInByteZero() {
        val state = CH9329.KeyboardState()
        state.pressModifiers(CH9329.Modifiers.LEFT_SHIFT)
        state.pressModifiers(CH9329.Modifiers.LEFT_GUI)
        state.press(CH9329.Key.A.usage)
        assertEquals("57 AB 00 02 08 0A 00 04 00 00 00 00 00 1A", hex(state.frame))
    }

    @Test
    fun releaseAllClearsModifiersAndSlots() {
        val state = CH9329.KeyboardState()
        state.pressModifiers(CH9329.Modifiers.LEFT_CONTROL)
        state.press(0x04)
        state.releaseAll()
        assertEquals("57 AB 00 02 08 00 00 00 00 00 00 00 00 0C", hex(state.frame))
    }

    // MARK: Typing

    @Test
    fun lowercaseTypesWithoutShift() {
        val frames = CH9329.typeFrames('a')!!
        assertEquals(
            listOf(
                "57 AB 00 02 08 00 00 04 00 00 00 00 00 10",
                "57 AB 00 02 08 00 00 00 00 00 00 00 00 0C",
            ),
            frames.map(::hex),
        )
    }

    @Test
    fun uppercaseTypesWithLeftShift() {
        val frames = CH9329.typeFrames('A')!!
        assertEquals("57 AB 00 02 08 02 00 04 00 00 00 00 00 12", hex(frames.first()))
    }

    @Test
    fun digitsAndSymbolsMapToUsLayout() {
        assertEquals(CH9329.Key.ONE, CH9329.usageFor('1')?.key)
        assertEquals(CH9329.Key.ZERO, CH9329.usageFor('0')?.key)
        assertEquals(CH9329.Key.NINE, CH9329.usageFor('9')?.key)
        assertEquals(CH9329.Key.ONE, CH9329.usageFor('!')?.key)
        assertEquals(true, CH9329.usageFor('!')?.shift)
        assertEquals(CH9329.Key.SLASH, CH9329.usageFor('?')?.key)
        assertEquals(CH9329.Key.SPACE, CH9329.usageFor(' ')?.key)
    }

    @Test
    fun unmappableCharacterYieldsNull() {
        assertNull(CH9329.usageFor('é'))
        assertNull(CH9329.typeFrames('€'))
    }

    @Test
    fun letterUsagesCoverTheAlphabetContiguously() {
        for ((offset, character) in "abcdefghijklmnopqrstuvwxyz".withIndex()) {
            assertEquals("$character", 0x04 + offset, CH9329.usageFor(character)?.key?.usage)
        }
    }
}
