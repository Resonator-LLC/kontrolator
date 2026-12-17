//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Providers.kt
//
//  A model reached directly over HTTPS — the two request shapes the service's
//  providers.py speaks: Anthropic's Messages API and any OpenAI-compatible
//  chat-completions endpoint (OpenAI, OpenRouter, vLLM, Ollama, LM Studio…).
//
//  Behind a tiny Http interface so the request bodies and the answer parsing
//  are unit-tested without a network.
//
//  PRIVACY. The API key travels only in the request header to the endpoint the
//  person configured, and never appears in an exception message or a log line.

package am.resonator.kontrolator.core.pilotator.local

import am.resonator.kontrolator.core.pilotator.Turns
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

fun interface Http {
    /** [headers] by lowercase name; the planner reads the hosted gateway's wallet headers from them. */
    data class Response(val code: Int, val body: String, val headers: Map<String, String> = emptyMap()) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    /** POST [body] as JSON. Throws only for transport failures (no answer). */
    fun post(url: String, headers: Map<String, String>, body: String): Response
}

/** java.net, so the app adds no HTTP dependency. */
class JvmHttp(private val timeoutMillis: Int = TIMEOUT_MILLIS) : Http {
    override fun post(url: String, headers: Map<String, String>, body: String): Http.Response {
        require(url.startsWith("https://")) { "only https:// endpoints are allowed" }
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.doOutput = true
            connection.setRequestProperty("content-type", "application/json")
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val headers = connection.headerFields.entries
                .filter { it.key != null && !it.value.isNullOrEmpty() }
                .associate { it.key.lowercase() to it.value.last() }
            return Http.Response(code, text, headers)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** Matches the service (providers.py HTTP_TIMEOUT_SECONDS), inside the loop's own patience. */
        const val TIMEOUT_MILLIS = 85_000
    }
}

/**
 * The model did not answer. [kind] is the error type a kontrolator AI gateway
 * names (`no_credits`, `billing_unavailable`, …; see PlanJson.NO_CREDITS),
 * null from any other provider; [balance] the turns left, when the gateway said.
 */
class ProviderError(message: String, val kind: String? = null, val balance: Turns? = null) : RuntimeException(message)

data class ModelAnswer(
    val text: String,
    val tokensIn: Long,
    val tokensOut: Long,
    val model: String,
    /** Turns left after this call, from a kontrolator AI gateway; null from a provider with no wallet. */
    val balance: Turns? = null,
    /** True when the gateway charged a turn for this call. */
    val charged: Boolean = false,
)

interface ModelProvider {
    /** "anthropic" or "openai" — the reply's provider field. */
    val name: String
    val model: String

    /** One planning call. [schema] is the constrained-output schema where supported. */
    fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer

    /** A tiny text-only call proving the endpoint, key and model all work. */
    fun ping(): ModelAnswer
}

private val json = Json { ignoreUnknownKeys = true }

private fun base(url: String) = url.trim().trimEnd('/')

