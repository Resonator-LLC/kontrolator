//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  StepGate.kt
//
//  Whether the loop may take another step — the rules that must not live in a
//  prompt.
//
//  The service already refuses a `done` its own verdict contradicts, so the
//  worst failure (an agent that "still incorrectly concludes that the goal was
//  achieved") is caught before the plan arrives. What only the phone can do is
//  count: it owns the loop, so it is the only place that knows this is the
//  second "no" in a row, or the third photograph in a row showing nothing new.
//
//  A prompt rule cannot have a test that fails when it is false — it is a hope,
//  not an invariant (Addendum C.4). The prompt still states these rules so the
//  model cooperates rather than fights; this enforces them.
//
//  Pure, so it can be tested without a device.

package am.resonator.kontrolator.core.pilotator

/** The verdict a plan carries on the PREVIOUS step's expectation. */
enum class Confirmed(val wire: String) {
    YES("yes"), NO("no"), UNKNOWN("unknown");

    companion object {
        fun fromWire(raw: String?): Confirmed? = when (raw?.trim()?.lowercase()) {
            "yes" -> YES
            "no" -> NO
            "unknown" -> UNKNOWN
            else -> null
        }
    }
}

class StepGate(
    /** Consecutive "no" verdicts before the loop stops and asks. */
    private val maxConsecutiveNo: Int = MAX_CONSECUTIVE_NO,
    /** Consecutive photographs showing nothing new before it stops. */
    private val maxConsecutiveUnchanged: Int = MAX_CONSECUTIVE_UNCHANGED,
) {
    sealed class Decision {
        /** Run the plan and continue the loop. */
        data object Advance : Decision()

        /** Stop the task and tell the person why. */
        data class Stop(val reason: String) : Decision()
    }

    private var consecutiveNo = 0
    private var consecutiveUnchanged = 0
    private var lastRoute: String? = null

    fun reset() {
        consecutiveNo = 0
        consecutiveUnchanged = 0
        lastRoute = null
    }

    /**
     * Called once per plan, before it runs.
     *
     * [unchanged] is whether the photograph this plan was made from looked the
     * same as the previous step's.
     */
    fun evaluate(confirmed: Confirmed?, unchanged: Boolean, route: String? = null): Decision {
        // A failure only builds a streak when the model is about to REPEAT
        // what just failed. The first version counted any two failures in a
        // row, and on the Steam Deck (2026-09-15) it stopped a task at the very
        // moment the model had noticed "arrows are being swallowed" and
        // proposed Tab instead: two different routes, each tried once, halted
        // as "tried this twice". Changing approach after a failure is the loop
        // working. The rule the prompt states — the SAME failure twice — is
        // the rule enforced here.
        val repeating = route != null && route == lastRoute
        if (route != null) lastRoute = route
        when (confirmed) {
            Confirmed.NO -> consecutiveNo = if (repeating || route == null) consecutiveNo + 1 else 1
            Confirmed.YES -> consecutiveNo = 0
            // "unknown" means the photograph could not tell — glare, a finger
            // over the lens, the camera pointed away. That is not a failure
            // and must not count towards the stop rule. It DOES consume a
            // step, which the caller's own cap handles: without that, an
            // unreadable camera — the exact case "unknown" exists for — loops
            // forever.
            Confirmed.UNKNOWN, null -> Unit
        }
        // Same reasoning for a screen that will not move: a new route deserves
        // a look before "nothing is reaching it" is concluded.
        // "Unchanged" is a coarse camera comparison and it has been WRONG: on a
        // Steam Deck it scored Baba Is You's character walking several tiles as
        // no change at all. So it may only build a stop streak when the model,
        // looking at the photo itself, also judged the step failed — the hash
        // corroborates a verdict, it never replaces one.
        consecutiveUnchanged = when {
            !unchanged || confirmed != Confirmed.NO -> 0
            repeating || route == null -> consecutiveUnchanged + 1
            else -> 1
        }

        if (consecutiveNo >= maxConsecutiveNo) {
            return Decision.Stop(
                "I have tried this twice and the screen still does not show what I expected."
            )
        }
        if (consecutiveUnchanged >= maxConsecutiveUnchanged) {
            return Decision.Stop(
                "Nothing on the screen has changed for $consecutiveUnchanged steps — " +
                    "what I am sending does not seem to reach it."
            )
        }
        return Decision.Advance
    }

    companion object {
        // Mirrors schema.MAX_CONSECUTIVE_NO / MAX_CONSECUTIVE_UNCHANGED.
        const val MAX_CONSECUTIVE_NO = 2
        const val MAX_CONSECUTIVE_UNCHANGED = 2
    }
}
