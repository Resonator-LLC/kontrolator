//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BackendConfig.kt
//
//  Which model answers the pilotator: a resonator node running the pilotator
//  service, or a model reached directly over HTTPS. The person keeps a list
//  and selects one. Pure and serialisable so it is tested without a device.
//
//  An API key is NOT part of this: it is secret, so the app stores it
//  encrypted under the backend's id and passes it in only when calling.

package am.resonator.kontrolator.core.pilotator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

sealed class BackendConfig {
    abstract val id: String
    abstract val name: String

    /**
     * The hosted model: kontrolator AI, an Anthropic-compatible proxy on
     * kontrolator.com paid in turns from the wallet. One per app, built in.
     */
    data class Hosted(override val id: String, override val name: String) : BackendConfig()

    /** A model API reached directly. */
    data class Https(
        override val id: String,
        override val name: String,
        val style: Style,
        val baseUrl: String,
        val model: String,
    ) : BackendConfig() {
        val host: String get() = baseUrl.removePrefix("https://").substringBefore('/')
    }

    enum class Style(val wire: String, val label: String) {
        ANTHROPIC("anthropic", "Anthropic"),
        OPENAI("openai", "OpenAI-compatible"),
    }

    /** The whole list and the selection, as stored. */
    data class Settings(val backends: List<BackendConfig>, val selectedId: String) {
        val selected: BackendConfig get() = backends.firstOrNull { it.id == selectedId } ?: backends.first()

        fun toJson(): String = buildJsonObject {
            put("selected", selectedId)
            put("backends", buildJsonArray { backends.forEach { add(it.toJsonObject()) } })
        }.toString()

        fun upsert(config: BackendConfig): Settings {
            val i = backends.indexOfFirst { it.id == config.id }
            val list = if (i < 0) backends + config else backends.toMutableList().also { it[i] = config }
            return copy(backends = list)
        }

        /** The built-in hosted model cannot be removed: there must always be something to select. */
        fun remove(id: String): Settings {
            if (id == BUILT_IN_ID) return this
            val list = backends.filterNot { it.id == id }
            return Settings(list, if (selectedId == id) BUILT_IN_ID else selectedId)
        }

        companion object {
            /**
             * Reads what was stored. A missing or unreadable value, or a list
             * without the built-in entry, yields the default. A list written by
             * 0.4.x names the built-in entry `kind: "resonator"` (the embedded
             * node, gone since 0.5.0): it reads as the hosted model, so the
             * selection survives the update.
             */
            fun parse(stored: String?): Settings {
                val parsed = stored?.takeIf { it.isNotBlank() }?.let { text ->
                    runCatching {
                        val root = Json.parseToJsonElement(text).jsonObject
                        val list = root["backends"]!!.jsonArray.mapNotNull { (it as? JsonObject)?.let(::fromJsonObject) }
                        Settings(list, (root["selected"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                    }.getOrNull()
                }
                val base = parsed ?: Settings(emptyList(), BUILT_IN_ID)
                val withBuiltIn = if (base.backends.any { it.id == BUILT_IN_ID }) base else
                    base.copy(backends = listOf(Hosted(BUILT_IN_ID, BUILT_IN_NAME)) + base.backends)
                return if (withBuiltIn.backends.any { it.id == withBuiltIn.selectedId }) withBuiltIn
                else withBuiltIn.copy(selectedId = BUILT_IN_ID)
            }
        }
    }

    fun toJsonObject(): JsonObject = when (this) {
        is Hosted -> buildJsonObject {
            put("kind", "hosted"); put("id", id); put("name", name)
        }
        is Https -> buildJsonObject {
            put("kind", "https"); put("id", id); put("name", name)
            put("style", style.wire); put("base_url", baseUrl); put("model", model)
        }
    }

    companion object {
        const val BUILT_IN_ID = "built-in"
        const val BUILT_IN_NAME = "kontrolator AI"

        private fun fromJsonObject(o: JsonObject): BackendConfig? {
            fun s(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
            val id = s("id")?.takeIf { it.isNotBlank() } ?: return null
            val name = s("name").orEmpty()
            return when (s("kind")) {
                // "resonator": the 0.4.x built-in node, now the hosted model; its old name goes too
                "hosted" -> Hosted(id, name)
                "resonator" -> Hosted(id, if (id == BUILT_IN_ID) BUILT_IN_NAME else name)
                "https" -> Https(
                    id = id,
                    name = name,
                    style = Style.entries.firstOrNull { it.wire == s("style") } ?: return null,
                    baseUrl = s("base_url") ?: return null,
                    model = s("model") ?: return null,
                )
                else -> null
            }
        }

        /** Why an HTTPS entry cannot be saved, or null when it can. */
        fun problemWith(baseUrl: String, model: String): String? {
            val url = baseUrl.trim()
            return when {
                !url.startsWith("https://") -> "The address must start with https:// — the photo and the key must not travel in the clear."
                url.removePrefix("https://").substringBefore('/').isBlank() -> "The address has no host."
                model.isBlank() -> "Name the model, for example claude-opus-5 or gpt-5."
                else -> null
            }
        }

        /** Shows that a key is set without showing it: "sk-…a1b2". */
        fun maskKey(key: String): String = when {
            key.isBlank() -> "no key"
            key.length <= 8 -> "••••"
            else -> key.take(3) + "…" + key.takeLast(4)
        }
    }
}
