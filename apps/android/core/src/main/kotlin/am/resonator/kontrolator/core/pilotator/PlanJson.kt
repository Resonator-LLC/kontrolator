//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PlanJson.kt
//
//  The wire shape of the `pilotator` modulation (pilotator/schema.py is the
//  other half): the request the phone builds, and the plan it parses.
//  Parsing is strict on the vocabulary — an unknown key or action type is
//  an error naming the index, never a silent skip — because the runner
//  will drive a real machine with whatever gets through.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.CH9329
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

object PlanJson {

    const val VERSION = 1

    // Caps mirror schema.py; the runner clamps again defensively.
    const val MAX_ACTIONS = 40
    const val MAX_TYPE_CHARS = 500
    const val MAX_WAIT_MILLIS = 5_000L
    const val MAX_MOVE = 300
    const val MAX_SCROLL = 50
    const val MAX_HISTORY = 10
    /** Steps a single goal may take before the phone stops and asks. Mirrors schema.MAX_STEPS. */
    const val MAX_STEPS = 15

    /** Drop reasons carried back to the model. Mirrors schema.MAX_DROPPED / MAX_DROPPED_CHARS. */
    const val MAX_DROPPED = 6
    const val MAX_DROPPED_CHARS = 200

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val keyAliases = mapOf(
        "RETURN" to "ENTER", "ESC" to "ESCAPE", "DEL" to "FORWARD_DELETE", "DELETE" to "FORWARD_DELETE",
        "BKSP" to "BACKSPACE", "UP" to "UP_ARROW", "DOWN" to "DOWN_ARROW", "LEFT" to "LEFT_ARROW",
        "RIGHT" to "RIGHT_ARROW", "PGUP" to "PAGE_UP", "PGDN" to "PAGE_DOWN", "PAGEUP" to "PAGE_UP",
        "PAGEDOWN" to "PAGE_DOWN", "CAPSLOCK" to "CAPS_LOCK", "PRINTSCREEN" to "PRINT_SCREEN",
        "SPACEBAR" to "SPACE",
    )
    private val digits = listOf("ZERO", "ONE", "TWO", "THREE", "FOUR", "FIVE", "SIX", "SEVEN", "EIGHT", "NINE")

    private val modifierAliases = mapOf(
        "CTRL" to CH9329.Modifiers.LEFT_CONTROL, "CONTROL" to CH9329.Modifiers.LEFT_CONTROL,
        "SHIFT" to CH9329.Modifiers.LEFT_SHIFT,
        "ALT" to CH9329.Modifiers.LEFT_ALT, "OPTION" to CH9329.Modifiers.LEFT_ALT, "OPT" to CH9329.Modifiers.LEFT_ALT,
        "GUI" to CH9329.Modifiers.LEFT_GUI, "CMD" to CH9329.Modifiers.LEFT_GUI, "COMMAND" to CH9329.Modifiers.LEFT_GUI,
        "WIN" to CH9329.Modifiers.LEFT_GUI, "WINDOWS" to CH9329.Modifiers.LEFT_GUI, "META" to CH9329.Modifiers.LEFT_GUI,
        "SUPER" to CH9329.Modifiers.LEFT_GUI,
    )

    fun keyFor(name: String): CH9329.Key? {
        var n = name.trim().uppercase().replace(' ', '_').replace('-', '_')
        n = keyAliases[n] ?: n
        if (n.length == 1 && n[0].isDigit()) n = digits[n[0] - '0']
        return CH9329.Key.entries.firstOrNull { it.name == n }
    }

    fun modifiersFor(names: List<String>): Int? {
        var bits = 0
        for (name in names) {
            val bit = modifierAliases[name.trim().uppercase()] ?: return null
            bits = bits or bit
        }
        return bits
    }

    fun modifierNames(bits: Int): List<String> = buildList {
        if (bits and CH9329.Modifiers.LEFT_CONTROL != 0) add("CTRL")
        if (bits and CH9329.Modifiers.LEFT_SHIFT != 0) add("SHIFT")
        if (bits and CH9329.Modifiers.LEFT_ALT != 0) add("ALT")
        if (bits and CH9329.Modifiers.LEFT_GUI != 0) add("GUI")
    }

    fun buttonFor(name: String): Int? = when (name.trim().lowercase()) {
        "left" -> CH9329.MouseButtons.LEFT
        "right" -> CH9329.MouseButtons.RIGHT
        "middle" -> CH9329.MouseButtons.MIDDLE
        else -> null
    }

    fun buttonName(button: Int): String = when (button) {
        CH9329.MouseButtons.RIGHT -> "right"
        CH9329.MouseButtons.MIDDLE -> "middle"
        else -> "left"
    }

    // MARK: Request

    enum class Mode(val wire: String) { SNAP("snap"), HANDS_FREE("handsfree") }

