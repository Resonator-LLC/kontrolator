//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidReportDecoder.kt
//
//  The inverse of the encoder, for HID device mode: the coordinator speaks CH9329
//  frames to every link, and this link's far end is not a bridge but the phone's
//  own Bluetooth HID device profile — so frames are decoded back into the HID
//  reports they carry. KB_GENERAL's 8 data bytes ARE the boot keyboard input
//  report, and MOUSE_REL's data maps to the 4-byte relative mouse report by
//  dropping its 0x01 marker byte.
//
//  Report IDs match the pi-gadget's descriptors (kontrolator-gadget.sh): keyboard
//  = 1, relative mouse = 2, absolute pointer = 3 (since 0.4.4). One CMD→report-ID
//  table for the whole product. MOUSE_ABS scales 4096ths to the descriptor's
//  0..32767 exactly as gadgetd does (×8).

package am.resonator.kontrolator.core

object HidReportDecoder {

    const val KEYBOARD_REPORT_ID = 1
    const val MOUSE_REPORT_ID = 2
    const val ABSOLUTE_REPORT_ID = 3

    const val KEYBOARD_REPORT_SIZE = 8
    const val MOUSE_REPORT_SIZE = 4
    const val ABSOLUTE_REPORT_SIZE = 6

    sealed class Decoded {
        /** The 8-byte boot keyboard input report (modifiers, reserved, k1…k6). */
        data class Keyboard(val report: ByteArray) : Decoded() {
            override fun equals(other: Any?) = other is Keyboard && report.contentEquals(other.report)
            override fun hashCode() = report.contentHashCode()
        }

        /** The 4-byte relative mouse report (buttons, dx, dy, wheel). */
        data class MouseRel(val report: ByteArray) : Decoded() {
            override fun equals(other: Any?) = other is MouseRel && report.contentEquals(other.report)
            override fun hashCode() = report.contentHashCode()
        }

        /** The 6-byte absolute pointer report (buttons, xL, xH, yL, yH, wheel), x/y 0..32767. */
        data class MouseAbs(val report: ByteArray) : Decoded() {
            override fun equals(other: Any?) = other is MouseAbs && report.contentEquals(other.report)
            override fun hashCode() = report.contentHashCode()
        }

        /** 0x0F — release everything: zero reports on both IDs. */
        data object Reset : Decoded()

        /** 0x01 — answered locally by HidLink; never reaches the host. */
        data object GetInfo : Decoded()

        /** Malformed, or a command HID device mode cannot express. */
        data class Unsupported(val command: Int?) : Decoded()
    }

    /**
     * Decode one complete CH9329 frame. Validates header, length and checksum —
     * garbage in must not become a report on the host.
     */
    fun decode(frame: ByteArray): Decoded {
        if (frame.size < 6 || frame.size != 6 + (frame[4].toInt() and 0xFF)) {
            return Decoded.Unsupported(null)
        }
        if (frame[0] != 0x57.toByte() || frame[1] != 0xAB.toByte() || frame[2] != 0x00.toByte()) {
            return Decoded.Unsupported(null)
        }
        if (frame[frame.size - 1] != CH9329.checksum(frame.copyOfRange(0, frame.size - 1))) {
            return Decoded.Unsupported(null)
        }
        val command = frame[3].toInt() and 0xFF
        val data = frame.copyOfRange(5, frame.size - 1)

        return when (command) {
            CH9329.Command.KEYBOARD ->
                if (data.size == KEYBOARD_REPORT_SIZE) Decoded.Keyboard(data)
                else Decoded.Unsupported(command)

            CH9329.Command.MOUSE_REL ->
                // data = [0x01, buttons, dx, dy, wheel] → report drops the marker.
                if (data.size == 5 && data[0] == 0x01.toByte()) {
                    Decoded.MouseRel(data.copyOfRange(1, 5))
                } else {
                    Decoded.Unsupported(command)
                }

            CH9329.Command.MOUSE_ABS ->
                // data = [0x02, buttons, xL, xH, yL, yH, wheel], x/y in 4096ths →
                // report [buttons, xL, xH, yL, yH, wheel] in 0..32767 (×8, as gadgetd).
                if (data.size == 7 && data[0] == 0x02.toByte()) {
                    val x = minOf((data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8), 4095) * 8
                    val y = minOf((data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8), 4095) * 8
                    Decoded.MouseAbs(byteArrayOf(
                        (data[1].toInt() and 0x1F).toByte(),
                        (x and 0xFF).toByte(), (x shr 8).toByte(),
                        (y and 0xFF).toByte(), (y shr 8).toByte(),
                        data[6],
                    ))
                } else {
                    Decoded.Unsupported(command)
                }

            CH9329.Command.RESET -> Decoded.Reset
            CH9329.Command.GET_INFO -> Decoded.GetInfo
            else -> Decoded.Unsupported(command)
        }
    }
}