private fun errorMessage(provider: String, model: String, response: Http.Response): String {
    val detail = runCatching {
        val root = json.parseToJsonElement(response.body).jsonObject
        val error = root["error"]
        (error as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: (error as? JsonPrimitive)?.contentOrNull
    }.getOrNull() ?: response.body.take(200)
    return "$provider/$model: HTTP ${response.code}: $detail"
}

/** The gateway's wallet headers (kontrolator AI); absent from every other provider. */
const val BALANCE_CREDITS_HEADER = "x-kontrolator-balance-credits"
const val BALANCE_HEADER = "x-kontrolator-balance"
const val CHARGED_HEADER = "x-kontrolator-charged"

private fun balanceOf(response: Http.Response): Turns? = Turns.fromWire(
    response.header(BALANCE_CREDITS_HEADER)?.trim()?.toLongOrNull(),
    response.header(BALANCE_HEADER)?.trim()?.toLongOrNull(),
)

/** Anthropic's error shape: `{"type":"error","error":{"type":…}}`; the gateway uses its own types there. */
private fun errorKind(response: Http.Response): String? = runCatching {
    ((json.parseToJsonElement(response.body).jsonObject["error"] as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
}.getOrNull()?.takeIf { it.isNotBlank() }

/** A failed call as the planner reports it, with what the gateway said about the wallet. */
private fun failed(provider: String, model: String, response: Http.Response) =
    ProviderError(errorMessage(provider, model, response), kind = errorKind(response), balance = balanceOf(response))

class AnthropicProvider(
    baseUrl: String,
    private val apiKey: String,
    override val model: String,
    private val http: Http,
) : ModelProvider {
    override val name = "anthropic"
    private val url = base(baseUrl) + "/v1/messages"

    private fun headers(beta: Boolean) = buildMap {
        put("x-api-key", apiKey)
        put("anthropic-version", API_VERSION)
        if (beta) put("anthropic-beta", FALLBACK_BETA)
    }

    /** Server-side refusal fallbacks exist only on this tier; other models reject the parameter. */
    private val fallbacks = FALLBACK_MODELS.any { model.startsWith(it) }

    fun requestBody(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): JsonObject = buildJsonObject {
        put("model", model)
        put("max_tokens", 4096)
        put("system", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", system)
                put("cache_control", buildJsonObject { put("type", "ephemeral") })
            })
        })
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "image")
                        put("source", buildJsonObject {
                            put("type", "base64")
                            put("media_type", "image/jpeg")
                            put("data", Base64.getEncoder().encodeToString(jpeg))
                        })
                    })
                    add(buildJsonObject { put("type", "text"); put("text", text) })
                })
            })
        })
        put("thinking", buildJsonObject { put("type", "adaptive") })
        put("output_config", buildJsonObject {
            put("effort", effort)
            put("format", buildJsonObject { put("type", "json_schema"); put("schema", schema) })
        })
        if (fallbacks) put("fallbacks", "default")
    }

    override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer =
        send(requestBody(system, text, jpeg, schema, effort), beta = fallbacks)

    override fun ping(): ModelAnswer = send(
        buildJsonObject {
            put("model", model)
            put("max_tokens", 16)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "Reply with the single word: ok") })
            })
        },
        beta = false,
    )

    private fun send(body: JsonObject, beta: Boolean): ModelAnswer {
        val response = try {
            http.post(url, headers(beta), body.toString())
        } catch (e: Exception) {
            throw ProviderError("$name/$model: connection failed (${e.javaClass.simpleName}: ${e.message})")
        }
        if (response.code !in 200..299) throw failed(name, model, response)
        return parse(response.body).copy(balance = balanceOf(response), charged = response.header(CHARGED_HEADER) == "1")
    }

    fun parse(body: String): ModelAnswer {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }
            .getOrElse { throw ProviderError("$name/$model: the response is not JSON") }
        val stop = (root["stop_reason"] as? JsonPrimitive)?.contentOrNull
        if (stop == "refusal") {
            val details = root["stop_details"] as? JsonObject
            val why = (details?.get("explanation") as? JsonPrimitive)?.contentOrNull
                ?: (details?.get("category") as? JsonPrimitive)?.contentOrNull ?: "refused"
            throw ProviderError("$name/$model: the model declined: $why")
        }
        val text = (root["content"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { (it["type"] as? JsonPrimitive)?.contentOrNull == "text" }
            ?.let { (it["text"] as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        if (text.isBlank()) throw ProviderError("$name/$model: no text in the response (stop_reason=${stop?.let { "'$it'" } ?: "None"})")
        val usage = root["usage"] as? JsonObject
        return ModelAnswer(
            text = text,
            tokensIn = (usage?.get("input_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
            tokensOut = (usage?.get("output_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
            model = (root["model"] as? JsonPrimitive)?.contentOrNull ?: model,
        )
    }

    companion object {
        const val API_VERSION = "2023-06-01"
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
        val FALLBACK_MODELS = listOf("claude-opus-5", "claude-fable-5", "claude-mythos-5")
        const val DEFAULT_BASE_URL = "https://api.anthropic.com"
    }
}

class OpenAiCompatibleProvider(
    baseUrl: String,
    private val apiKey: String,
    override val model: String,
    private val http: Http,
) : ModelProvider {
    override val name = "openai"
    private val url = base(baseUrl) + "/chat/completions"

    private val headers get() = mapOf("authorization" to "Bearer ${apiKey.ifBlank { "unused" }}")

    fun requestBody(system: String, text: String, jpeg: ByteArray, withResponseFormat: Boolean): JsonObject = buildJsonObject {
        put("model", model)
        put("messages", buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", system) })
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject {
                            put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg))
                            put("detail", "high")
                        })
                    })
                    add(buildJsonObject { put("type", "text"); put("text", text) })
                })
            })
        })
        put("max_tokens", 2048)
        put("temperature", 0)
        if (withResponseFormat) put("response_format", buildJsonObject { put("type", "json_object") })
    }

    override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer {
        val first = post(requestBody(system, text, jpeg, withResponseFormat = true))
        // Not every endpoint implements response_format; the prompt already
        // demands JSON, so try once without it.
        val response = if (first.code !in 200..299 && "response_format" in first.body) {
            post(requestBody(system, text, jpeg, withResponseFormat = false))
        } else {
            first
        }
        if (response.code !in 200..299) throw ProviderError(errorMessage(name, model, response))
        return parse(response.body)
    }

    override fun ping(): ModelAnswer {
        val response = post(buildJsonObject {
            put("model", model)
            put("max_tokens", 16)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "Reply with the single word: ok") })
            })
        })
        if (response.code !in 200..299) throw ProviderError(errorMessage(name, model, response))
        return parse(response.body)
    }

    private fun post(body: JsonObject): Http.Response = try {
        http.post(url, headers, body.toString())
    } catch (e: Exception) {
        throw ProviderError("$name/$model: connection failed (${e.javaClass.simpleName}: ${e.message})")
    }

    fun parse(body: String): ModelAnswer {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }
            .getOrElse { throw ProviderError("$name/$model: the response is not JSON") }
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val content = ((choice?.get("message") as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (content.isBlank()) {
            val reason = (choice?.get("finish_reason") as? JsonPrimitive)?.contentOrNull
            throw ProviderError("$name/$model: empty completion (finish_reason=${reason?.let { "'$it'" } ?: "None"})")
        }
        val usage = root["usage"] as? JsonObject
        return ModelAnswer(
            text = content,
            tokensIn = (usage?.get("prompt_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
            tokensOut = (usage?.get("completion_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
            model = (root["model"] as? JsonPrimitive)?.contentOrNull ?: model,
        )
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
    }
}