    /** params[0] of an `act` call. */
    fun request(
        reqId: String,
        mode: Mode,
        instruction: String,
        history: List<Exchange>,
        imageWidth: Int,
        imageHeight: Int,
        imageBytes: Int,
        osHint: String = "unknown",
        /** 0 for a fresh goal; N when the screen shows the result of step N-1. */
        step: Int = 0,
        /**
         * What the far end reports it can do (Addendum H). The service builds
         * the model's action list from this, so a bridge that cannot move a
         * pointer produces a prompt with no pointer in it.
         */
        caps: Capabilities = Capabilities.unknown(),
        /** Which photograph this request carries, echoed back in the plan. */
        frameId: String = "",
        /** Set when this photo looks the same as the one after step N. */
        unchangedSinceStep: Int? = null,
        /** What the service discarded from the previous step's plan, echoed back. */
        previousDropped: List<String> = emptyList(),
        /**
         * The calling build ("0.4.0"): the service picks the system prompt it
         * adds by this string, an unknown one falls back to the app default.
         * Blank = not sent (the service treats it as no version).
         */
        appVersion: String = "",
        /**
         * The hosted model the person chose (a `models` row id). Blank = not
         * sent, and the service picks; an id it cannot serve falls back the same.
         */
        model: String = "",
    ): String = buildJsonObject {
        put("v", VERSION)
        if (appVersion.isNotBlank()) put("app_version", appVersion.trim())
        if (model.isNotBlank()) put("model", model.trim())
        put("req_id", reqId)
        put("mode", mode.wire)
        put("instruction", instruction)
        put("step", step.coerceIn(0, MAX_STEPS))
        put("history", buildJsonArray {
            for (exchange in history.takeLast(MAX_HISTORY)) {
                add(buildJsonObject {
                    put("instruction", exchange.instruction)
                    put("observe", exchange.observe)
                    put("say", exchange.say)
                    put("actions_summary", exchange.actionsSummary)
                    if (exchange.expect.isNotBlank()) put("expect", exchange.expect)
                    exchange.confirmed?.let { put("confirmed", it.wire) }
                    exchange.changed?.let { put("changed", it) }
                })
            }
        })
        put("target", buildJsonObject {
            put("os_hint", osHint)
            put("layout", "us")
        })
        put("caps", buildJsonObject {
            // `mouse` was a hardcoded "rel-only" here until 2026-09-12, which
            // is how the planner came to be told a Flipper had a pointer. It
            // is now a projection of one role: one truth, two consumers.
            put("mouse", caps.mouseWire)
            put("keys", buildJsonArray { CH9329.Key.entries.forEach { add(JsonPrimitive(it.name)) } })
            put("modifiers", buildJsonArray { listOf("CTRL", "SHIFT", "ALT", "GUI").forEach { add(JsonPrimitive(it)) } })
            if (caps.present) {
                put("h", caps.version)
                put("source", caps.source.wire)
                put("impl", caps.impl)
                put("roles", buildJsonObject {
                    for ((role, state) in caps.roles) {
                        put(role.wire, buildJsonObject {
                            put("state", state.wire)
                            val note = caps.note(role)
                            if (note.isNotBlank()) put("note", note.take(Capabilities.MAX_NOTE))
                        })
                    }
                })
            }
        })
        put("image", buildJsonObject {
            put("w", imageWidth)
            put("h", imageHeight)
            put("bytes", imageBytes)
            if (frameId.isNotBlank()) put("frame_id", frameId)
            unchangedSinceStep?.let { put("unchanged_since_step", it) }
            if (previousDropped.isNotEmpty()) {
                put("previous_dropped", buildJsonArray {
                    previousDropped.take(MAX_DROPPED).forEach { add(JsonPrimitive(it.take(MAX_DROPPED_CHARS))) }
                })
            }
        })
    }.toString()

    // MARK: Plan

    class PlanFormatException(message: String) : IllegalArgumentException(message)

    fun parse(text: String): Plan {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            throw PlanFormatException("plan is not a JSON object: ${e.message}")
        }
        val version = root["v"]?.jsonPrimitive?.intOrNull
        if (version != null && version != VERSION) throw PlanFormatException("plan version $version; this app speaks v$VERSION")

