//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Prompts.kt
//
//  What the model is shown — a port of capabilities.actions_for /
//  actions_block / pointer_rule / provenance_line and planner.system_text /
//  plan_schema / user_text. The words come from PlannerParts; this file only
//  decides which of them apply, in the same order the service does.

package am.resonator.kontrolator.core.pilotator.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The screen skill the planner splices in: its prompt block and pointer policy. */
data class LocalScenario(val prompt: String, val withholdsPointer: Boolean)

class Prompts(private val parts: PlannerParts) {

    /**
     * capabilities.actions_for. `withholdPointer` is the screen's POLICY and
     * withholds only the relative pointer (WITHHELD_BY_POLICY); `canPoint` is
     * the app BUILD (schema.POINT_SINCE) — neither is a fact about the bridge.
     */
    fun actionsFor(caps: CapsReport, executor: String, withholdPointer: Boolean, canPoint: Boolean = false): List<String> {
        if (executor == "human") return parts.humanActions
        val aimed = aiming(caps, canPoint)
        return parts.actionSpecs.filter { spec ->
            val needs = spec.needs ?: return@filter true
            if (withholdPointer && needs in PlannerParts.WITHHELD_BY_POLICY &&
                !(aimed && spec.name in PlannerParts.AIMED_DESPITE_POLICY)
            ) return@filter false
            if (spec.name == "point" && !canPoint) return@filter false
            var state = caps.state(needs)
            if (state == "absent") PlannerParts.ALSO_FORWARDED_BY[spec.name]?.let { state = caps.state(it) }
            when (state) {
                "absent" -> false
                "degraded" -> degradesTo(caps, needs) == null
                else -> true
            }
        }.map { it.name }
    }

    /**
     * capabilities.aiming: the build can send `point` AND the tentacle forwards
     * an absolute pointer that is not merely relative moves wearing a coordinate
     * (a degraded absolute beside a working relative). One answer shared by the
     * action list and the pointer rule, which drifted apart in 7ab7574.
     */
    fun aiming(caps: CapsReport, canPoint: Boolean): Boolean {
        if (!canPoint) return false
        return when (caps.state("pointer.absolute")) {
            "absent" -> false
            "degraded" -> degradesTo(caps, "pointer.absolute") == null
            else -> true
        }
    }

    /** capabilities._degrades_to: where a degraded role's reduced form already lives. */
    private fun degradesTo(caps: CapsReport, role: String): String? =
        if (role == "pointer.absolute" && caps.state("pointer.relative") in listOf("forwards", "degraded")) "pointer.relative" else null

    fun roleFor(action: String): String? = parts.actionSpecs.firstOrNull { it.name == action }?.needs

    private fun actionsBlock(caps: CapsReport, executor: String, withholdPointer: Boolean, canPoint: Boolean, scrollDown: Boolean, scrollPrimed: Boolean): String {
        val allowed = actionsFor(caps, executor, withholdPointer, canPoint).toSet()
        val aimed = aiming(caps, canPoint) && "point" in allowed
        return parts.actionSpecs.filter { it.name in allowed }.joinToString("\n") {
            when {
                it.name == "scroll" -> scrollLine(scrollDown, scrollPrimed)
                it.name == "click" -> if (aimed) parts.clickLineAimed else parts.clickLinePlain
                else -> it.line
            }
        }
    }

    /** capabilities.scroll_line: a primed build necessarily has the new sign. */
    private fun scrollLine(scrollDown: Boolean, scrollPrimed: Boolean): String = when {
        scrollPrimed -> parts.scrollLineDownPrimed
        scrollDown -> parts.scrollLineDownRetry
        else -> parts.scrollLineUpRetry
    }

    /** capabilities.pointer_rule: an AIMED variant when this build can point and the absolute pointer works. */
    private fun pointerRule(caps: CapsReport, withholdPointer: Boolean, canPoint: Boolean): String {
        val aimed = aiming(caps, canPoint)
        if (withholdPointer) return if (aimed) parts.pointerAimedWithheld else parts.pointerWithheld
        if (aimed) return parts.pointerAimed
        return when (caps.state("pointer.relative")) {
            "absent" -> parts.pointerAbsent
            "degraded" -> parts.pointerForwards + parts.pointerDegradedSuffix.replace(
                "{note}", caps.note("pointer.relative").ifEmpty { parts.pointerDegradedDefaultNote },
            )
            else -> parts.pointerForwards
        }
    }

    private fun provenanceLine(caps: CapsReport): String = when {
        !caps.present -> ""
        caps.source == "declared" -> parts.provenanceDeclared.replace("{impl}", caps.impl)
        else -> parts.provenanceDerived.replace("{impl}", caps.impl)
    }

