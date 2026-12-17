//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteTest {

    @Test
    fun whitespaceIsCollapsedAndTrimmed() {
        assertEquals("step 2 looking again", Note.encode("  step 2\n\n  looking\tagain ").decodeToString())
    }

    @Test
    fun blankClears() {
        assertEquals(0, Note.encode("   \n ").size)
    }

    @Test
    fun longTextIsCutAt240Bytes() {
        val bytes = Note.encode("x".repeat(1000))
        assertEquals(Note.MAX_BYTES, bytes.size)
    }

    @Test
    fun truncationNeverSplitsACharacter() {
        // "é" is two bytes; 239 ASCII + "é" straddles the limit.
        val text = "a".repeat(239) + "é" + "tail"
        val bytes = Note.encode(text)
        assertTrue(bytes.size <= Note.MAX_BYTES)
        assertEquals("a".repeat(239), bytes.decodeToString())

        val emoji = "🙂".repeat(100) // 4 bytes each: 240 is a boundary, 241 is not
        assertEquals("🙂".repeat(60), Note.encode(emoji).decodeToString())
    }
}
