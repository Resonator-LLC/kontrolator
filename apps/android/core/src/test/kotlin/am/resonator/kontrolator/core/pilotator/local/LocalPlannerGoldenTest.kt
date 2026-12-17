//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator.local

import am.resonator.kontrolator.core.pilotator.plannerAsset
import am.resonator.kontrolator.core.pilotator.serviceFixture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * THE DRIFT GUARD for planning on the phone. Every case in
 * pilotator/testdata/planner_golden.json was produced by the service's own
 * planner (pilotator/export_golden.py); the port must reproduce each one
 * exactly — the prompt a model reads, the schema it is held to, and what the
 * clamp makes of its answer. pilotator/test_golden.py fails if the file is stale,
 * so a Python change cannot quietly leave the phone behind.
 */
class LocalPlannerGoldenTest {

    private val parts = PlannerParts.parse(serviceFixture("planner_parts.json").readText())
    private val golden = Json.parseToJsonElement(serviceFixture("planner_golden.json").readText()).jsonObject
    private val prompts = Prompts(parts)
    private val clamp = PlanClamp(parts, prompts)

    @Test
    fun theAssetShippedWithTheAppIsTheSameExport() {
        val asset = plannerAsset()
        assertTrue("app asset missing: $asset", asset.isFile)
        assertEquals(serviceFixture("planner_parts.json").readText(), asset.readText())
    }

