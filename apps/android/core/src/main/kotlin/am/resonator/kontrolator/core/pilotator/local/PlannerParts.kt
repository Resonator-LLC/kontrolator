//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PlannerParts.kt
//
//  The planner's fixed words and tables, as exported by the service.
//
//  Nothing in here is typed by hand: pilotator/export_golden.py writes
//  planner_parts.json from the Python planner itself, the app ships that file
//  as an asset, and the tests read the copy in pilotator/testdata. A phone that
//  plans on its own therefore sends the model the same prompt the service would.

package am.resonator.kontrolator.core.pilotator.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

class PlannerParts(val root: JsonObject) {

    data class ActionSpec(val name: String, val line: String, val needs: String?)

    private fun text(key: String): String = root[key]!!.jsonPrimitive.content

    val version: Int = root["version"]!!.jsonPrimitive.int
    val systemHead = text("system_head")
    /** planner.SYSTEM_KEYS_HEAD — the modifier sentence follows it, per build. */
    val systemKeys = text("system_keys")
    /** planner.mod_rule(True) / mod_rule(False), each ending in the RULES heading. */
    val modRuleTap = text("mod_rule_tap")
    val modRuleNoTap = text("mod_rule_no_tap")
    /** schema.MODIFIER_TAP_SINCE / POINT_SINCE: the builds that may receive those shapes. */
    val modifierTapSince: List<Int> = root["modifier_tap_since"]!!.jsonArray.map { it.jsonPrimitive.int }
    val pointSince: List<Int> = root["point_since"]!!.jsonArray.map { it.jsonPrimitive.int }
    /** schema.SCROLL_FIXED_SINCE: the build that paces the wheel one notch per report and reads dy > 0 as down. */
    /** schema.SCROLL_DOWN_SINCE: from this build a positive `dy` shows content further down. */
    val scrollDownSince: List<Int> = root["scroll_down_since"]!!.jsonArray.map { it.jsonPrimitive.int }
    /** schema.SCROLL_PRIMED_SINCE: from this build the app primes the wheel, so the first scroll lands. */
    val scrollPrimedSince: List<Int> = root["scroll_primed_since"]!!.jsonArray.map { it.jsonPrimitive.int }
    /** capabilities.SCROLL_LINE_UNPACED / SCROLL_LINE_PACED: the one action line whose text depends on the build. */
    /** The three finished wheel lines (capabilities.SCROLL_LINE_*), composed by the service, never here. */
    val scrollLineUpRetry: String = root["scroll_line_up_retry"]!!.jsonPrimitive.content
    val scrollLineDownRetry: String = root["scroll_line_down_retry"]!!.jsonPrimitive.content
    val scrollLineDownPrimed: String = root["scroll_line_down_primed"]!!.jsonPrimitive.content
    /**
     * capabilities.CLICK_LINE_PLAIN / CLICK_LINE_AIMED: the double-click sentence,
     * chosen by `aiming` — only the aimed variant may name `point`, or a relative-only
     * tentacle is told to use an action it was not offered.
     */
    val clickLinePlain: String = root["click_line_plain"]!!.jsonPrimitive.content
    val clickLineAimed: String = root["click_line_aimed"]!!.jsonPrimitive.content
    val systemRules = text("system_rules")
    val humanSystem = text("human_system")
    val humanPlanSchema: JsonObject = root["human_plan_schema"]!!.jsonObject
    val actionSpecs: List<ActionSpec> = root["action_specs"]!!.jsonArray.map {
        val o = it.jsonObject
        ActionSpec(o["name"]!!.jsonPrimitive.content, o["line"]!!.jsonPrimitive.content, o["needs"]!!.jsonPrimitive.contentOrNull)
    }
    val actionProperties: JsonObject = root["action_properties"]!!.jsonObject
    val humanActions: List<String> = root["human_actions"]!!.jsonArray.map { it.jsonPrimitive.content }
    val roles: List<String> = root["roles"]!!.jsonArray.map { it.jsonPrimitive.content }
    val keys: Set<String> = root["keys"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
    val keyAliases: Map<String, String> = root["key_aliases"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
    val modifierAliases: Map<String, String> = root["modifier_aliases"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
    val buttons: List<String> = root["buttons"]!!.jsonArray.map { it.jsonPrimitive.content }
    val confirmed: List<String> = root["confirmed"]!!.jsonArray.map { it.jsonPrimitive.content }

    val pointerAimed = text("pointer_aimed")
    val pointerAimedWithheld = text("pointer_aimed_withheld")
    val pointerWithheld = text("pointer_withheld")
    val pointerAbsent = text("pointer_absent")
    val pointerForwards = text("pointer_forwards")
    val pointerDegradedSuffix = text("pointer_degraded_suffix")
    val pointerDegradedDefaultNote = text("pointer_degraded_default_note")
    val provenanceDeclared = text("provenance_declared")
    val provenanceDerived = text("provenance_derived")

    private val limits = root["limits"]!!.jsonObject
    private fun limit(key: String): Int = limits[key]!!.jsonPrimitive.int
    val maxActions = limit("max_actions")
    val maxTypeChars = limit("max_type_chars")
    val maxWaitMs = limit("max_wait_ms")
    val maxMove = limit("max_move")
    val maxScroll = limit("max_scroll")
    val maxSay = limit("max_say")
    val maxHistory = limit("max_history")
    val maxInstruction = limit("max_instruction")
    val maxObserve = limit("max_observe")
    val maxSteps = limit("max_steps")
    val maxDoPerStep = limit("max_do_per_step")
    val maxDoText = limit("max_do_text")
    val maxExpect = limit("max_expect")
    val maxDropped = limit("max_dropped")
    val maxDroppedChars = limit("max_dropped_chars")
    val maxNote = limit("max_note")
    val maxGuidance = limit("max_guidance")

    /** Whether this app build may receive a modifier-only key action (schema.MODIFIER_TAP_SINCE). */
    fun modifierTap(appVersion: String?): Boolean = atLeast(appVersion, modifierTapSince)

    /** Whether this app build may receive an absolute `point` (schema.POINT_SINCE). */
    fun canPoint(appVersion: String?): Boolean = atLeast(appVersion, pointSince)

    fun scrollDown(appVersion: String?): Boolean = atLeast(appVersion, scrollDownSince)
    fun scrollPrimed(appVersion: String?): Boolean = atLeast(appVersion, scrollPrimedSince)

    companion object {
        fun parse(json: String): PlannerParts = PlannerParts(Json.parseToJsonElement(json).jsonObject)

        /**
         * schema.at_least: is this app_version at or above [floor]? Unknown or
         * unparseable means NO — a capability is granted on evidence, never on
         * the absence of it. "v0.4.4", "0.4.4-debug" and "0.4" (→ 0.4.0) parse;
         * the first piece without a digit ends the version.
         */
        fun atLeast(version: String?, floor: List<Int>): Boolean {
            if (version == null || Py.strip(version).isEmpty()) return false
            val pieces = mutableListOf<java.math.BigInteger>()
            for (piece in Py.strip(version).trimStart('v', 'V').split('.')) {
                val digits = piece.filter { Character.digit(it, 10) >= 0 }
                if (digits.isEmpty()) break
                pieces += digits.map { Character.digit(it, 10) }.fold(java.math.BigInteger.ZERO) { acc, d ->
                    acc * java.math.BigInteger.TEN + java.math.BigInteger.valueOf(d.toLong())
                }
            }
            if (pieces.isEmpty()) return false
            // tuple(parts + [0] * len(floor))[:len(floor)] >= floor — lexicographic.
            val padded = (pieces + List(floor.size) { java.math.BigInteger.ZERO }).take(floor.size)
            for ((have, want) in padded.zip(floor)) {
                val c = have.compareTo(java.math.BigInteger.valueOf(want.toLong()))
                if (c != 0) return c > 0
            }
            return true
        }

        val POINTER_ROLES = listOf("pointer.relative", "pointer.absolute")
        /** capabilities.WITHHELD_BY_POLICY: a keyboard-first screen withholds ESTIMATED pointing only. */
        val WITHHELD_BY_POLICY = listOf("pointer.relative")
        /** capabilities.AIMED_DESPITE_POLICY: a press or notch at a spot just aimed at is not estimated. */
        val AIMED_DESPITE_POLICY = listOf("click", "scroll")
        /** capabilities.ALSO_FORWARDED_BY: a button press and a wheel notch travel on the absolute report too. */
        val ALSO_FORWARDED_BY = mapOf("click" to "pointer.absolute", "scroll" to "pointer.absolute")
        /** schema.HID_ACTIONS — `point` must be here, or the allow-set check skips it silently. */
        val HID_ACTIONS = listOf("type", "key", "point", "click", "move", "scroll")
        val SOURCES = listOf("derived", "declared")
        val STATES = listOf("forwards", "degraded", "absent")
        val MODES = listOf("snap", "handsfree")
        val EXECUTORS = listOf("hid", "human")
        const val CAPS_VERSION = 1L
    }
}
