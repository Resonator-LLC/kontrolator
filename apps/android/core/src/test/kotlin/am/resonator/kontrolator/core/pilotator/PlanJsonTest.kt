//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PlanJsonTest.kt
//
//  The contract with pilotator/schema.py, checked from the phone's side: the
//  vocabulary round-trips, and anything outside it is refused by name.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.CH9329
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlanJsonTest {

    private val plan = """
        {"v":1,"req_id":"01J8Z6K9Q0V6X4R2P8N3M7T5W1","say":"Opening a terminal.","done":false,"risk":"low",
         "actions":[{"t":"key","key":"space","mods":["CMD"]},{"t":"wait","ms":400},
                    {"t":"type","text":"terminal\n"},{"t":"key","key":"return","mods":[]},
                    {"t":"click","button":"right"},{"t":"move","dx":9999,"dy":-5},{"t":"scroll","dy":3},
                    {"t":"say","text":"Done."}]}
    """.trimIndent()

    @Test
    fun parsesTheFullVocabularyWithAliases() {
        val parsed = PlanJson.parse(plan)
        assertEquals("01J8Z6K9Q0V6X4R2P8N3M7T5W1", parsed.reqId)
        assertEquals(Risk.LOW, parsed.risk)
        assertFalse(parsed.done)
        assertEquals(Action.Key(CH9329.Key.SPACE, CH9329.Modifiers.LEFT_GUI), parsed.actions[0])
        assertEquals(Action.Wait(400), parsed.actions[1])
        assertEquals(Action.Type("terminal\n"), parsed.actions[2])
        assertEquals(Action.Key(CH9329.Key.ENTER, 0), parsed.actions[3])
        assertEquals(Action.Click(CH9329.MouseButtons.RIGHT), parsed.actions[4])
        assertEquals("a move is clamped, not rejected", Action.Move(PlanJson.MAX_MOVE, -5), parsed.actions[5])
        assertEquals(Action.Scroll(3), parsed.actions[6])
        assertEquals(Action.Say("Done."), parsed.actions[7])
    }

    @Test
    fun unknownKeyIsRefusedByIndex() {
        try {
            PlanJson.parse("""{"actions":[{"t":"wait","ms":1},{"t":"key","key":"HYPERSPACE","mods":[]}]}""")
            fail("expected a PlanFormatException")
        } catch (e: PlanJson.PlanFormatException) {
            assertTrue(e.message!!, "action 1" in e.message!! && "HYPERSPACE" in e.message!!)
        }
    }

    @Test
    fun unknownActionTypeAndModifierAreRefused() {
        for (bad in listOf(
            """{"actions":[{"t":"dance"}]}""",
            """{"actions":[{"t":"key","key":"A","mods":["HYPER"]}]}""",
            """{"actions":[{"t":"click","button":"quad"}]}""",
            """{"actions":["not an object"]}""",
            """not json""",
        )) {
            try {
                PlanJson.parse(bad)
                fail("expected refusal for $bad")
            } catch (_: PlanJson.PlanFormatException) {
            }
        }
    }

    @Test
    fun unparseableRiskIsHighAndWaitIsClamped() {
        val parsed = PlanJson.parse("""{"risk":"medium","actions":[{"t":"wait","ms":99999}]}""")
        assertEquals(Risk.HIGH, parsed.risk)
        assertEquals(Action.Wait(PlanJson.MAX_WAIT_MILLIS), parsed.actions[0])
    }

    @Test
    fun actionCapHolds() {
        val many = (1..60).joinToString(",") { """{"t":"wait","ms":1}""" }
        assertEquals(PlanJson.MAX_ACTIONS, PlanJson.parse("""{"actions":[$many]}""").actions.size)
    }

    @Test
    fun keyAliasesCoverWhatModelsReachFor() {
        assertEquals(CH9329.Key.ENTER, PlanJson.keyFor("Return"))
        assertEquals(CH9329.Key.ESCAPE, PlanJson.keyFor("esc"))
        assertEquals(CH9329.Key.FORWARD_DELETE, PlanJson.keyFor("Del"))
        assertEquals(CH9329.Key.UP_ARROW, PlanJson.keyFor("up"))
        assertEquals(CH9329.Key.PAGE_DOWN, PlanJson.keyFor("PageDown"))
        assertEquals(CH9329.Key.FOUR, PlanJson.keyFor("4"))
        assertEquals(CH9329.Key.F5, PlanJson.keyFor("f5"))
        assertNull(PlanJson.keyFor("cmd"))
        assertEquals(CH9329.Modifiers.LEFT_GUI or CH9329.Modifiers.LEFT_SHIFT, PlanJson.modifiersFor(listOf("Cmd", "shift")))
    }

    @Test
    fun requestCarriesTheContract() {
        val text = PlanJson.request(
            reqId = "01J8Z6K9Q0V6X4R2P8N3M7T5W1", mode = PlanJson.Mode.HANDS_FREE, instruction = "open a terminal",
            history = List(10) { Exchange("i$it", "s", "a") }, imageWidth = 1024, imageHeight = 768, imageBytes = 90000,
        )
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(1, root["v"]!!.jsonPrimitive.content.toInt())
        assertEquals("handsfree", root["mode"]!!.jsonPrimitive.content)
        assertEquals("history is capped", PlanJson.MAX_HISTORY, root["history"]!!.jsonArray.size)
        assertEquals("i9", root["history"]!!.jsonArray.last().jsonObject["instruction"]!!.jsonPrimitive.content)
        assertEquals("rel-only", root["caps"]!!.jsonObject["mouse"]!!.jsonPrimitive.content)
        assertEquals(CH9329.Key.entries.size, root["caps"]!!.jsonObject["keys"]!!.jsonArray.size)
        assertEquals(90000, root["image"]!!.jsonObject["bytes"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun replyRowUnpacksPlanAndMetering() {
        val reply = PlanJson.reply(
            listOf("plan", "req_id", "error", "provider", "model", "tokens_in", "tokens_out", "duration_ms"),
            listOf(plan, "01J8Z6K9Q0V6X4R2P8N3M7T5W1", null, "mock", "mock-1", 91L, 40L, 12L),
        )
        assertEquals(8, reply.plan!!.actions.size)
        assertNull(reply.error)
        assertEquals("mock-1", reply.model)
        assertEquals(91L, reply.tokensIn)

        val failed = PlanJson.reply(listOf("plan", "error", "provider", "model"), listOf(null, "boom", "x", "y"))
        assertNull(failed.plan)
        assertEquals("boom", failed.error)
    }

    @Test
    fun summaryDescribesWhatWasDone() {
        assertEquals(
            "key GUI+SPACE, wait, type 'terminal\n', key ENTER, click right, move, scroll",
            PlanJson.parse(plan).summary(),
        )
    }
}

class MultiStepContractTest {

    @Test
    fun observeAndThinkAreParsedAndContinuationIsDerived() {
        val plan = PlanJson.parse(
            """{"observe":"Terminal is open.","think":"List the files next.","say":"Listing.","done":false,"risk":"low",
                "actions":[{"t":"type","text":"ls\n"}]}""",
        )
        assertEquals("Terminal is open.", plan.observe)
        assertEquals("List the files next.", plan.think)
        assertTrue("actions + not done = the task continues", plan.continues)
        assertFalse(plan.asksQuestion)

        val question = PlanJson.parse("""{"say":"Which file?","done":false,"risk":"low","actions":[]}""")
        assertTrue(question.asksQuestion)
        assertFalse(question.continues)

        val finished = PlanJson.parse("""{"say":"Done.","done":true,"risk":"low","actions":[]}""")
        assertFalse(finished.continues)
        assertFalse(finished.asksQuestion)
    }

    @Test
    fun requestCarriesStepAndObservedHistory() {
        val text = PlanJson.request(
            reqId = "01J8Z6K9Q0V6X4R2P8N3M7T5W1", mode = PlanJson.Mode.SNAP, instruction = "open a terminal",
            history = listOf(Exchange("open a terminal", "Opening.", "key GUI+SPACE", observe = "desktop, no terminal")),
            imageWidth = 1024, imageHeight = 768, imageBytes = 90000, step = 3,
        )
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(3, root["step"]!!.jsonPrimitive.content.toInt())
        assertEquals("desktop, no terminal", root["history"]!!.jsonArray[0].jsonObject["observe"]!!.jsonPrimitive.content)

        val capped = Json.parseToJsonElement(
            PlanJson.request("01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x", emptyList(), 1, 1, 1, step = 999),
        ).jsonObject
        assertEquals(PlanJson.MAX_STEPS, capped["step"]!!.jsonPrimitive.content.toInt())
    }

    // -- Addendum H: the far end's capabilities travel with the request ----

    @Test
    fun requestCarriesTheFarEndsRolesAndMouseTracksThem() {
        val flipper = Capabilities(
            roles = mapOf(Role.KEYBOARD_BOOT to RoleState.FORWARDS, Role.POINTER_RELATIVE to RoleState.ABSENT),
            notes = mapOf(Role.POINTER_RELATIVE to "not demonstrated on this bridge"),
            impl = "Flipper",
        )
        val root = Json.parseToJsonElement(
            PlanJson.request("01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x", emptyList(), 1, 1, 1, caps = flipper),
        ).jsonObject
        val caps = root["caps"]!!.jsonObject
        // The field that told the planner a Flipper had a pointer until
        // 2026-09-12 is now a projection of the role, not a constant.
        assertEquals("none", caps["mouse"]!!.jsonPrimitive.content)
        assertEquals("derived", caps["source"]!!.jsonPrimitive.content)
        assertEquals("Flipper", caps["impl"]!!.jsonPrimitive.content)
        val roles = caps["roles"]!!.jsonObject
        assertEquals("absent", roles["pointer.relative"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals("forwards", roles["keyboard.boot"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals("not demonstrated on this bridge", roles["pointer.relative"]!!.jsonObject["note"]!!.jsonPrimitive.content)
    }

    @Test
    fun withNothingKnownTheRequestMakesNoClaimAndKeepsTheOldBehaviour() {
        val root = Json.parseToJsonElement(
            PlanJson.request("01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x", emptyList(), 1, 1, 1),
        ).jsonObject
        val caps = root["caps"]!!.jsonObject
        assertNull(caps["roles"])
        assertEquals("rel-only", caps["mouse"]!!.jsonPrimitive.content)
    }

    @Test
    fun requestCarriesTheFrameAndWhetherTheScreenMoved() {
        val root = Json.parseToJsonElement(
            PlanJson.request(
                "01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x",
                listOf(Exchange("x", "s", "key ENTER", expect = "Spotlight opens", confirmed = Confirmed.NO, changed = false)),
                1, 1, 1, step = 2, frameId = "01FRAMEAAA", unchangedSinceStep = 1,
            ),
        ).jsonObject
        val image = root["image"]!!.jsonObject
        assertEquals("01FRAMEAAA", image["frame_id"]!!.jsonPrimitive.content)
        assertEquals(1, image["unchanged_since_step"]!!.jsonPrimitive.content.toInt())
        val past = root["history"]!!.jsonArray[0].jsonObject
        assertEquals("Spotlight opens", past["expect"]!!.jsonPrimitive.content)
        assertEquals("no", past["confirmed"]!!.jsonPrimitive.content)
        assertEquals("false", past["changed"]!!.jsonPrimitive.content)
    }

    @Test
    fun planCarriesTheFrameTheExpectationAndTheVerdict() {
        val plan = PlanJson.parse(
            """{"v":1,"req_id":"r","say":"Opening.","done":false,"risk":"low",
                "frame_id":"01FRAMEAAA","expect":"Spotlight is open","confirmed":"no",
                "actions":[{"t":"key","key":"SPACE","mods":["GUI"]}]}""",
        )
        assertEquals("01FRAMEAAA", plan.frameId)
        assertEquals("Spotlight is open", plan.expect)
        assertEquals(Confirmed.NO, plan.confirmed)
    }

    @Test
    fun anOlderServiceSendsNoneOfThemAndNothingBreaks() {
        val plan = PlanJson.parse(
            """{"v":1,"req_id":"r","say":"Opening.","done":false,"risk":"low","actions":[]}""",
        )
        assertEquals("", plan.frameId)
        assertEquals("", plan.expect)
        assertNull(plan.confirmed)
    }

    @Test
    fun unknownPlanFieldsAreIgnoredButUnknownActionsAreNot() {
        // This asymmetry is the whole compatibility story: new plan KEYS are
        // safe to deploy service-first, a new action TYPE is not. Adding one
        // is the change that must ship on both ends at once.
        val plan = PlanJson.parse(
            """{"v":1,"req_id":"r","say":"s","done":false,"risk":"low","actions":[],"invented_later":42}""",
        )
        assertEquals("s", plan.say)
        try {
            PlanJson.parse("""{"v":1,"req_id":"r","say":"s","done":false,"risk":"low","actions":[{"t":"teleport"}]}""")
            fail("an unknown action type must be refused, not ignored")
        } catch (e: PlanJson.PlanFormatException) {
            assertTrue(e.message!!.contains("teleport"))
        }
    }

    @Test
    fun whatTheServiceDroppedIsParsedAndHandedBackWithTheNextPhoto() {
        // Measured 2026-09-15: a lone GUI key was discarded three steps running
        // and the model, never told, planned it again each time.
        val reason = "action 0: key 'GUI' is a modifier, and a modifier cannot be pressed on its own"
        val plan = PlanJson.parse(
            """{"v":1,"req_id":"r","say":"s","done":false,"risk":"low","actions":[{"t":"wait","ms":500}],"dropped":["$reason"]}""",
        )
        assertEquals(listOf(reason), plan.dropped)

        val text = PlanJson.request(
            "01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x", emptyList(), 1, 1, 1,
            step = 1, previousDropped = plan.dropped,
        )
        val image = Json.parseToJsonElement(text).jsonObject["image"]!!.jsonObject
        assertEquals(reason, image["previous_dropped"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun noDropsMeansNoFieldEitherWay() {
        val plan = PlanJson.parse("""{"v":1,"req_id":"r","say":"s","done":false,"risk":"low","actions":[]}""")
        assertTrue(plan.dropped.isEmpty())
        val text = PlanJson.request("01J8Z6K9Q0V6X4R2P8N3M7T5W1", PlanJson.Mode.SNAP, "x", emptyList(), 1, 1, 1, step = 1)
        assertFalse(Json.parseToJsonElement(text).jsonObject["image"]!!.jsonObject.containsKey("previous_dropped"))
    }

    @Test
    fun dropsFromTheWireAreBounded() {
        val many = (1..20).joinToString(",") { "\"${"x".repeat(500)}\"" }
        val plan = PlanJson.parse("""{"v":1,"req_id":"r","say":"s","done":false,"risk":"low","actions":[],"dropped":[$many]}""")
        assertEquals(PlanJson.MAX_DROPPED, plan.dropped.size)
        assertTrue(plan.dropped.all { it.length == PlanJson.MAX_DROPPED_CHARS })
    }

    @Test
    fun aModifierAloneIsATapOfJustThatModifier() {
        val plan = PlanJson.parse("""{"actions":[{"t":"key","mods":["GUI"]},{"t":"key","key":"SUPER"},{"t":"key","key":null,"mods":["CTRL","ALT"]}]}""")
        assertEquals(Action.ModifierTap(CH9329.Modifiers.LEFT_GUI), plan.actions[0])
        assertEquals("a key named as a modifier taps it", Action.ModifierTap(CH9329.Modifiers.LEFT_GUI), plan.actions[1])
        assertEquals(Action.ModifierTap(CH9329.Modifiers.LEFT_CONTROL or CH9329.Modifiers.LEFT_ALT), plan.actions[2])
    }

    @Test
    fun aKeyActionWithNeitherKeyNorModsIsStillRefused() {
        try {
            PlanJson.parse("""{"actions":[{"t":"key"}]}""")
            fail("no key and no mods must not parse")
        } catch (expected: PlanJson.PlanFormatException) {
        }
    }

    @Test
    fun aPointIsTwoFractionsClampedToTheScreen() {
        val plan = PlanJson.parse("""{"actions":[{"t":"point","x":0.62,"y":0.4},{"t":"point","x":1.7,"y":-3}]}""")
        assertEquals(Action.Point(0.62, 0.4), plan.actions[0])
        assertEquals("clamped, not refused", Action.Point(1.0, 0.0), plan.actions[1])
    }

    @Test
    fun aPointWithoutUsableCoordinatesIsRefused() {
        for (bad in listOf("""{"t":"point","x":0.5}""", """{"t":"point","x":"left","y":0.5}""", """{"t":"point","x":"NaN","y":0.5}""")) {
            try {
                PlanJson.parse("""{"actions":[$bad]}""")
                fail("must not parse: $bad")
            } catch (expected: PlanJson.PlanFormatException) {
            }
        }
    }

    @Test
    fun theSummaryRemembersWhereItAimed() {
        val plan = PlanJson.parse("""{"actions":[{"t":"point","x":0.625,"y":0.4},{"t":"click","button":"left"}]}""")
        assertTrue(plan.summary().contains("point 0.63,0.40") || plan.summary().contains("point 0.62,0.40"))
    }
}
