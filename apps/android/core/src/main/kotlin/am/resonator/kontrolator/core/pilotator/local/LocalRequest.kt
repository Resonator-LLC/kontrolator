//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  LocalRequest.kt
//
//  The `act` request as the planner reads it — a port of schema.parse_request
//  and capabilities.parse_caps. The phone builds the request JSON with
//  PlanJson.request whichever backend answers it, so a model reached directly
//  over HTTPS reads exactly the request the pilotator service would have read.

package am.resonator.kontrolator.core.pilotator.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class BadRequest(message: String) : IllegalArgumentException(message)

/** One far end's roles, as reported or inferred (capabilities.Capabilities). */
class CapsReport(
    val roles: Map<String, String>,
    val notes: Map<String, String> = emptyMap(),
    source: String = "derived",
    val impl: String = "unknown",
    val version: Long = PlannerParts.CAPS_VERSION,
    /** False for the legacy shape (caps.mouse only). */
    val present: Boolean = true,
) {
    val source: String = if (source in PlannerParts.SOURCES) source else "derived"

    fun state(role: String): String = roles[role] ?: "absent"
    fun note(role: String): String = notes[role] ?: ""

    companion object {
        fun full(parts: PlannerParts) = CapsReport(parts.roles.associateWith { "forwards" }, present = false)

        fun parse(caps: JsonElement?, parts: PlannerParts): CapsReport {
            val c = caps as? JsonObject ?: JsonObject(emptyMap())
            val rawRoles = c["roles"]
            val impl = Py.take(Py.str(Py.or(c["impl"] ?: JsonPrimitive("unknown"), JsonPrimitive("unknown"))), 32)
            val version = Py.int(Py.or(c["h"] ?: JsonPrimitive(PlannerParts.CAPS_VERSION), JsonPrimitive(PlannerParts.CAPS_VERSION)))
                ?: PlannerParts.CAPS_VERSION

            if (rawRoles !is JsonObject || rawRoles.isEmpty()) {
                val mouse = Py.strip(Py.str(Py.or(c["mouse"] ?: JsonPrimitive("rel-only"), JsonPrimitive("rel-only")))).lowercase()
                val roles = linkedMapOf(
                    "keyboard.boot" to "forwards",
                    "pointer.relative" to if (mouse == "none") "absent" else "forwards",
                )
                return CapsReport(roles, emptyMap(), "derived", impl, version, present = false)
            }
            val roles = linkedMapOf<String, String>()
            val notes = linkedMapOf<String, String>()
            for ((name, value) in rawRoles) {
                if (name !in parts.roles) continue
                var state: String
                var note = ""
                if (value is JsonObject) {
                    state = Py.strip(Py.str(Py.or(value["state"] ?: JsonPrimitive("absent"), JsonPrimitive("absent")))).lowercase()
                    note = Py.strip(Py.str(Py.or(value["note"] ?: JsonPrimitive(""), JsonPrimitive(""))))
                } else {
                    state = Py.strip(Py.str(Py.or(value, JsonPrimitive("absent")))).lowercase()
                }
                if (state !in PlannerParts.STATES) state = "absent"
                roles[name] = state
                if (note.isNotEmpty()) notes[name] = Py.take(note, parts.maxNote)
            }
            val source = Py.strip(Py.str(Py.or(c["source"] ?: JsonPrimitive("derived"), JsonPrimitive("derived")))).lowercase()
            return CapsReport(roles, notes, source, impl, version, present = true)
        }
    }
}

data class HistoryItem(
    val instruction: String,
    val observe: String,
    val say: String,
    val actionsSummary: String,
    val confirmed: String?,
    val expect: String,
)

