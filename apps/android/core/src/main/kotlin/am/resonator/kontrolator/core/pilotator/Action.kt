//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Action.kt
//
//  What the pilotator may do on the target, as the phone understands it.
//  The vocabulary is fixed on both ends (pilotator/schema.py mirrors this):
//  the service already clamped the plan, and PlanJson refuses anything
//  outside it again — the phone never executes a shape it did not expect.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.CH9329

sealed class Action {
    /** Spoken to the operator, not sent to the target. */
    data class Say(val text: String) : Action()

    /** Literal text via keystrokes; '\n' is Enter. */
    data class Type(val text: String) : Action()

    /** One key with modifiers held for just that press. */
    data class Key(val key: CH9329.Key, val modifiers: Int) : Action()

    /**
     * Modifiers alone, pressed and released with no key: a modifier-only
     * keyboard report, then an empty one. This is what a physical Super tap
     * sends, and on GNOME and Windows it opens the launcher.
     */
    data class ModifierTap(val modifiers: Int) : Action()

    data class Wait(val millis: Long) : Action()

    data class Click(val button: Int) : Action()

    /** Pointer to a spot on the target screen, as fractions of its width and height (0..1). */
    data class Point(val x: Double, val y: Double) : Action()

    /** Relative pointer nudge, in target pixels. */
    data class Move(val dx: Int, val dy: Int) : Action()

    /** Wheel notches; positive shows content further down (since 0.4.5; earlier builds: wheel up). */
    data class Scroll(val dy: Int) : Action()
}

enum class Risk { LOW, HIGH }

data class Plan(
    val reqId: String,
    val say: String,
    val done: Boolean,
    val risk: Risk,
    val actions: List<Action>,
    /** What the model saw — did the previous step work? Shown, and sent back as history. */
    val observe: String = "",
    /** Why it chose this step. Shown, never sent to the target. */
    val think: String = "",
    /**
     * Which photograph this plan was made from, echoed by the service. Empty
     * when the service does not stamp (an older one), which is what keeps a
     * new phone working against it.
     */
    val frameId: String = "",
    /**
     * What this step's actions should make the screen show. The NEXT turn is
     * judged against it, so the loop checks a claim rather than trusting a
     * memory.
     */
    val expect: String = "",
    /**
     * The model's verdict on the PREVIOUS step's [expect], from this photo.
     * Null only at step 0, or from a service that does not send one.
     */
    val confirmed: Confirmed? = null,
    /**
     * What the service removed from the model's plan, in its words. Sent back
     * beside the next photo: a discarded action is the one fact about a step
     * the photograph cannot show. Empty from a service that does not send it.
     */
    val dropped: List<String> = emptyList(),
) {
    /**
     * A plan with work left: the phone runs it, looks again and asks for the
     * next step. No actions and not done = the pilotator is asking a question.
     */
    val continues: Boolean get() = !done && actions.isNotEmpty()
    val asksQuestion: Boolean get() = !done && actions.isEmpty()

    /** One line for the request history — what was DONE, not what was said. */
    fun summary(): String = actions.mapNotNull { action ->
        when (action) {
            is Action.Type -> "type '${action.text.take(40)}'"
            is Action.Key -> "key " + (PlanJson.modifierNames(action.modifiers) + action.key.name).joinToString("+")
            is Action.ModifierTap -> "key " + PlanJson.modifierNames(action.modifiers).joinToString("+")
            is Action.Click -> "click ${PlanJson.buttonName(action.button)}"
            // Where it aimed, so the next turn can correct ("cursor left of the button").
            is Action.Point -> "point %.2f,%.2f".format(java.util.Locale.ROOT, action.x, action.y)
            is Action.Move -> "move"
            is Action.Scroll -> "scroll"
            is Action.Wait -> "wait"
            is Action.Say -> null
        }
    }.joinToString(", ").take(400)
}

/** One earlier step, sent back so the model has the task's context. */
data class Exchange(
    val instruction: String,
    val say: String,
    val actionsSummary: String,
    val observe: String = "",
    /** What that step promised its actions would produce. */
    val expect: String = "",
    /** The verdict the NEXT step returned on that promise. */
    val confirmed: Confirmed? = null,
    /** Whether the screen looked different afterwards. Null = not measured. */
    val changed: Boolean? = null,
)

/** The service's metering fields, surfaced for diagnostics. */
data class PilotatorReply(
    val plan: Plan?,
    val error: String?,
    val provider: String,
    val model: String,
    val tokensIn: Long,
    val tokensOut: Long,
    val serverMillis: Long,
    /** `no_credits` (the wallet is empty, no plan), `provider` (the model failed), or null. */
    val errorKind: String? = null,
    /** Turns left after this turn; null from a service or backend with no wallet. */
    val balance: Turns? = null,
    /** True when the wallet was charged (false on a retry or a refused turn). */
    val charged: Boolean = false,
)