        val actions = mutableListOf<Action>()
        (root["actions"] as? JsonArray ?: JsonArray(emptyList())).forEachIndexed { index, element ->
            if (actions.size >= MAX_ACTIONS) return@forEachIndexed
            val obj = element as? JsonObject ?: throw PlanFormatException("action $index is not an object")
            actions.add(parseAction(index, obj))
        }
        val risk = when (root["risk"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "low" -> Risk.LOW
            "high" -> Risk.HIGH
            null -> Risk.LOW
            // An unparseable risk is not a low one.
            else -> Risk.HIGH
        }
        return Plan(
            reqId = root["req_id"]?.jsonPrimitive?.contentOrNull ?: "",
            say = root["say"]?.jsonPrimitive?.contentOrNull ?: "",
            done = root["done"]?.jsonPrimitive?.booleanOrNull ?: false,
            risk = risk,
            actions = actions,
            observe = root["observe"]?.jsonPrimitive?.contentOrNull ?: "",
            think = root["think"]?.jsonPrimitive?.contentOrNull ?: "",
            // Additive since v1 and all optional: a service that does not send
            // them leaves the loop behaving exactly as it did before, which is
            // what let the service side ship first.
            frameId = root["frame_id"]?.jsonPrimitive?.contentOrNull ?: "",
            expect = root["expect"]?.jsonPrimitive?.contentOrNull ?: "",
            confirmed = Confirmed.fromWire(root["confirmed"]?.jsonPrimitive?.contentOrNull),
            dropped = (root["dropped"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.take(MAX_DROPPED_CHARS) }
                ?.take(MAX_DROPPED)
                ?: emptyList(),
        )
    }

    private fun parseAction(index: Int, obj: JsonObject): Action {
        fun str(field: String): String = obj[field]?.jsonPrimitive?.contentOrNull
            ?: throw PlanFormatException("action $index: missing '$field'")

        return when (val t = obj["t"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "say" -> Action.Say(str("text"))
            "type" -> Action.Type(str("text").take(MAX_TYPE_CHARS))
            "key" -> {
                val mods = (obj["mods"] as? JsonArray)?.map { it.jsonPrimitive.contentOrNull ?: "" } ?: emptyList()
                val bits = modifiersFor(mods) ?: throw PlanFormatException("action $index: unknown modifier in $mods")
                val name = (obj["key"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                // Modifiers alone: no key with mods ({"t":"key","mods":["GUI"]}), or
                // the key itself named as a modifier ({"t":"key","key":"GUI"}).
                val asModifier = name.takeIf { it.isNotEmpty() }?.let { modifiersFor(listOf(it)) }
                when {
                    name.isEmpty() && bits != 0 -> Action.ModifierTap(bits)
                    name.isEmpty() -> throw PlanFormatException("action $index: missing 'key'")
                    asModifier != null && keyFor(name) == null -> Action.ModifierTap(bits or asModifier)
                    else -> Action.Key(keyFor(name) ?: throw PlanFormatException("action $index: unknown key '$name'"), bits)
                }
            }
            "wait" -> Action.Wait((obj["ms"]?.jsonPrimitive?.longOrNull ?: 0L).coerceIn(0, MAX_WAIT_MILLIS))
            "click" -> Action.Click(
                buttonFor(obj["button"]?.jsonPrimitive?.contentOrNull ?: "left")
                    ?: throw PlanFormatException("action $index: unknown button"),
            )
            "point" -> {
                fun coord(field: String): Double = (obj[field] as? JsonPrimitive)?.doubleOrNull
                    ?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
                    ?: throw PlanFormatException("action $index: point needs numeric '$field' between 0 and 1")
                Action.Point(coord("x"), coord("y"))
            }
            "move" -> Action.Move(
                (obj["dx"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(-MAX_MOVE, MAX_MOVE),
                (obj["dy"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(-MAX_MOVE, MAX_MOVE),
            )
            "scroll" -> Action.Scroll((obj["dy"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(-MAX_SCROLL, MAX_SCROLL))
            null -> throw PlanFormatException("action $index: missing 't'")
            else -> throw PlanFormatException("action $index: unknown action type '$t'")
        }
    }

    // MARK: Reply row

    /** The `error_kind` of a turn refused for an empty wallet — the model was never asked. */
    const val NO_CREDITS = "no_credits"
    /** The `error_kind` of a turn refused because this phone may not use the pilotator (the model was never asked). */
    const val NOT_ENTITLED = "not_entitled"

    /** The `act` result row (columns → values), as the service returns it. */
    fun reply(columns: List<String>, values: List<Any?>): PilotatorReply {
        val row = columns.zip(values).toMap()
        fun text(name: String) = row[name]?.toString()
        fun long(name: String) = (row[name] as? Number)?.toLong() ?: text(name)?.toLongOrNull() ?: 0L
        fun longOrNull(name: String) = (row[name] as? Number)?.toLong() ?: text(name)?.toLongOrNull()
        val planText = text("plan")
        val charged = row["charged"]
        return PilotatorReply(
            plan = planText?.takeIf { it.isNotBlank() }?.let { parse(it) },
            error = text("error")?.takeIf { it.isNotBlank() },
            provider = text("provider") ?: "?",
            model = text("model") ?: "?",
            tokensIn = long("tokens_in"),
            tokensOut = long("tokens_out"),
            serverMillis = long("duration_ms"),
            errorKind = text("error_kind")?.takeIf { it.isNotBlank() },
            balance = Turns.fromWire(longOrNull("balance_credits"), longOrNull("balance")),
            charged = (charged as? Number)?.toLong() == 1L || charged == true || charged?.toString() == "1",
        )
    }

    /** Unwraps a JsonElement for tests and diagnostics. */
    fun primitive(element: JsonElement): Any? = (element as? JsonPrimitive)?.contentOrNull
}