data class LocalRequest(
    val reqId: String,
    val instruction: String,
    val mode: String,
    val step: Int,
    val maxSteps: Int,
    val history: List<HistoryItem>,
    val osHint: String,
    val layout: String,
    val mouse: String,
    val executor: String,
    val caps: CapsReport,
    val frameId: String,
    val unchangedSinceStep: Int?,
    val previousDropped: List<String>,
    /** The calling build ("0.4.4"), or null when it did not say — which build gates apply. */
    val appVersion: String? = null,
) {
    companion object {
        private val ULID = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")
        private val FRAME_ID = Regex("^[0-9A-Za-z_-]{1,32}$")

        fun parse(raw: String, parts: PlannerParts): LocalRequest {
            val req = try {
                Json.parseToJsonElement(raw)
            } catch (e: Exception) {
                throw BadRequest("params[0] is not JSON: ${e.message}")
            } as? JsonObject ?: throw BadRequest("params[0] must be a JSON object")

            if (Py.int(req["v"]) != parts.version.toLong() || (req["v"] as? JsonPrimitive)?.isString == true) {
                throw BadRequest("unsupported request version ${Py.repr(req["v"])}; this service speaks v${parts.version}")
            }
            val reqId = (req["req_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (reqId == null || !ULID.matches(reqId)) throw BadRequest("req_id must be a ULID (26 Crockford base32 chars)")

            val rawInstruction = (req["instruction"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (rawInstruction == null || Py.strip(rawInstruction).isEmpty()) throw BadRequest("instruction must be a non-empty string")
            val instruction = Py.take(Py.strip(rawInstruction), parts.maxInstruction)

            val mode = (req["mode"] ?: JsonPrimitive("snap")).let { if (it is JsonPrimitive && it.isString) it.content else Py.str(it) }
            if (mode !in PlannerParts.MODES) throw BadRequest("mode must be one of ('snap', 'handsfree')")

            val history = ((Py.or(req["history"], JsonArray(emptyList()))) as? JsonArray ?: JsonArray(emptyList()))
                .takeLast(parts.maxHistory)
                .mapNotNull { item ->
                    if (item !is JsonObject) return@mapNotNull null
                    HistoryItem(
                        instruction = Py.take(Py.str(item["instruction"] ?: JsonPrimitive("")), parts.maxInstruction),
                        observe = Py.take(Py.str(item["observe"] ?: JsonPrimitive("")), parts.maxObserve),
                        say = Py.take(Py.str(item["say"] ?: JsonPrimitive("")), parts.maxSay),
                        actionsSummary = Py.take(Py.str(item["actions_summary"] ?: JsonPrimitive("")), parts.maxSay),
                        confirmed = PlanClamp.confirmedValue(item["confirmed"]),
                        expect = Py.take(Py.str(Py.or(item["expect"] ?: JsonPrimitive(""), JsonPrimitive(""))), parts.maxExpect),
                    )
                }

            val step = (Py.int(Py.or(req["step"] ?: JsonPrimitive(0), JsonPrimitive(0))) ?: 0L)
                .coerceIn(0, parts.maxSteps.toLong()).toInt()

            val target = Py.or(req["target"], JsonObject(emptyMap())) as? JsonObject ?: JsonObject(emptyMap())
            val capsJson = Py.or(req["caps"], JsonObject(emptyMap())) as? JsonObject ?: JsonObject(emptyMap())
            val image = Py.or(req["image"], JsonObject(emptyMap())) as? JsonObject ?: JsonObject(emptyMap())
            val executor = Py.strip(Py.str(Py.or(capsJson["executor"] ?: JsonPrimitive("hid"), JsonPrimitive("hid")))).lowercase()
            if (executor !in PlannerParts.EXECUTORS) throw BadRequest("caps.executor must be one of ('hid', 'human')")

            val frameId = Py.str(Py.or(image["frame_id"] ?: JsonPrimitive(""), JsonPrimitive("")))
            if (frameId.isNotEmpty() && !FRAME_ID.matches(frameId)) {
                throw BadRequest("image.frame_id must be 1-32 chars of [0-9A-Za-z_-]")
            }
            val previousDropped = (image["previous_dropped"] as? JsonArray ?: JsonArray(emptyList()))
                .take(parts.maxDropped)
                .filter { Py.strip(Py.str(it)).isNotEmpty() }
                .map { Py.take(Py.str(it), parts.maxDroppedChars) }
            val unchanged = image["unchanged_since_step"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }
                ?.let { Py.int(it)?.coerceIn(0, parts.maxSteps.toLong())?.toInt() }

            return LocalRequest(
                reqId = reqId,
                instruction = instruction,
                mode = mode,
                step = step,
                maxSteps = parts.maxSteps,
                history = history,
                osHint = Py.take(Py.str(target["os_hint"] ?: JsonPrimitive("unknown")), 32),
                layout = Py.take(Py.str(target["layout"] ?: JsonPrimitive("us")), 16),
                mouse = Py.take(Py.str(capsJson["mouse"] ?: JsonPrimitive("rel-only")), 16),
                executor = executor,
                caps = CapsReport.parse(capsJson, parts),
                frameId = frameId,
                unchangedSinceStep = unchanged,
                previousDropped = previousDropped,
                // str(req.get("app_version") or "")[:64] or None
                appVersion = Py.take(Py.str(Py.or(req["app_version"], JsonPrimitive(""))), 64).ifEmpty { null },
            )
        }
    }
}
