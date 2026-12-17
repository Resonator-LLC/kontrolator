//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class HostedModelTest {
    private val columns = listOf("id", "display_name", "kind", "verb", "cost_turns", "available", "default", "alias", "vision")

    @Test
    fun `reads models and drops agents and text-only models`() {
        val rows = listOf(
            listOf("claude-sonnet-5", "Claude Sonnet 5", "model", "process", 1.0, 1L, 1L, "sonnet", 1L),
            listOf("claude-opus-5", "Claude Opus 5", "model", "process", 3L, 1L, 0L, "opus", 1L),
            listOf("deepseek-v3.2", "DeepSeek V3.2", "model", "process", null, 1L, 0L, "deepseek-v3.2", 0L),
            listOf("hermes", "Hermes agent", "agent", "pilot", 5L, 1L, 0L, "x", null),
            listOf("claude-haiku-4-5-20251001", "Claude Haiku 4.5", "model", "process", 0.5, 0L, 0L, "haiku", null),
        )
        val models = HostedModel.fromRows(columns, rows)
        assertEquals(listOf("claude-sonnet-5", "claude-opus-5", "claude-haiku-4-5-20251001"), models.map { it.id })
        assertTrue(models[0].isDefault)
        assertEquals(3.0, models[1].costTurns!!, 0.0)
        assertFalse(models[2].available)
        assertNull(models[2].vision) // unknown is offered
    }

    @Test
    fun `columns are read by name and extra columns are ignored`() {
        val models = HostedModel.fromRows(listOf("session", "id", "available"), listOf(listOf(1L, "m1", 1L)))
        assertEquals("m1", models.single().displayName)
        assertNull(models.single().costTurns)
    }

    @Test
    fun `label is auto when nothing is chosen, the id when the model is gone`() {
        val models = listOf(HostedModel("a", "Model A", 1.0, true, true, true))
        assertEquals("auto", HostedModel.label(models, ""))
        assertEquals("Model A", HostedModel.label(models, "a"))
        assertEquals("gone", HostedModel.label(models, "gone"))
    }

    @Test
    fun `a saved choice this app may no longer use reads auto`() {
        val models = listOf(HostedModel("haiku", "Claude Haiku 4.5", 0.5, available = false, isDefault = false, vision = true))
        assertEquals("auto", HostedModel.label(models, "haiku"))
    }
}
