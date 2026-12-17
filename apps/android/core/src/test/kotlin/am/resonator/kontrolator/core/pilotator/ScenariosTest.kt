//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenariosTest {

    private val columns = listOf("key", "label", "pointer", "prompt", "observations")

    @Test
    fun rowsDecodeByColumnNameNotPosition() {
        val shuffled = listOf("prompt", "observations", "key", "pointer", "label")
        val rows = listOf(listOf("Work in keys.", 6L, "steamos-game-mode", "withheld", "Steam Deck — Game Mode"))
        val s = Scenario.fromRows(shuffled, rows).single()
        assertEquals("steamos-game-mode", s.key)
        assertEquals("Steam Deck — Game Mode", s.label)
        assertEquals("Work in keys.", s.prompt)
        assertEquals(6, s.observations)
        assertTrue(s.pointerWithheld)
    }

    @Test
    fun aRowWithNoKeyIsSkippedRatherThanOfferedAsABlankChoice() {
        // A blank key would be sent as an empty os_hint.
        val rows = listOf(
            listOf("", "nameless", "withheld", "p", 0L),
            listOf("ipados", "iPad", "withheld", "p", 2L),
        )
        assertEquals(listOf("ipados"), Scenario.fromRows(columns, rows).map { it.key })
    }

    @Test
    fun onlyTheWordWithheldWithholds() {
        val rows = listOf(listOf("a", "A", "offered", "p", 0L), listOf("b", "B", null, "p", 0L))
        assertFalse(Scenario.fromRows(columns, rows).any { it.pointerWithheld })
    }

    @Test
    fun aMissingKeyColumnYieldsNothing() {
        assertTrue(Scenario.fromRows(listOf("label"), listOf(listOf("x"))).isEmpty())
    }

    @Test
    fun aBlankLabelFallsBackToTheKey() {
        val s = Scenario.fromRows(columns, listOf(listOf("unknown", "", "withheld", "p", "0"))).single()
        assertEquals("unknown", s.label)
        assertEquals(0, s.observations)
    }
}
