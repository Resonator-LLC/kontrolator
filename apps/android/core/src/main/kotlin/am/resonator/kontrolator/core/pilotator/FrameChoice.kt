//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  FrameChoice.kt
//
//  Which photograph a pilotator step looks at, and what a spoken turn said —
//  the two rules of the control screen that are decisions rather than layout.
//
//  Pure, so it can be tested without a device.

package am.resonator.kontrolator.core.pilotator

object FrameChoice {

    /**
     * Whether this step plans from the frame the person froze.
     *
     * Only the FIRST look of a question. A step after that exists because
     * actions ran, so the screen has changed and the frozen photo is out of
     * date by construction. The first version used the frozen frame for every
     * step in snap mode, so a task started from a freeze would have planned
     * step 2, 3… from the picture taken before anything was pressed.
     */
    fun useFrozen(step: Int, hasFrozen: Boolean): Boolean = step == 0 && hasFrozen
}

object SpokenTurn {

    /**
     * The words of a hold-to-talk turn.
     *
     * Speech engines often return an empty final result when stopped by the
     * app rather than by silence, having already delivered the words as a
     * partial. After a release that partial IS the utterance; without a
     * release (the engine ended on its own) an empty result means nothing
     * was said.
     */
    fun finalUtterance(results: String?, lastPartial: String?, released: Boolean): String? {
        val final = results?.trim().orEmpty()
        if (final.isNotEmpty()) return final
        val partial = lastPartial?.trim().orEmpty()
        return if (released && partial.isNotEmpty()) partial else null
    }
}
