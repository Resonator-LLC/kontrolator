//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PlanClamp.kt
//
//  What the model said → what the phone may run. A port of
//  schema.extract_json_object, clamp_plan and confirmed_value.
//
//  This is the barrier behind the schema: a model can ignore a schema, so
//  every plan is bounded here — the allow-set the far end and the screen
//  permit, the caps on every value, `done` derived rather than taken — and
//  everything removed is named in `dropped` so the next step can be told.
//  The drop reasons are the service's words, character for character, because
//  the model reads them back.

package am.resonator.kontrolator.core.pilotator.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class UnparseablePlan(message: String) : IllegalArgumentException(message)

class PlanClamp(private val parts: PlannerParts, private val prompts: Prompts = Prompts(parts)) {

    data class Result(val plan: JsonObject, val dropped: List<String>)

    fun clamp(
        raw: JsonObject,
        reqId: String,
        executor: String = "hid",
        step: Int = 0,
        caps: CapsReport? = null,
        frameId: String = "",
        withholdPointer: Boolean = false,
        /** This build can run a modifier-only key action (PlannerParts.modifierTap). */
        modifierTap: Boolean = false,
        /** This build can run an absolute `point` (PlannerParts.canPoint). */
        canPoint: Boolean = false,
    ): Result {
        val dropped = mutableListOf<String>()
        val out = mutableListOf<JsonObject>()
        val human = executor == "human"
        var doCount = 0
        val allowed = prompts.actionsFor(caps ?: CapsReport.full(parts), executor, withholdPointer, canPoint).toSet()

        for ((index, a) in iterableActions(raw["actions"]).withIndex()) {
            if (out.size >= parts.maxActions) {
                dropped += "action $index: over the ${parts.maxActions}-action cap"
                break
            }
            if (a !is JsonObject) {
                dropped += "action $index: not an object"
                continue
            }
            val t = Py.str(a["t"] ?: JsonPrimitive("")).lowercase()
            if (human && t in PlannerParts.HID_ACTIONS) {
                dropped += "action $index: $t is a HID action; the human executor cannot run it"
                continue
            }
            if (t in PlannerParts.HID_ACTIONS && t !in allowed) {
                val role = prompts.roleFor(t)
                if (withholdPointer && role in PlannerParts.WITHHELD_BY_POLICY) {
                    // schema.clamp_plan: on a screen that offered point + click only the
                    // NUDGE was refused, and its reason is the start it cannot know.
                    dropped += if (caps != null && prompts.aiming(caps, canPoint)) {
                        "action $index: $t is withheld — a nudge starts from a cursor position you cannot see; " +
                            "aim with point and click instead"
                    } else {
                        "action $index: $t is withheld — this screen is driven with the keyboard"
                    }
                    continue
                }
                val state = if (caps != null && role != null) caps.state(role) else "absent"
                if (t == "point" && !canPoint && state == "forwards") {
                    // The tentacle CAN aim; this build cannot ask it to — say which half refused.
                    dropped += "action $index: point needs kontrolator ${parts.pointSince.joinToString(".")} or later; " +
                        "this build cannot send one, so it was not sent — use the keyboard, or ask the person to click"
                    continue
                }
                dropped += "action $index: $t needs $role, which this tentacle reports as $state"
                continue
            }
            when (t) {
                "do" -> {
                    if (!human) {
                        dropped += "action $index: 'do' needs the human executor"
                        continue
                    }
                    val text = Py.strip(Py.str(a["text"] ?: JsonPrimitive("")))
                    if (text.isEmpty()) {
                        dropped += "action $index: empty do"
                        continue
                    }
                    if (doCount >= parts.maxDoPerStep) {
                        dropped += "action $index: over the ${parts.maxDoPerStep}-instruction cap for one step"
                        continue
                    }
                    doCount++
                    val expect = Py.strip(Py.str(Py.or(a["expect"] ?: JsonPrimitive(""), JsonPrimitive(""))))
                    out += buildJsonObject {
                        put("t", "do")
                        put("text", Py.take(text, parts.maxDoText))
                        if (expect.isNotEmpty()) put("expect", Py.take(expect, parts.maxExpect))
                    }
                }
                "say" -> {
                    val text = Py.take(Py.str(a["text"] ?: JsonPrimitive("")), parts.maxSay)
                    if (text.isNotEmpty()) out += buildJsonObject { put("t", "say"); put("text", text) }
                }
                "type" -> {
                    var text = Py.str(a["text"] ?: JsonPrimitive(""))
                    if (text.isEmpty()) {
                        dropped += "action $index: empty type"
                        continue
                    }
                    if (Py.len(text) > parts.maxTypeChars) {
                        dropped += "action $index: type truncated to ${parts.maxTypeChars} chars"
                        text = Py.take(text, parts.maxTypeChars)
                    }
                    out += buildJsonObject { put("t", "type"); put("text", text) }
                }
                "key" -> {
                    // Mirrors pilotator schema.py (2026-10-02): the name may arrive in
                    // `text` (llama4-maverick), as one combo string ("GUI+A"), or as a
                    // glyph a keyboard reaches with SHIFT ("PLUS"); a drop names the
                    // fields the model actually sent.
                    val keyField = a["key"]
                    val named: JsonElement = if (keyField != null && keyField !is JsonNull && Py.str(keyField) != "") keyField
                        else a["text"] ?: JsonPrimitive("")
                    val namedStr = Py.str(named)
                    var key = canonicalKey(namedStr)
                    var mods = canonicalModifiers(a["mods"])
                    if (key == null && mods != null) {
                        val base = SHIFTED_KEYS[Py.strip(namedStr).uppercase()]
                        if (base != null) {
                            key = base
                            if ("SHIFT" !in mods) mods = mods + "SHIFT"
                        }
                    }
                    if (key == null && mods.isNullOrEmpty()) {
                        splitCombo(namedStr)?.let { (k, m) -> key = k; mods = m }
                    }
                    // A modifier on its own IS a keystroke (a lone GUI tap opens GNOME's
                    // overview) — but only a build at MODIFIER_TAP_SINCE can send the
                    // key-less shape, so an older one gets a refusal naming the build.
                    val lone = parts.modifierAliases[Py.strip(namedStr).uppercase()]?.let { listOf(it) }
                    if (key == null && (lone != null || (Py.strip(namedStr).isEmpty() && !mods.isNullOrEmpty()))) {
                        val want = (lone ?: emptyList()).toMutableList()
                        for (m in mods.orEmpty()) if (m !in want) want += m
                        if (modifierTap) {
                            out += buildJsonObject {
                                put("t", "key")
                                put("mods", JsonArray(want.map { JsonPrimitive(it) }))
                            }
                        } else {
                            dropped += "action $index: a lone modifier ${want.joinToString("+")} needs kontrolator " +
                                "0.4.3 or later; this build cannot send one, so it was not sent — " +
                                "use a shortcut that includes a non-modifier key"
                        }
                        continue
                    }
                    if (key == null || mods == null) {
                        val fields = a.keys.filter { it != "t" }.sorted().joinToString(",").ifEmpty { "none" }
                        dropped += "action $index: unknown key/modifier ${Py.repr(named)} ${Py.repr(a["mods"])} (fields sent: $fields)"
                        continue
                    }
                    out += buildJsonObject {
                        put("t", "key")
                        put("key", key!!)
                        put("mods", JsonArray(mods!!.map { JsonPrimitive(it) }))
                    }
                }
                "point" -> {
                    // FRACTIONS of the screen's active area, clamped to 0..1. The
                    // finiteness check is load-bearing: NaN survives a clamp unchanged.
                    val x = Py.float(a["x"])
                    val y = if (x == null) null else Py.float(a["y"])
                    if (x == null || y == null) {
                        dropped += "action $index: point needs numeric x and y as fractions 0..1" +
                            " (got x=${Py.repr(a["x"])} y=${Py.repr(a["y"])})"
                        continue
                    }
                    if (!x.isFinite() || !y.isFinite()) {
                        dropped += "action $index: point x/y must be finite numbers, not ${Py.reprFloat(x)}/${Py.reprFloat(y)}"
                        continue
                    }
                    out += buildJsonObject {
                        put("t", "point")
                        put("x", Py.floatLiteral(Py.min(1.0, Py.max(0.0, x))))
                        put("y", Py.floatLiteral(Py.min(1.0, Py.max(0.0, y))))
                    }
                }
                "wait" -> {
                    val ms = Py.int(a["ms"] ?: JsonPrimitive(0))
                    if (ms == null) {
                        dropped += "action $index: bad wait"
                        continue
                    }
                    out += buildJsonObject { put("t", "wait"); put("ms", ms.coerceIn(0, parts.maxWaitMs.toLong())) }
                }
                "click" -> {
                    val button = Py.str(a["button"] ?: JsonPrimitive("left")).lowercase()
                    if (button !in parts.buttons) {
                        dropped += "action $index: unknown button ${Py.reprString(button)}"
                        continue
                    }
                    out += buildJsonObject { put("t", "click"); put("button", button) }
                }
                "move" -> {
                    val dx = Py.int(a["dx"] ?: JsonPrimitive(0))
                    val dy = if (dx == null) null else Py.int(a["dy"] ?: JsonPrimitive(0))
                    if (dx == null || dy == null) {
                        dropped += "action $index: bad move"
                        continue
                    }
                    val m = parts.maxMove.toLong()
                    val cx = dx.coerceIn(-m, m)
                    val cy = dy.coerceIn(-m, m)
                    if (cx != 0L || cy != 0L) out += buildJsonObject { put("t", "move"); put("dx", cx); put("dy", cy) }
                }
                "scroll" -> {
                    val dy = Py.int(a["dy"] ?: JsonPrimitive(0))
                    if (dy == null) {
                        dropped += "action $index: bad scroll"
                        continue
                    }
                    val m = parts.maxScroll.toLong()
                    val cy = dy.coerceIn(-m, m)
                    if (cy != 0L) out += buildJsonObject { put("t", "scroll"); put("dy", cy) }
                }
                else -> dropped += "action $index: unknown action type ${Py.reprString(t)}"
            }
        }

        var risk = Py.str(raw["risk"] ?: JsonPrimitive("low")).lowercase()
        if (risk != "low" && risk != "high") risk = "high"
        var say = Py.take(Py.str(raw["say"] ?: JsonPrimitive("")), parts.maxSay)
        if (say.isEmpty() && out.isEmpty()) say = "I could not work out what to do from that screen."
        val confirmed = if (step <= 0) null else (confirmedValue(raw["confirmed"]) ?: "unknown")

        var expect = Py.take(Py.strip(Py.str(Py.or(raw["expect"] ?: JsonPrimitive(""), JsonPrimitive("")))), parts.maxExpect)
        if (expect.isEmpty()) {
            out.lastOrNull { (it["t"] as? JsonPrimitive)?.content == "do" && it["expect"] != null }
                ?.let { expect = (it["expect"] as JsonPrimitive).content }
        }

        val rawDone = Py.truthy(raw["done"])
        val done = rawDone && (step <= 0 || confirmed == "yes")
        if (rawDone && !done) {
            dropped += "done: the model claimed done with confirmed=${confirmed?.let { Py.reprString(it) } ?: "None"}; not honoured"
        }

        val plan = buildJsonObject {
            put("v", parts.version)
            put("req_id", reqId)
            put("observe", Py.take(Py.str(raw["observe"] ?: JsonPrimitive("")), parts.maxObserve))
            put("think", Py.take(Py.str(raw["think"] ?: JsonPrimitive("")), parts.maxObserve))
            put("say", say)
            put("done", done)
            put("risk", risk)
            put("actions", JsonArray(out))
            put("confirmed", confirmed?.let { JsonPrimitive(it) } ?: JsonNull)
            put("expect", expect)
            if (dropped.isNotEmpty()) {
                put("dropped", buildJsonArray {
                    dropped.take(parts.maxDropped).forEach { add(JsonPrimitive(Py.take(it, parts.maxDroppedChars))) }
                })
            }
            if (frameId.isNotEmpty()) put("frame_id", frameId)
            // The machine the model says it is looking at, as a match token, or absent.
            val platform = token(raw["platform"])
            if (platform.isNotEmpty()) put("platform", platform)
        }
        return Result(plan, dropped)
    }

