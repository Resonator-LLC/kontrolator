//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Scenarios.kt
//
//  What kontrolator is looking at, and the prompt the pilotator uses for it.
//
//  The prompts are not in the app. They are skills stored as RDF in the
//  pilotator's resonator node (pilotator/skills.py, seeded from
//  docs/skills/kontrolator-skills.ttl), fetched with the `scenarios` verb and
//  shown on the Prompts sheet exactly as the planner uses them — so what the
//  person reads IS what the model is sent. Picking one sets `target.os_hint`
//  on every request, which is how the planner knows which skill applies.
//
//  Pure, so the row decoding is tested in core.

package am.resonator.kontrolator.core.pilotator

data class Scenario(
    /** ktr:key — sent as target.os_hint. */
    val key: String,
    val label: String,
    /**
     * Whether the agent is offered the pointer at this screen. "withheld" is a
     * POLICY (keyboard-first), not a statement that the hardware lacks a mouse.
     */
    val pointerWithheld: Boolean,
    /** The exact text spliced into the system prompt. */
    val prompt: String,
    /** How many rig measurements back this skill. 0 = guidance only. */
    val observations: Int,
) {
    companion object {
        /** The fallback the service uses for an unnamed or unknown screen. */
        const val UNKNOWN = "unknown"

        /**
         * Decodes the `scenarios` verb's result: named columns, one row per
         * screen. A row with no key is skipped rather than shown as a blank
         * choice that would send an empty os_hint.
         */
        fun fromRows(columns: List<String>, rows: List<List<Any?>>): List<Scenario> {
            fun index(name: String) = columns.indexOf(name)
            val key = index("key")
            if (key < 0) return emptyList()
            val label = index("label")
            val pointer = index("pointer")
            val prompt = index("prompt")
            val observations = index("observations")
            return rows.mapNotNull { row ->
                fun cell(i: Int): Any? = if (i >= 0 && i < row.size) row[i] else null
                val k = cell(key)?.toString()?.trim().orEmpty()
                if (k.isEmpty()) return@mapNotNull null
                Scenario(
                    key = k,
                    label = cell(label)?.toString().orEmpty().ifBlank { k },
                    pointerWithheld = cell(pointer)?.toString() == "withheld",
                    prompt = cell(prompt)?.toString().orEmpty(),
                    observations = (cell(observations) as? Number)?.toInt()
                        ?: cell(observations)?.toString()?.toIntOrNull()
                        ?: 0,
                )
            }
        }
    }
}
