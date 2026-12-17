//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Capabilities.kt
//
//  What the far end can actually do, as a value rather than a constant.
//
//  Addendum H (docs/ble-protocol.md) makes bridge awareness mandatory in both
//  directions: a tentacle reports what it sees and what it can do, and the
//  host asks only for what it will get. This is the host half on the phone,
//  and it exists because of a measured failure: on 2026-09-12 the pilotator
//  planned pointer actions for a Flipper bridge that never moved the pointer,
//  while `request()` told the planner `mouse = "rel-only"` as a hardcoded
//  string. Every layer reported success and it took two hours at the desk.
//
//  Mirrors pilotator/capabilities.py. The projection is pinned by the shared
//  golden vectors in pilotator/testdata/capability_vectors.json, which BOTH test
//  suites read — so the two implementations drifting apart fails a test.
//
//  TWO STAGES, ONE INTERFACE. Today `derivedFrom` infers from the GET_INFO
//  version byte and the status bits, which is all the phone can know until
//  tentacles ship a real report; `fromReport` will parse that report when they
//  do. Everything above this type sees one shape either way.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.BridgeInfo
import am.resonator.kontrolator.core.BridgeStatus

/** Addendum H.1's role names, verbatim. */
enum class Role(val wire: String) {
    KEYBOARD_BOOT("keyboard.boot"),
    POINTER_RELATIVE("pointer.relative"),
    POINTER_ABSOLUTE("pointer.absolute"),
    CONSUMER("consumer"),
}

/**
 * Addendum H.2 §3: THREE states, not two. `DEGRADED` is a capability that
 * works in a reduced form the tentacle names — a host may use it only as
 * described and never as equivalent to [FORWARDS]. Collapsing it either way
 * is the conflation H.2 was written to correct.
 */
enum class RoleState(val wire: String) {
    FORWARDS("forwards"),
    DEGRADED("degraded"),
    ABSENT("absent"),
}

/**
 * Where a report came from. H.1 earns `forwards` only from a write the kernel
 * accepted; a phone inferring from an identity byte has not earned that and
 * must say so, or it launders an inference into a declaration.
 *
 * A per-REPORT flag rather than a per-role supported/verified pair: H.1
 * rejected the pair because a two-valued answer invites a host to trust the
 * optimistic half, and that objection does not apply to a flag qualifying the
 * whole document.
 */
enum class Source(val wire: String) { DERIVED("derived"), DECLARED("declared") }

data class Capabilities(
    val roles: Map<Role, RoleState>,
    val notes: Map<Role, String> = emptyMap(),
    val source: Source = Source.DERIVED,
    val impl: String = "unknown",
    val version: Int = CAPS_VERSION,
    /**
     * False when there is nothing to report — no link yet. Kept distinct from
     * "every role absent", which is a real claim about a real tentacle. The
     * request then omits `caps.roles` entirely and the service falls back to
     * exactly its previous behaviour.
     */
    val present: Boolean = true,
) {
    fun state(role: Role): RoleState = roles[role] ?: RoleState.ABSENT

    fun note(role: Role): String = notes[role].orEmpty()

    /**
     * The legacy `caps.mouse` field, now a projection of one role rather than
     * a second truth. One truth, two consumers.
     *
     * When nothing is known ([present] false) it keeps its historical value:
     * an absent REPORT is not a report of absence, and a caller that has not
     * been taught about capabilities yet must get exactly the old behaviour
     * rather than silently losing the pointer.
     */
    val mouseWire: String
        get() = when {
            !present -> "rel-only"
            state(Role.POINTER_RELATIVE) == RoleState.ABSENT -> "none"
            else -> "rel-only"
        }

    companion object {
        const val CAPS_VERSION = 1
        const val MAX_NOTE = 80

        /** Nothing known yet: claims nothing, and says nothing on the wire. */
        fun unknown(): Capabilities = Capabilities(emptyMap(), present = false)

        /**
         * STAGE 1 — what the phone can honestly infer today, from the GET_INFO
         * version byte and the status bits it already decodes.
         *
         * `absPointerDegraded` (0x40) and `lastWriteHadInvalidFrames` (0x80)
         * have been decoded in ControlLink.kt and consumed by nothing since
         * they were written. They are this function's inputs, which is the
         * smallest available proof that this is the right shape.
         */
        fun derivedFrom(info: BridgeInfo?, status: BridgeStatus?): Capabilities {
            if (info == null) return unknown()
            val roles = mutableMapOf<Role, RoleState>()
            val notes = mutableMapOf<Role, String>()

            roles[Role.KEYBOARD_BOOT] = RoleState.FORWARDS
            when (info.implementation) {
                is BridgeInfo.Implementation.PiGadget,
                is BridgeInfo.Implementation.NanoKvmChip -> {
                    roles[Role.POINTER_RELATIVE] = RoleState.FORWARDS
                    if (status?.absPointerDegraded == true) {
                        roles[Role.POINTER_ABSOLUTE] = RoleState.DEGRADED
                        notes[Role.POINTER_ABSOLUTE] = "the bridge reports absolute pointing degraded to relative"
                    } else {
                        roles[Role.POINTER_ABSOLUTE] = RoleState.FORWARDS
                    }
                }
                // The phone's own HID service offers keyboard and relative
                // mouse (HidDescriptors.kt), and no absolute collection.
                is BridgeInfo.Implementation.PhoneHid -> {
                    roles[Role.POINTER_RELATIVE] = RoleState.FORWARDS
                    // Since 0.4.4 the phone registers the absolute collection (report ID 3).
                    roles[Role.POINTER_ABSOLUTE] = RoleState.FORWARDS
                }
                // Measured 2026-09-12: 47 mouse frames left the app into a
                // Flipper link and the iPad's pointer never moved, with
                // AssistiveTouch on. Where they were lost is NOT established
                // (Addendum H.2 §1), so this is not a claim about the
                // firmware — it is H.1's own rule that a role is `forwards`
                // only once demonstrated, and this one has not been.
                is BridgeInfo.Implementation.Flipper -> {
                    roles[Role.POINTER_RELATIVE] = RoleState.ABSENT
                    roles[Role.POINTER_ABSOLUTE] = RoleState.ABSENT
                    notes[Role.POINTER_RELATIVE] = "not demonstrated on this bridge"
                }
                // An implementation we have never met claims nothing beyond
                // the keyboard every bridge answers GET_INFO about.
                is BridgeInfo.Implementation.Unknown -> {
                    roles[Role.POINTER_RELATIVE] = RoleState.ABSENT
                    roles[Role.POINTER_ABSOLUTE] = RoleState.ABSENT
                }
            }

            // An observation, never a capability state: "my last write had
            // frames I refused" says nothing about which roles exist.
            if (status?.lastWriteHadInvalidFrames == true) {
                notes[Role.KEYBOARD_BOOT] = "the bridge refused part of a recent write"
            }

            return Capabilities(
                roles = roles,
                notes = notes,
                source = Source.DERIVED,
                impl = info.implementation.label,
            )
        }
    }
}
