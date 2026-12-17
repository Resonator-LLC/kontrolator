//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidReportDecoderTest.kt
//
//  decode(encode(x)) is the whole contract: what the coordinator encodes must
//  come back out as exactly the report the host would have seen through the Pi.

package am.resonator.kontrolator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HidReportDecoderTest {

    @Test
    fun keyboardFrameDecodesToTheBootReport() {
        val state = CH9329.KeyboardState()
        state.pressModifiers(CH9329.Modifiers.LEFT_SHIFT)
        state.press(CH9329.Key.A.usage)

        val decoded = HidReportDecoder.decode(state.frame)
        assertTrue(decoded is HidReportDecoder.Decoded.Keyboard)
        // The frame's 8 data bytes ARE the report.
        assertTrue((decoded as HidReportDecoder.Decoded.Keyboard).report.contentEquals(state.report))
        assertEquals(8, decoded.report.size)
        assertEquals(CH9329.Modifiers.LEFT_SHIFT, decoded.report[0].toInt())
        assertEquals(CH9329.Key.A.usage, decoded.report[2].toInt())
    }

    @Test
    fun mouseRelFrameDropsTheMarkerByte() {
        val frame = CH9329.mouseRelative(buttons = CH9329.MouseButtons.LEFT, dx = -3, dy = 7, wheel = -1)
        val decoded = HidReportDecoder.decode(frame)
        assertTrue(decoded is HidReportDecoder.Decoded.MouseRel)
        assertEquals("01 FD 07 FF", hex((decoded as HidReportDecoder.Decoded.MouseRel).report))
    }

    @Test
    fun resetDecodesToReset() {
        assertEquals(HidReportDecoder.Decoded.Reset, HidReportDecoder.decode(CH9329.reset()))
    }

    @Test
    fun getInfoDecodesToGetInfo() {
        assertEquals(HidReportDecoder.Decoded.GetInfo, HidReportDecoder.decode(CH9329.getInfo()))
    }

    @Test
    fun mouseAbsBecomesTheAbsoluteReportScaledLikeTheGadget() {
        // 4096ths ×8 → the descriptor's 0..32767, as kontrolator_gadgetd does.
        val decoded = HidReportDecoder.decode(CH9329.mouseAbsolute(buttons = 1, x = 2048, y = 4095, wheel = -1))
        val x = 2048 * 8
        val y = 4095 * 8
        assertEquals(
            HidReportDecoder.Decoded.MouseAbs(byteArrayOf(
                1, (x and 0xFF).toByte(), (x shr 8).toByte(), (y and 0xFF).toByte(), (y shr 8).toByte(), -1,
            )),
            decoded,
        )
    }

    @Test
    fun theAbsoluteCornersAreZeroAndJustUnderTheTop() {
        val origin = HidReportDecoder.decode(CH9329.mouseAbsolute(x = 0, y = 0)) as HidReportDecoder.Decoded.MouseAbs
        assertTrue(origin.report.contentEquals(ByteArray(6)))
        val far = HidReportDecoder.decode(CH9329.mouseAbsolute(x = 4095, y = 4095)) as HidReportDecoder.Decoded.MouseAbs
        assertEquals(32760, (far.report[1].toInt() and 0xFF) or ((far.report[2].toInt() and 0xFF) shl 8))
    }

    @Test
    fun everyEncoderOutputRoundTrips() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.Q.usage)
        val frames = listOf(
            state.frame,
            CH9329.mouseRelative(dx = 127, dy = -128),
            CH9329.mouseAbsolute(x = 1234, y = 3210),
            CH9329.reset(),
            CH9329.getInfo(),
        ) + CH9329.typeFrames('X')!!

        for (frame in frames) {
            val decoded = HidReportDecoder.decode(frame)
            assertTrue(
                "encoder output must never be Unsupported: ${hex(frame)} → $decoded",
                decoded !is HidReportDecoder.Decoded.Unsupported,
            )
        }
    }

    @Test
    fun garbageIsRefusedNotForwarded() {
        val malformed = listOf(
            ByteArray(0),
            byteArrayOf(0x57, 0xAB.toByte()),
            byteArrayOf(1, 2, 3, 4, 5, 6),
            // Right shape, wrong checksum.
            CH9329.reset().also { it[it.size - 1] = (it.last() + 1).toByte() },
            // Truncated keyboard frame.
            CH9329.KeyboardState().frame.copyOfRange(0, 10),
        )
        for (bytes in malformed) {
            assertTrue(
                "garbage must decode to Unsupported: ${hex(bytes)}",
                HidReportDecoder.decode(bytes) is HidReportDecoder.Decoded.Unsupported,
            )
        }
    }
}
