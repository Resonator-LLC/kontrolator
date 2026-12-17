//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.BridgeInfo
import am.resonator.kontrolator.core.BridgeStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The capability projection on the phone, and the shared contract with the
 * service (pilotator/capabilities.py). See ble-protocol.md Addendum H.
 */
class CapabilitiesTest {

    /**
     * THE DRIFT GUARD. The same golden file the Python suite reads
     * (pilotator/test_capabilities.py), so the two implementations disagreeing
     * fails here. A configured directory must contain the complete export.
     */
    @Test
    fun sharedVectorsProjectIdentically() {
        val file = serviceFixture("capability_vectors.json")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val vectors = root["vectors"]!!.jsonArray
        assertTrue("the golden file lost vectors", vectors.size >= 8)

        for (element in vectors) {
            val vector = element.jsonObject
            val name = vector["name"]!!.jsonPrimitive.content
            if (vector["executor"]!!.jsonPrimitive.content != "hid") continue
            val caps = fromVectorJson(vector["caps"]!!.jsonObject)
            val want = vector["actions"]!!.jsonArray.map { it.jsonPrimitive.content }
            // The phone does not build the action list — the service does, from
            // what the phone reports. What must match is the ROLE STATE that
            // the service projects from, so assert the projection's input.
            val pointerOffered = want.contains("click")
            assertEquals("$name: pointer availability disagrees with the service's projection", pointerOffered, caps.state(Role.POINTER_RELATIVE) != RoleState.ABSENT)
            val keyboardOffered = want.contains("key")
            assertEquals("$name: keyboard availability disagrees with the service's projection", keyboardOffered, caps.state(Role.KEYBOARD_BOOT) != RoleState.ABSENT)
        }
    }

    /** The vector file's `caps` block, as the phone would have produced it. */
    private fun fromVectorJson(caps: JsonObject): Capabilities {
        val rolesJson = caps["roles"]?.jsonObject
            ?: return Capabilities(
                roles = mapOf(
                    Role.KEYBOARD_BOOT to RoleState.FORWARDS,
                    Role.POINTER_RELATIVE to
                        if (caps["mouse"]?.jsonPrimitive?.content == "none") RoleState.ABSENT else RoleState.FORWARDS,
                ),
                present = false,
            )
        val roles = mutableMapOf<Role, RoleState>()
        for ((key, value) in rolesJson) {
            val role = Role.entries.firstOrNull { it.wire == key } ?: continue
            val wire = value.jsonObject["state"]?.jsonPrimitive?.content
            roles[role] = RoleState.entries.firstOrNull { it.wire == wire } ?: RoleState.ABSENT
        }
        return Capabilities(roles = roles)
    }

    // -- stage 1: what the phone can honestly infer today ------------------

    @Test
    fun flipperDeclaresNoPointerBecauseNoneHasBeenDemonstrated() {
        val caps = Capabilities.derivedFrom(
            BridgeInfo(BridgeInfo.Implementation.Flipper, targetConnected = true), null,
        )
        assertEquals(RoleState.FORWARDS, caps.state(Role.KEYBOARD_BOOT))
        assertEquals(RoleState.ABSENT, caps.state(Role.POINTER_RELATIVE))
        assertEquals("none", caps.mouseWire)
    }

    @Test
    fun piGadgetForwardsKeyboardAndPointer() {
        val caps = Capabilities.derivedFrom(
            BridgeInfo(BridgeInfo.Implementation.PiGadget, targetConnected = true), BridgeStatus(0x01),
        )
        assertEquals(RoleState.FORWARDS, caps.state(Role.POINTER_RELATIVE))
        assertEquals(RoleState.FORWARDS, caps.state(Role.POINTER_ABSOLUTE))
        assertEquals("rel-only", caps.mouseWire)
    }

    @Test
    fun absPointerDegradedIsDegradedNotForwardsAndNotAbsent() {
        // Addendum H.2 section 3: three states. Bit 0x40 has been decoded in
        // ControlLink.kt and read by nothing since it was written.
        val caps = Capabilities.derivedFrom(
            BridgeInfo(BridgeInfo.Implementation.PiGadget, targetConnected = true), BridgeStatus(0x41),
        )
        assertEquals(RoleState.DEGRADED, caps.state(Role.POINTER_ABSOLUTE))
        assertTrue("a degraded role must name its reduced form", caps.note(Role.POINTER_ABSOLUTE).isNotBlank())
        assertEquals("the relative pointer is unaffected", RoleState.FORWARDS, caps.state(Role.POINTER_RELATIVE))
    }

    @Test
    fun invalidFramesIsAnObservationNotACapability() {
        val caps = Capabilities.derivedFrom(
            BridgeInfo(BridgeInfo.Implementation.PiGadget, targetConnected = true), BridgeStatus(0x81),
        )
        assertEquals("a refused write does not remove a role", RoleState.FORWARDS, caps.state(Role.KEYBOARD_BOOT))
        assertTrue(caps.note(Role.KEYBOARD_BOOT).isNotBlank())
    }

    @Test
    fun everyDerivedReportSaysSoRatherThanClaiming() {
        val implementations = listOf(
            BridgeInfo.Implementation.PiGadget,
            BridgeInfo.Implementation.NanoKvmChip,
            BridgeInfo.Implementation.Flipper,
            BridgeInfo.Implementation.PhoneHid,
            BridgeInfo.Implementation.Unknown(0x99),
        )
        for (implementation in implementations) {
            val caps = Capabilities.derivedFrom(BridgeInfo(implementation, targetConnected = true), null)
            assertEquals("$implementation: stage 1 never declares", Source.DERIVED, caps.source)
        }
    }

    @Test
    fun noBridgeMeansNoClaimAtAll() {
        val caps = Capabilities.derivedFrom(null, null)
        assertTrue("an absent report is not a report of absence", !caps.present)
        assertTrue(caps.roles.isEmpty())
        assertEquals("an un-taught caller keeps exactly the old behaviour", "rel-only", caps.mouseWire)
    }

    @Test
    fun anUnknownBridgeClaimsOnlyTheKeyboardItAnswered() {
        val caps = Capabilities.derivedFrom(
            BridgeInfo(BridgeInfo.Implementation.Unknown(0x7F), targetConnected = true), null,
        )
        assertEquals(RoleState.FORWARDS, caps.state(Role.KEYBOARD_BOOT))
        assertEquals(RoleState.ABSENT, caps.state(Role.POINTER_RELATIVE))
    }
}
