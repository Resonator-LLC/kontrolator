//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator.local

import am.resonator.kontrolator.core.pilotator.Turns
import am.resonator.kontrolator.core.pilotator.Capabilities
import am.resonator.kontrolator.core.pilotator.PlanJson
import am.resonator.kontrolator.core.pilotator.Scenario
import am.resonator.kontrolator.core.pilotator.plannerAsset
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPlannerTest {

    private val parts = PlannerParts.parse(plannerAsset().readText())
    private val screens = listOf(
        Scenario("steamos-desktop", "Desktop", pointerWithheld = true, prompt = "THIS SCREEN: Desktop\nuse ALT+F1", observations = 3),
        Scenario(Scenario.UNKNOWN, "Unknown", pointerWithheld = true, prompt = "THIS SCREEN: unknown", observations = 0),
    )

    private class Scripted(private val text: String) : ModelProvider {
        override val name = "anthropic"
        override val model = "claude-test"
        var system = ""
        var user = ""
        var effort = ""
        override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer {
            this.system = system; this.user = text; this.effort = effort
            return ModelAnswer(this.text, 10, 5, "claude-test-served")
        }
        override fun ping() = ModelAnswer("ok", 1, 1, model)
    }

    /** The request the phone really builds — PlanJson.request, not a hand-written string. */
    private fun request(step: Int, osHint: String = "steamos-desktop") = PlanJson.request(
        reqId = "01M22FJRZ917B1Z0HSFNGNVNP7", mode = PlanJson.Mode.SNAP, instruction = "open the launcher",
        history = emptyList(), imageWidth = 1, imageHeight = 1, imageBytes = 4, osHint = osHint, step = step,
        caps = Capabilities.unknown(), frameId = "01FRAME",
    )

    @Test
    fun aPlanFromTheModelBecomesTheSameReplyTheServiceSends() {
        val model = Scripted("""```json
{"observe":"desktop","think":"t","say":"Opening.","expect":"launcher","done":false,"risk":"low",
 "actions":[{"t":"key","key":"GUI"},{"t":"key","key":"f1","mods":["alt"]},{"t":"click"}]}
```""")
        val reply = LocalPlanner(parts, screens).act(request(step = 1), byteArrayOf(1), model)

        assertNull(reply.error)
        val plan = reply.plan!!
        assertEquals(listOf("key ALT+F1"), listOf(plan.summary()))
        assertEquals("01FRAME", plan.frameId)
        assertTrue(plan.dropped.any { "a lone modifier GUI needs kontrolator 0.4.3" in it })
        assertTrue("the screen withholds the pointer", plan.dropped.any { "click is withheld" in it })
        assertEquals("claude-test-served", reply.model)
        assertEquals("medium", model.effort)
        assertTrue("the screen skill reaches the prompt", model.system.endsWith("THIS SCREEN: Desktop\nuse ALT+F1"))
    }

    @Test
    fun anUnknownScreenUsesTheUnknownSkillAndStepZeroIsLowEffort() {
        val model = Scripted("""{"say":"ok","risk":"low","actions":[]}""")
        LocalPlanner(parts, screens).act(request(step = 0, osHint = "A-Toaster"), byteArrayOf(1), model)
        assertTrue(model.system.endsWith("THIS SCREEN: unknown"))
        assertEquals("low", model.effort)
    }

    @Test
    fun failuresComeBackAsAnErrorReplyNotAnException() {
        val garbage = LocalPlanner(parts, screens).act(request(0), byteArrayOf(1), Scripted("no json at all"))
        assertNull(garbage.plan)
        assertTrue(garbage.error!!.startsWith("unparseable plan from anthropic/claude-test"))

        val failing = object : ModelProvider {
            override val name = "openai"
            override val model = "m"
            override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer =
                throw ProviderError("openai/m: HTTP 429: slow down")
            override fun ping() = throw ProviderError("x")
        }
        assertEquals("openai/m: HTTP 429: slow down", LocalPlanner(parts, screens).act(request(0), byteArrayOf(1), failing).error)
    }

    @Test
    fun theHostedGatewaysNoCreditsAndBalanceReachTheReply() {
        val broke = object : ModelProvider {
            override val name = "anthropic"
            override val model = "hosted"
            override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer =
                throw ProviderError("anthropic/hosted: HTTP 402: You are out of turns.", kind = "no_credits", balance = Turns.whole(0))
            override fun ping() = throw ProviderError("x")
        }
        val refused = LocalPlanner(parts, screens).act(request(0), byteArrayOf(1), broke)
        assertNull(refused.plan)
        assertEquals("no_credits", refused.errorKind)
        assertEquals(Turns.whole(0), refused.balance)
        assertFalse(refused.charged)

        val charged = object : ModelProvider {
            override val name = "anthropic"
            override val model = "hosted"
            override fun complete(system: String, text: String, jpeg: ByteArray, schema: JsonObject, effort: String): ModelAnswer =
                ModelAnswer("""{"say":"ok","risk":"low","actions":[]}""", 10, 5, "anthropic/claude-sonnet-5.5", balance = Turns.whole(7), charged = true)
            override fun ping() = ModelAnswer("ok", 1, 1, model)
        }
        val served = LocalPlanner(parts, screens).act(request(0), byteArrayOf(1), charged)
        assertNull(served.error)
        assertEquals(Turns.whole(7), served.balance)
        assertTrue(served.charged)
    }

    /** Values printed by CPython 3 (repr / float / schema.at_least), 2026-10-05. */
    @Test
    fun pythonFloatsAndBuildGatesMatchCPython() {
        val reprs = mapOf(
            0.62 to "0.62", 1.0 to "1.0", 1e-05 to "1e-05", 0.0001 to "0.0001", 1.5e16 to "1.5e+16",
            1e16 to "1e+16", 1e15 to "1000000000000000.0", 123456789.123 to "123456789.123", -2.5 to "-2.5",
            5e-324 to "5e-324", Double.MAX_VALUE to "1.7976931348623157e+308", 0.1 + 0.2 to "0.30000000000000004",
            Double.NaN to "nan", Double.NEGATIVE_INFINITY to "-inf",
        )
        reprs.forEach { (d, want) -> assertEquals(want, Py.reprFloat(d)) }

        val floats = mapOf(" 1_000.5 " to 1000.5, ".5" to 0.5, "5." to 5.0, "1e5" to 100000.0)
        floats.forEach { (s, want) -> assertEquals(want, Py.float(kotlinx.serialization.json.JsonPrimitive(s))!!, 0.0) }
        assertTrue(Py.float(kotlinx.serialization.json.JsonPrimitive("nAn"))!!.isNaN())
        assertEquals(Double.NEGATIVE_INFINITY, Py.float(kotlinx.serialization.json.JsonPrimitive("-Infinity"))!!, 0.0)
        for (bad in listOf("0x10", "1d", "_1", "1__0", "")) assertNull(bad, Py.float(kotlinx.serialization.json.JsonPrimitive(bad)))

        val floor = listOf(0, 4, 4)
        val gates = mapOf(
            "0.4.4" to true, "v0.4.4-debug" to true, "0.4" to false, "0.5" to true, "0.4.3" to false, "1" to true,
            "x0.4.4" to true, "0.4.10" to true, " V0.4.4 " to true, "0..4.4" to false, "" to false,
        )
        gates.forEach { (v, want) -> assertEquals(v, want, PlannerParts.atLeast(v, floor)) }
        assertEquals(false, PlannerParts.atLeast(null, floor))
    }
}
