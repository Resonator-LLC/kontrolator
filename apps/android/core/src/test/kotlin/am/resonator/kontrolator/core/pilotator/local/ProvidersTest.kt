//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator.local

import am.resonator.kontrolator.core.pilotator.Turns
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProvidersTest {

    private class FakeHttp(vararg responses: Http.Response) : Http {
        val calls = mutableListOf<Triple<String, Map<String, String>, JsonObject>>()
        private val queue = ArrayDeque(responses.toList())
        override fun post(url: String, headers: Map<String, String>, body: String): Http.Response {
            calls += Triple(url, headers, Json.parseToJsonElement(body).jsonObject)
            return queue.removeFirst()
        }
    }

    private val schema = Json.parseToJsonElement("""{"type":"object"}""").jsonObject
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)
    private val secret = "sk-ant-THIS-IS-SECRET-1234"

    @Test
    fun anthropicSendsTheServicesRequestShape() {
        val http = FakeHttp(Http.Response(200, """{"model":"claude-opus-5","content":[{"type":"thinking"},{"type":"text","text":"{\"say\":\"hi\"}"}],"usage":{"input_tokens":12,"output_tokens":3}}"""))
        val answer = AnthropicProvider("https://api.anthropic.com/", secret, "claude-opus-5", http)
            .complete("SYS", "USER", jpeg, schema, "medium")

        val (url, headers, body) = http.calls.single()
        assertEquals("https://api.anthropic.com/v1/messages", url)
        assertEquals(secret, headers["x-api-key"])
        assertEquals(AnthropicProvider.FALLBACK_BETA, headers["anthropic-beta"])
        assertEquals("SYS", body["system"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("image", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("USER", content[1].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("medium", body["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(schema, body["output_config"]!!.jsonObject["format"]!!.jsonObject["schema"])
        assertEquals("default", body["fallbacks"]!!.jsonPrimitive.content)
        assertEquals("{\"say\":\"hi\"}", answer.text)
        assertEquals(12L, answer.tokensIn)
    }

    @Test
    fun theFallbackBetaIsOnlyForTheModelsThatAcceptIt() {
        val http = FakeHttp(Http.Response(200, """{"content":[{"type":"text","text":"{}"}]}"""))
        AnthropicProvider("https://api.anthropic.com", secret, "claude-sonnet-5", http).complete("s", "u", jpeg, schema, "low")
        val (_, headers, body) = http.calls.single()
        assertFalse(headers.containsKey("anthropic-beta"))
        assertFalse(body.containsKey("fallbacks"))
    }

    @Test
    fun aRefusalAndAnHttpErrorAreReportedWithoutTheKey() {
        val refused = FakeHttp(Http.Response(200, """{"stop_reason":"refusal","stop_details":{"explanation":"not allowed"},"content":[]}"""))
        expectError("declined: not allowed") {
            AnthropicProvider("https://api.anthropic.com", secret, "m", refused).complete("s", "u", jpeg, schema, "low")
        }
        val denied = FakeHttp(Http.Response(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""))
        expectError("HTTP 401: invalid x-api-key") {
            AnthropicProvider("https://api.anthropic.com", secret, "m", denied).complete("s", "u", jpeg, schema, "low")
        }
    }

    @Test
    fun theHostedGatewaysWalletHeadersAndErrorTypesComeThrough() {
        // kontrolator AI answers like Anthropic, plus the turns left in a header
        val charged = FakeHttp(Http.Response(
            200, """{"model":"anthropic/claude-sonnet-5.5","content":[{"type":"text","text":"{}"}],"usage":{"input_tokens":1,"output_tokens":1}}""",
            mapOf("x-kontrolator-balance" to "9", "x-kontrolator-balance-credits" to "9500", "x-kontrolator-charged" to "1"),
        ))
        val answer = AnthropicProvider("https://kontrolator.com/ai", "a".repeat(64), "hosted", charged).complete("s", "u", jpeg, schema, "low")
        assertEquals("https://kontrolator.com/ai/v1/messages", charged.calls.single().first)
        assertEquals(Turns(9500), answer.balance)
        assertTrue(answer.charged)

        // an empty wallet: 402 in the Anthropic error shape, type no_credits, balance 0
        val broke = FakeHttp(Http.Response(
            402, """{"type":"error","error":{"type":"no_credits","message":"You are out of turns."}}""",
            mapOf("x-kontrolator-balance" to "0"),
        ))
        try {
            AnthropicProvider("https://kontrolator.com/ai", "a".repeat(64), "hosted", broke).complete("s", "u", jpeg, schema, "low")
            fail("expected a ProviderError")
        } catch (e: ProviderError) {
            assertEquals("no_credits", e.kind)
            assertEquals(Turns.whole(0), e.balance)
            assertTrue(e.message!!.contains("out of turns"))
        }

        // any other provider: no kind, no balance
        val plain = FakeHttp(Http.Response(200, """{"content":[{"type":"text","text":"{}"}]}"""))
        val own = AnthropicProvider("https://api.anthropic.com", secret, "m", plain).complete("s", "u", jpeg, schema, "low")
        assertEquals(null, own.balance)
        assertFalse(own.charged)
        val denied = FakeHttp(Http.Response(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""))
        try {
            AnthropicProvider("https://api.anthropic.com", secret, "m", denied).complete("s", "u", jpeg, schema, "low")
            fail("expected a ProviderError")
        } catch (e: ProviderError) {
            assertEquals("authentication_error", e.kind)
            assertEquals(null, e.balance)
        }
    }

    @Test
    fun openAiCompatibleSendsTheImageFirstAndRetriesWithoutResponseFormat() {
        val http = FakeHttp(
            Http.Response(400, """{"error":{"message":"Unsupported parameter: response_format"}}"""),
            Http.Response(200, """{"model":"llava","choices":[{"message":{"content":"{\"say\":\"ok\"}"}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}"""),
        )
        val answer = OpenAiCompatibleProvider("https://llm.example/v1", secret, "llava", http)
            .complete("SYS", "USER", jpeg, schema, "low")
        assertEquals(2, http.calls.size)
        val (url, headers, first) = http.calls[0]
        assertEquals("https://llm.example/v1/chat/completions", url)
        assertEquals("Bearer $secret", headers["authorization"])
        assertTrue(first.containsKey("response_format"))
        assertFalse(http.calls[1].third.containsKey("response_format"))
        val user = first["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertTrue(user[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content.startsWith("data:image/jpeg;base64,"))
        assertEquals("llava", answer.model)
        assertEquals(7L, answer.tokensIn)
    }

    @Test
    fun anEmptyCompletionIsAnError() {
        val http = FakeHttp(Http.Response(200, """{"choices":[{"message":{"content":""},"finish_reason":"length"}]}"""))
        expectError("empty completion (finish_reason='length')") {
            OpenAiCompatibleProvider("https://x.example/v1", secret, "m", http).complete("s", "u", jpeg, schema, "low")
        }
    }

    @Test
    fun plainHttpIsRefusedBeforeAnythingIsSent() {
        try {
            JvmHttp().post("http://api.example/v1/messages", mapOf("x-api-key" to secret), "{}")
            fail("an http:// endpoint must be refused")
        } catch (e: IllegalArgumentException) {
            assertFalse(e.message!!.contains(secret))
        }
    }

    private fun expectError(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("expected a ProviderError containing '$fragment'")
        } catch (e: ProviderError) {
            assertTrue("'${e.message}' lacks '$fragment'", e.message!!.contains(fragment))
            assertFalse("the key leaked into an error", e.message!!.contains(secret))
        }
    }
}
