//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Note.kt
//
//  Display text for a bridge's Note characteristic (docs/ble-protocol.md
//  Addendum E): UTF-8, never a frame, at most 240 bytes, whitespace collapsed.
//  The bridge applies the same truncation, but cutting on this side keeps the
//  write inside one ATT payload and never splits a multi-byte character.

package am.resonator.kontrolator.core

object Note {
    const val MAX_BYTES = 240

    private val whitespace = Regex("\\s+")

    /** Bytes ready for the characteristic; empty for a blank note (clears the display). */
    fun encode(text: String): ByteArray {
        val collapsed = text.replace(whitespace, " ").trim()
        val bytes = collapsed.encodeToByteArray()
        if (bytes.size <= MAX_BYTES) return bytes

        // Back up to a character boundary: a UTF-8 continuation byte is 10xxxxxx.
        var end = MAX_BYTES
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end -= 1
        return bytes.copyOfRange(0, end)
    }
}
