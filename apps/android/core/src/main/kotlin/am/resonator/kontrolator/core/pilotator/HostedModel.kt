//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HostedModel.kt
//
//  The models the hosted pilotator offers, from its `models` verb: one row per
//  model the phone may name in `act` (`model`). Read by column name, so the
//  service can add columns without breaking the picker.
//
//  Only models that can look at a picture are offered: every step of a task
//  sends a photo, so a text-only model could never answer one. `vision` absent
//  means unknown, and unknown is offered — the service falls back to its
//  default for a model it cannot serve, so a wrong guess costs nothing.

package am.resonator.kontrolator.core.pilotator

data class HostedModel(
    /** What the phone sends as `model` in `act`. */
    val id: String,
    val displayName: String,
    /** Turns per step from the ledger's price table; null = not priced yet. */
    val costTurns: Double?,
    val available: Boolean,
    val isDefault: Boolean,
    val vision: Boolean?,
) {
    companion object {
        fun fromRows(columns: List<String>, rows: List<List<Any?>>): List<HostedModel> {
            fun col(name: String) = columns.indexOf(name)
            val id = col("id"); val name = col("display_name"); val kind = col("kind")
            val cost = col("cost_turns"); val available = col("available")
            val default = col("default"); val vision = col("vision")
            if (id < 0) return emptyList()
            return rows.mapNotNull { row ->
                fun cell(i: Int): Any? = if (i >= 0 && i < row.size) row[i] else null
                fun flag(i: Int): Boolean? = when (val v = cell(i)) {
                    null -> null
                    is Number -> v.toLong() != 0L
                    is Boolean -> v
                    else -> v.toString().trim().let { it == "1" || it.equals("true", true) }
                }
                val modelId = cell(id)?.toString()?.trim().orEmpty()
                if (modelId.isEmpty()) return@mapNotNull null
                // Agents (`pilot`) answer questions, not screens: not a choice here.
                if (kind >= 0 && cell(kind)?.toString() != "model") return@mapNotNull null
                if (flag(vision) == false) return@mapNotNull null
                HostedModel(
                    id = modelId,
                    displayName = cell(name)?.toString()?.trim()?.ifEmpty { null } ?: modelId,
                    costTurns = (cell(cost) as? Number)?.toDouble() ?: cell(cost)?.toString()?.toDoubleOrNull(),
                    available = flag(available) ?: true,
                    isDefault = flag(default) ?: false,
                    vision = flag(vision),
                )
            }
        }

        /**
         * What the top bar shows for [chosenId] among [models]; "auto" = the
         * service picks. A saved choice this app may no longer use is not sent,
         * so it reads "auto" too — the pill must name what will actually run.
         */
        fun label(models: List<HostedModel>, chosenId: String): String {
            if (chosenId.isBlank()) return "auto"
            val chosen = models.firstOrNull { it.id == chosenId } ?: return chosenId
            return if (chosen.available) chosen.displayName else "auto"
        }
    }
}