    /**
     * planner.system_text. `modifierTap` and `canPoint` are the calling build's
     * (PlannerParts.modifierTap / canPoint); both default to the restrictive
     * answer an unknown build gets.
     */
    fun systemText(
        caps: CapsReport,
        executor: String,
        scenario: LocalScenario?,
        modifierTap: Boolean = false,
        canPoint: Boolean = false,
        scrollDown: Boolean = false,
        scrollPrimed: Boolean = false,
    ): String {
        if (executor == "human") return parts.humanSystem
        val withhold = scenario?.withholdsPointer == true
        var text = parts.systemHead + actionsBlock(caps, executor, withhold, canPoint, scrollDown, scrollPrimed) + parts.systemKeys +
            (if (modifierTap) parts.modRuleTap else parts.modRuleNoTap) +
            pointerRule(caps, withhold, canPoint) + parts.systemRules
        val provenance = provenanceLine(caps)
        if (provenance.isNotEmpty()) text += "\n\n" + provenance
        val block = scenario?.prompt.orEmpty()
        if (block.isNotEmpty()) text += "\n\n" + block
        return text
    }

    /** planner.plan_schema: the same allow-set as the prompt and the clamp. */
    fun planSchema(caps: CapsReport, executor: String, scenario: LocalScenario?, canPoint: Boolean = false): JsonObject {
        if (executor == "human") return parts.humanPlanSchema
        val allowed = actionsFor(caps, executor, scenario?.withholdsPointer == true, canPoint)
        val properties = linkedMapOf<String, JsonElement>(
            "t" to buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(allowed.map { JsonPrimitive(it) }))
            },
        )
        for (name in allowed) {
            (parts.actionProperties[name] as? JsonObject)?.forEach { (k, v) -> properties[k] = v }
        }
        fun str() = buildJsonObject { put("type", "string") }
        return buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("observe", str())
                put("confirmed", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(parts.confirmed.map { JsonPrimitive(it) }))
                })
                put("think", str())
                put("say", str())
                put("expect", str())
                put("done", buildJsonObject { put("type", "boolean") })
                put("risk", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(JsonPrimitive("low")); add(JsonPrimitive("high")) })
                })
                put("actions", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", JsonObject(properties))
                        put("required", buildJsonArray { add(JsonPrimitive("t")) })
                        put("additionalProperties", false)
                    })
                })
            })
            put("required", JsonArray(listOf("observe", "think", "say", "expect", "done", "risk", "actions").map { JsonPrimitive(it) }))
            put("additionalProperties", false)
        }
    }

    fun userText(req: LocalRequest): String {
        val human = req.executor == "human"
        val modeText = when {
            req.mode == "handsfree" -> "hands-free spoken conversation — this is one turn; the camera stays on the screen"
            human -> "the person reads each instruction, does it, then the phone looks again"
            else -> "the person reviews the first step before it runs; later steps run as you return them"
        }
        val lines = mutableListOf(
            "Mode: ${req.mode} ($modeText).",
            if (human) "Executor: human (the person does the actions; you instruct)."
            else "OS hint from the phone: ${req.osHint}. Keyboard layout: ${req.layout}. Mouse: ${req.mouse}.",
            "Step ${req.step} of at most ${req.maxSteps}." +
                if (req.step > 0) " The photo shows the screen AFTER your previous step ran; check it worked before continuing."
                else " This is the starting screen.",
        )
        if (req.previousDropped.isNotEmpty() && req.step > 0) {
            lines += "YOUR PREVIOUS STEP DID NOT RUN AS YOU PLANNED IT. These parts of it were discarded and never " +
                "reached the screen, so the photo cannot show them:"
            req.previousDropped.forEach { lines += "- $it" }
            lines += "Do not plan the same thing again; choose a form that will be accepted."
        }
        req.unchangedSinceStep?.let { unchanged ->
            lines += "A coarse comparison of this photo with the one after step $unchanged found no LARGE change. " +
                "It cannot see small changes — a cursor, a highlight moving, a selection box, or a game " +
                "character moving a tile or two — so it is NOT evidence that your keys did nothing. Look at " +
                "the photo yourself and compare positions carefully before deciding the step failed."
        }
        if (req.history.isNotEmpty()) {
            lines += "This task so far (oldest first):"
            for (h in req.history) {
                val conf = if (h.confirmed == null) "" else "; confirmed: ${h.confirmed}"
                val exp = if (h.expect.isNotEmpty()) "; expected: ${h.expect}" else ""
                lines += "- step: asked ${Py.reprString(h.instruction)}; observed: ${h.observe.ifEmpty { "-" }}; " +
                    "said: ${Py.reprString(h.say)}; ${if (human) "instructed" else "did"}: ${h.actionsSummary.ifEmpty { "nothing" }}" +
                    exp + conf
            }
        }
        lines += ""
        lines += "Goal: ${req.instruction}"
        return lines.joinToString("\n")
    }
}
