//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HostedClient.kt
//
//  The wallet side of Kontrolator AI: the three
//  calls that are not a model call. Plain HTTPS, the device secret as the
//  key, one JSON object each way — billing's own rows, passed through by the
//  gateway, decoded in core (Wallet.kt). The model call itself goes through
//  the planner's AnthropicProvider at the same base URL (HostedBackend).

package am.resonator.kontrolator.pilotator

import am.resonator.kontrolator.core.pilotator.Product
import am.resonator.kontrolator.core.pilotator.RedeemResult
import am.resonator.kontrolator.core.pilotator.WalletInfo
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class HostedClient(
    gatewayUrl: String,
    private val secret: suspend () -> String,
) {
    private val base = gatewayUrl.trim().trimEnd('/')

    init {
        require(base.startsWith("https://")) { "the gateway must be reached over https://" }
    }

    /** This phone's wallet; the first call makes it and grants the starter turns. */
    suspend fun wallet(): Result<WalletInfo> = call("GET", "/wallet", null, WALLET_TIMEOUT_MS).mapCatching { row ->
        if ((row["ok"] as? JsonPrimitive)?.contentOrNull != "1") throw IllegalStateException(rowError(row, "Could not read the wallet."))
        WalletInfo.fromJson(row) ?: throw IllegalStateException("The wallet answer had no code.")
    }

    /** The packs on sale in [channel] ("play"): SKUs and the turns they buy. */
    suspend fun products(channel: String): Result<List<Product>> =
        call("GET", "/products?channel=$channel", null, WALLET_TIMEOUT_MS).mapCatching { row ->
            if ((row["ok"] as? JsonPrimitive)?.contentOrNull != "1") throw IllegalStateException(rowError(row, "Could not list the packs."))
            Product.fromJson(row)
        }

    /**
     * Credits a store purchase to the wallet. A ledger refusal is a RedeemResult
     * with `ok` false (WalletFlow decides what to do with the token); only a
     * transport failure is a failed Result.
     */
    suspend fun redeem(channel: String, sku: String, token: String): Result<RedeemResult> {
        val body = buildJsonObject { put("channel", channel); put("sku", sku); put("token", token) }.toString()
        return call("POST", "/redeem", body, REDEEM_TIMEOUT_MS).map(RedeemResult::fromJson)
    }

    private suspend fun call(method: String, path: String, body: String?, timeoutMillis: Int): Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            val key = secret()
            val connection = URL(base + path).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.connectTimeout = timeoutMillis
                connection.readTimeout = timeoutMillis
                connection.setRequestProperty("x-api-key", key)
                connection.setRequestProperty("accept", "application/json")
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("content-type", "application/json")
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                if (code !in 200..299) {
                    // the gateway's errors wear Anthropic's shape: {type: error, error: {type, message}}
                    val error = root?.get("error") as? JsonObject
                    val message = (error?.get("message") as? JsonPrimitive)?.contentOrNull
                        ?: "Kontrolator AI answered HTTP $code."
                    val kind = (error?.get("type") as? JsonPrimitive)?.contentOrNull
                    throw GatewayError(message, kind, code)
                }
                root ?: throw IllegalStateException("Kontrolator AI did not answer with JSON.")
            } finally {
                connection.disconnect()
            }
        }.recoverCatching { e ->
            // A ledger that is away is a redeem outcome the flow knows (the token is kept)
            if (path == "/redeem" && e is GatewayError && e.kind == "billing_unavailable") {
                buildJsonObject { put("ok", 0); put("error", e.message); put("error_kind", "billing_unavailable") }
            } else {
                throw IllegalStateException(describe(e), e)
            }
        }
    }

    private fun describe(e: Throwable): String = when (e) {
        is GatewayError, is IllegalStateException -> e.message ?: "Kontrolator AI did not answer."
        else -> "Could not reach Kontrolator AI (${e.javaClass.simpleName})."
    }

    private fun rowError(row: JsonObject, fallback: String): String =
        (row["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { "Kontrolator AI: $it" } ?: fallback

    /** A non-2xx answer from the gateway, with the error type it named. */
    class GatewayError(message: String, val kind: String?, val status: Int) : RuntimeException(message)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        const val WALLET_TIMEOUT_MS = 15_000
        /** Redeem makes billing call Google Play before it answers. */
        const val REDEEM_TIMEOUT_MS = 30_000
    }
}