    @Test
    fun promptsSchemasAndUserTextMatchTheService() {
        val cases = golden["prompts"]!!.jsonArray
        assertTrue("the golden file lost prompt cases", cases.size >= 40)
        val failures = mutableListOf<String>()
        for (element in cases) {
            val case = element.jsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val request = LocalRequest.parse(case["request"]!!.jsonPrimitive.content, parts)
            val scenarioPrompt = case["scenario_prompt"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
            val scenario = scenarioPrompt?.let { LocalScenario(it, case["withhold_pointer"]!!.jsonPrimitive.boolean) }

            // The build gates, decided from the request's own app_version as the
            // service decides them — and held to the service's answer.
            val modifierTap = parts.modifierTap(request.appVersion)
            val canPoint = parts.canPoint(request.appVersion)
            val scrollDown = parts.scrollDown(request.appVersion)
            val scrollPrimed = parts.scrollPrimed(request.appVersion)
            // Required, not optional: a golden case that lost the key must fail, not skip.
            val wantDown = case["scroll_down"]!!.jsonPrimitive.boolean
            val wantPrimed = case["scroll_primed"]!!.jsonPrimitive.boolean
            if (scrollDown != wantDown) failures += "$name: scroll_down $scrollDown"
            if (scrollPrimed != wantPrimed) failures += "$name: scroll_primed $scrollPrimed"
            if (modifierTap != case["modifier_tap"]!!.jsonPrimitive.boolean) failures += "$name: modifier_tap $modifierTap"
            if (canPoint != case["can_point"]!!.jsonPrimitive.boolean) failures += "$name: can_point $canPoint"

            val allowed = prompts.actionsFor(request.caps, request.executor, scenario?.withholdsPointer == true, canPoint)
            val wantAllowed = case["allowed"]!!.jsonArray.map { it.jsonPrimitive.content }
            if (allowed != wantAllowed) failures += "$name: allowed $allowed != $wantAllowed"

            val system = prompts.systemText(request.caps, request.executor, scenario, modifierTap, canPoint, scrollDown, scrollPrimed)
            if (system != case["system"]!!.jsonPrimitive.content) failures += "$name: system text\n${diff(case["system"]!!.jsonPrimitive.content, system)}"

            val user = prompts.userText(request)
            if (user != case["user"]!!.jsonPrimitive.content) failures += "$name: user text\n${diff(case["user"]!!.jsonPrimitive.content, user)}"

            val schema = prompts.planSchema(request.caps, request.executor, scenario, canPoint)
            if (schema != case["schema"]) failures += "$name: schema\n want ${case["schema"]}\n got  $schema"
        }
        if (failures.isNotEmpty()) fail("${failures.size} prompt cases differ from the service:\n" + failures.joinToString("\n\n"))
    }

    @Test
    fun theClampMatchesTheServiceRuleForRule() {
        val cases = golden["clamp"]!!.jsonArray
        val reqId = golden["req_id"]!!.jsonPrimitive.content
        val failures = mutableListOf<String>()
        for (element in cases) {
            val case = element.jsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val capsJson = case["caps"]?.takeIf { it !is JsonNull }
            val result = clamp.clamp(
                raw = case["raw"]!!.jsonObject,
                reqId = reqId,
                executor = case["executor"]!!.jsonPrimitive.content,
                step = case["step"]!!.jsonPrimitive.int,
                caps = capsJson?.let { CapsReport.parse(it, parts) },
                frameId = case["frame_id"]!!.jsonPrimitive.content,
                withholdPointer = case["withhold_pointer"]!!.jsonPrimitive.boolean,
                canPoint = case["can_point"]!!.jsonPrimitive.boolean,
            )
            if (result.plan != case["plan"]) failures += "$name: plan\n want ${case["plan"]}\n got  ${result.plan}"
            val wantDropped = case["dropped"]!!.jsonArray.map { it.jsonPrimitive.content }
            if (result.dropped != wantDropped) failures += "$name: dropped\n want $wantDropped\n got  ${result.dropped}"
        }
        if (failures.isNotEmpty()) fail("${failures.size} clamp cases differ from the service:\n" + failures.joinToString("\n\n"))
    }

    @Test
    fun extractionMatchesTheService() {
        for (element in golden["extract"]!!.jsonArray) {
            val case = element.jsonObject
            val text = case["text"]!!.jsonPrimitive.content
            val wantError = case["error"]?.jsonPrimitive?.boolean == true
            val got: JsonElement? = try {
                PlanClamp.extractJsonObject(text)
            } catch (e: UnparseablePlan) {
                null
            }
            if (wantError) {
                assertEquals("expected an error for: $text", null, got)
            } else {
                assertEquals("extracting: $text", case["object"] as JsonObject, got)
            }
        }
    }

    private fun diff(want: String, got: String): String {
        val i = want.zip(got).indexOfFirst { (a, b) -> a != b }.let { if (it < 0) minOf(want.length, got.length) else it }
        val from = (i - 60).coerceAtLeast(0)
        return " first difference at $i\n want …${want.substring(from, minOf(want.length, i + 80))}…\n got  …${got.substring(from, minOf(got.length, i + 80))}…"
    }

    /**
     * The property behind two of 2026-10-05's bugs, not their instances: an action
     * line must never name an action its own ACTIONS block does not offer (pilotator
     * 7ab7574 offered `point` with no `click`; 54faeae's first click line named
     * `point` to relative-only tentacles). Every capability shape × every build gate
     * × with and without the keyboard-first policy.
     */
    @Test
    fun noActionLineNamesAnActionItsBlockDoesNotOffer() {
        val vectors = Json.parseToJsonElement(serviceFixture("capability_vectors.json").readText()).jsonObject["vectors"]!!.jsonArray
        val names = parts.actionSpecs.map { it.name }
        val builds = listOf(null, "0.4.2", "0.4.3", "0.4.4", "0.4.5", "0.4.6")
        val failures = mutableListOf<String>()
        var blocks = 0
        for (v in vectors) {
            val vector = v.jsonObject
            if (vector["executor"]?.jsonPrimitive?.content == "human") continue
            val caps = vector["caps"]?.takeIf { it !is JsonNull }?.let { CapsReport.parse(it, parts) } ?: CapsReport.full(parts)
            for (build in builds) for (withhold in listOf(false, true)) {
                val canPoint = parts.canPoint(build)
                val allowed = prompts.actionsFor(caps, "hid", withhold, canPoint).toSet()
                val scenario = if (withhold) LocalScenario("keyboard-first screen", true) else null
                val system = prompts.systemText(caps, "hid", scenario, parts.modifierTap(build), canPoint, parts.scrollDown(build), parts.scrollPrimed(build))
                val lines = system.lines().filter { it.trimStart().startsWith("{\"t\":") }
                blocks++
                for (line in lines) for (name in names) {
                    if (line.contains("\"$name\"") && name !in allowed) {
                        failures += "${vector["name"]!!.jsonPrimitive.content} / build $build / withhold $withhold: " +
                            "a line names \"$name\", which is not offered: ${line.trim().take(90)}"
                    }
                }
            }
        }
        assertTrue("checked no blocks", blocks >= 20)
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
