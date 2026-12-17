//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PilotatorBackend.kt
//
//  Who answers the pilotator. One seam, two answers, one planner:
//
//  - kontrolator AI, the HOSTED model — an Anthropic-compatible gateway on
//    kontrolator.com that meters turns from this phone's wallet;
//  - a MODEL OVER HTTPS of the person's own, with their key.
//
//  Both run the same prompts and plan checks here on the phone
//  (core/.../pilotator/local), from files exported by the pilotator service,
//  so what the hosted and the own-key paths do cannot quietly disagree. The
//  controller builds the same request JSON and reads the same reply from
//  either; it never learns which one it is talking to.

package am.resonator.kontrolator.pilotator

import android.content.Context
import am.resonator.kontrolator.core.pilotator.BackendConfig
import am.resonator.kontrolator.core.pilotator.HostedModel
import am.resonator.kontrolator.core.pilotator.PilotatorReply
import am.resonator.kontrolator.core.pilotator.Scenario
import am.resonator.kontrolator.core.pilotator.local.AnthropicProvider
import am.resonator.kontrolator.core.pilotator.local.JvmHttp
import am.resonator.kontrolator.core.pilotator.local.LocalPlanner
import am.resonator.kontrolator.core.pilotator.local.ModelProvider
import am.resonator.kontrolator.core.pilotator.local.OpenAiCompatibleProvider
import am.resonator.kontrolator.core.pilotator.local.PlannerParts
import am.resonator.kontrolator.core.pilotator.local.ProviderError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

interface PilotatorBackend : TaskBackend {
    /** Shown on the Connect screen and the Model screen. */
    val label: String

    /** False while the backend cannot take an `act` yet (shown as "connecting"). */
    override val ready: Boolean

    /** Whatever must happen before the first `act` (today: nothing that can fail quietly). */
    override suspend fun prepare(): Result<Unit>

    override suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply>

    /** The screen prompts, for the Prompts sheet. */
    suspend fun scenarios(): Result<List<Scenario>>

    /** A one-line proof the backend answers, for the Model screen's Test button. */
    suspend fun test(): Result<String>

    /** The models this backend lets the phone choose per request; none = it decides alone (both do today). */
    suspend fun models(): Result<List<HostedModel>> = Result.success(emptyList())
}

/**
 * kontrolator AI: the hosted model, an Anthropic-compatible gateway on
 * kontrolator.com. The phone plans exactly as it
 * does for a model of its own; the gateway swaps in its model and key, takes
 * half a turn from this phone's wallet per call and says the balance in a header.
 * The device secret (DeviceSecret) is the API key; it is fetched per call, so
 * naming this backend on the Connect screen never touches the Keystore.
 */
class HostedBackend(
    private val config: BackendConfig.Hosted,
    private val gatewayUrl: String,
    private val secret: suspend () -> String,
    private val client: HostedClient,
    private val bundle: LocalBundle,
) : PilotatorBackend {

    override val label: String get() = config.name

    /** No admission step: a device secret is made on first use and that is that. */
    override val ready: Boolean get() = true

    override suspend fun prepare(): Result<Unit> = runCatching { secret(); Unit }

    private suspend fun provider(): ModelProvider = AnthropicProvider(gatewayUrl, secret(), MODEL, JvmHttp())

    override suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply> = withContext(Dispatchers.IO) {
        runCatching { bundle.planner.act(requestJson, jpeg, provider()) }
    }

    override suspend fun scenarios(): Result<List<Scenario>> = Result.success(bundle.scenarios)

    /** The wallet round trip: proves the gateway, the key and billing in one line. */
    override suspend fun test(): Result<String> {
        val started = System.currentTimeMillis()
        return client.wallet().map { "${it.balance} turns · ${it.codeGrouped} · ${System.currentTimeMillis() - started} ms" }
    }

    companion object {
        /** What the request names as the model; the gateway replaces it with its own. */
        const val MODEL = "hosted"
    }
}

class HttpsBackend(
    private val config: BackendConfig.Https,
    private val apiKey: String,
    private val bundle: LocalBundle,
) : PilotatorBackend {

    override val label: String get() = "${config.name} · ${config.model}"
    override val ready: Boolean get() = true

    private val provider: ModelProvider by lazy {
        when (config.style) {
            BackendConfig.Style.ANTHROPIC -> AnthropicProvider(config.baseUrl, apiKey, config.model, JvmHttp())
            BackendConfig.Style.OPENAI -> OpenAiCompatibleProvider(config.baseUrl, apiKey, config.model, JvmHttp())
        }
    }

    override suspend fun prepare(): Result<Unit> =
        if (apiKey.isBlank() && config.style == BackendConfig.Style.ANTHROPIC) {
            Result.failure(IllegalStateException("${config.name} has no API key — add one on the Model screen."))
        } else {
            Result.success(Unit)
        }

    override suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply> = withContext(Dispatchers.IO) {
        runCatching { bundle.planner.act(requestJson, jpeg, provider) }
    }

    override suspend fun scenarios(): Result<List<Scenario>> = Result.success(bundle.scenarios)

    override suspend fun test(): Result<String> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        try {
            val answer = provider.ping()
            Result.success("${provider.name}/${answer.model} · ${System.currentTimeMillis() - started} ms")
        } catch (e: ProviderError) {
            Result.failure(IllegalStateException(e.message))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("${e.javaClass.simpleName}: ${e.message}"))
        }
    }
}

/**
 * The service's exported planner and screen prompts, shipped as assets
 * (pilotator/export_golden.py writes them). Loaded once.
 */
class LocalBundle(context: Context) {
    private fun asset(context: Context, name: String): String =
        context.assets.open("pilotator/$name").use { it.readBytes().toString(Charsets.UTF_8) }

    val scenarios: List<Scenario> = run {
        val root = Json.parseToJsonElement(asset(context, "skills.json")).jsonObject
        val rows = root["scenarios"] as? JsonArray ?: JsonArray(emptyList())
        val columns = listOf("key", "label", "pointer", "prompt", "observations")
        Scenario.fromRows(columns, rows.map { row ->
            val o = row as? JsonObject ?: JsonObject(emptyMap())
            columns.map { c ->
                val v = o[c] as? JsonPrimitive
                if (c == "observations") v?.content?.toIntOrNull() else v?.content
            }
        })
    }

    val planner: LocalPlanner = LocalPlanner(PlannerParts.parse(asset(context, "planner_parts.json")), scenarios)
}