    /** `for a in raw.get("actions") or []` — a string iterates its characters, an object its keys. */
    private fun iterableActions(value: JsonElement?): List<JsonElement> = when {
        !Py.truthy(value) -> emptyList()
        value is JsonArray -> value
        value is JsonObject -> value.keys.map { JsonPrimitive(it) }
        value is JsonPrimitive && value.isString -> value.content.map { JsonPrimitive(it.toString()) }
        else -> emptyList()
    }

    fun canonicalKey(name: String): String? {
        var n = Py.strip(name).uppercase().replace(' ', '_').replace('-', '_')
        n = parts.keyAliases[n] ?: n
        if (n.length == 1 && n[0].isDigit()) {
            n = listOf("ZERO", "ONE", "TWO", "THREE", "FOUR", "FIVE", "SIX", "SEVEN", "EIGHT", "NINE")[n[0] - '0']
        }
        return n.takeIf { it in parts.keys }
    }

    /** Null when any modifier is unknown; duplicates collapse, order kept. */
    /** schema.split_combo: "SUPER+A" -> ("A", ["GUI"]); null when it is not a combo at all. */
    fun splitCombo(raw0: String): Pair<String, List<String>>? {
        val raw = Py.strip(raw0)
        if ('+' !in raw) return null
        val pieces = raw.split('+').filter { Py.strip(it).isNotEmpty() }.toMutableList()
        if (raw.endsWith("+") && pieces.isNotEmpty()) pieces += "PLUS"
        if (pieces.size < 2) return null
        var mods = canonicalModifiers(JsonArray(pieces.dropLast(1).map { JsonPrimitive(it) }))
        if (mods.isNullOrEmpty()) return null
        val tail = pieces.last()
        var key = canonicalKey(tail)
        if (key == null) {
            key = SHIFTED_KEYS[Py.strip(tail).uppercase()] ?: return null
            if ("SHIFT" !in mods) mods = mods + "SHIFT"
        }
        return key to mods
    }

    fun canonicalModifiers(mods: JsonElement?): List<String>? {
        val out = mutableListOf<String>()
        val items: List<JsonElement> = when {
            !Py.truthy(mods) -> emptyList()
            mods is JsonArray -> mods
            mods is JsonObject -> mods.keys.map { JsonPrimitive(it) }
            mods is JsonPrimitive && mods.isString -> mods.content.map { JsonPrimitive(it.toString()) }
            else -> return null
        }
        for (m in items) {
            val c = parts.modifierAliases[Py.strip(Py.str(m)).uppercase()] ?: return null
            if (c !in out) out += c
        }
        return out
    }

    companion object {
        private val TOKEN = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")

        /** skills.token: a wire value as a match token, or "" — never an error. */
        fun token(raw: JsonElement?): String {
            if (raw !is JsonPrimitive || !raw.isString) return ""
            val value = Py.strip(raw.content).lowercase(java.util.Locale.ROOT)
            return if (TOKEN.matches(value)) value else ""
        }

        /** schema.SHIFTED_KEYS: glyphs a US keyboard reaches with SHIFT, by their base key. */
        val SHIFTED_KEYS = mapOf("PLUS" to "EQUAL", "UNDERSCORE" to "MINUS")

        /** schema.confirmed_value: "yes" | "no" | "unknown", or null for none. */
        fun confirmedValue(raw: JsonElement?): String? {
            if (raw == null || raw is JsonNull) return null
            if (raw is JsonPrimitive && !raw.isString && raw.booleanOrNull != null) return if (raw.booleanOrNull!!) "yes" else "no"
            return when (Py.strip(Py.str(raw)).lowercase()) {
                "yes", "true", "1" -> "yes"
                "no", "false", "0" -> "no"
                "", "null", "none" -> null
                else -> "unknown"
            }
        }

        private val FENCE = Regex("^```(?:json)?\\s*|\\s*```$", RegexOption.DOT_MATCHES_ALL)

        /** schema.extract_json_object: the first balanced {...}, fences and prose tolerated. */
        fun extractJsonObject(input: String): JsonObject {
            var text = input.trim { it.isWhitespace() }
            if (text.startsWith("```")) text = FENCE.replace(text, "")
            val start = text.indexOf('{')
            if (start < 0) throw UnparseablePlan("no JSON object in the model output")
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until text.length) {
                val ch = text[i]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val parsed = try {
                                Json.parseToJsonElement(text.substring(start, i + 1))
                            } catch (e: Exception) {
                                throw UnparseablePlan("model output is not valid JSON: ${e.message}")
                            }
                            return parsed as? JsonObject ?: throw UnparseablePlan("model output is not a JSON object")
                        }
                    }
                }
            }
            throw UnparseablePlan("unbalanced JSON object in the model output")
        }
    }
}
