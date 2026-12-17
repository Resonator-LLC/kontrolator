//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The loop rules, which used to live only in the prompt. A prompt rule cannot
 * have a test that fails when it is false; these can.
 */
class StepGateTest {

    @Test
    fun aClearRunAdvances() {
        val gate = StepGate()
        repeat(5) {
            assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.YES, unchanged = false))
        }
    }

    @Test
    fun twoConsecutiveNoStops() {
        val gate = StepGate()
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.NO, unchanged = false))
        val decision = gate.evaluate(Confirmed.NO, unchanged = false)
        assertTrue("a second failed expectation stops the loop", decision is StepGate.Decision.Stop)
    }

    @Test
    fun aSuccessClearsTheRun() {
        val gate = StepGate()
        gate.evaluate(Confirmed.NO, unchanged = false)
        gate.evaluate(Confirmed.YES, unchanged = false)
        assertEquals("consecutive means consecutive", StepGate.Decision.Advance, gate.evaluate(Confirmed.NO, unchanged = false))
    }

    @Test
    fun unknownNeverCountsTowardsTheStopRule() {
        // "unknown" is a photo that could not tell — glare, a finger over the
        // lens. Counting it would stop the loop for the exact reason the state
        // exists to excuse.
        val gate = StepGate()
        gate.evaluate(Confirmed.NO, unchanged = false)
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.UNKNOWN, unchanged = false))
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.UNKNOWN, unchanged = false))
        val decision = gate.evaluate(Confirmed.NO, unchanged = false)
        assertTrue("but it does not clear the run either", decision is StepGate.Decision.Stop)
    }

    @Test
    fun aScreenThatNeverMovesStops() {
        val gate = StepGate()
        // The model's own "no" with the same route twice is the no-streak; use
        // a fresh route each time so only the unchanged rule can fire.
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.NO, unchanged = true))
        val decision = gate.evaluate(Confirmed.NO, unchanged = true)
        assertTrue(decision is StepGate.Decision.Stop)
    }

    @Test
    fun oneUnchangedFrameIsNotAFailure() {
        val gate = StepGate()
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.YES, unchanged = true))
        assertEquals("a slow app that then moves is not a stuck one", StepGate.Decision.Advance, gate.evaluate(Confirmed.YES, unchanged = false))
    }

    @Test
    fun anOlderServiceSendsNoVerdictAndTheLoopBehavesAsBefore() {
        val gate = StepGate()
        repeat(10) {
            assertEquals(StepGate.Decision.Advance, gate.evaluate(null, unchanged = false))
        }
    }

    @Test
    fun resetClearsBothCounters() {
        val gate = StepGate()
        gate.evaluate(Confirmed.NO, unchanged = true)
        gate.reset()
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.NO, unchanged = true))
    }

    // -- the Steam Deck regression, 2026-09-15 --------------------------------

    @Test
    fun aNewRouteAfterAFailureIsNotAStreak() {
        // Exactly the run that stopped: ESCAPE judged "no", DOWN judged "no",
        // and the model proposing TAB — a different approach. The old gate
        // halted here as "tried this twice" before TAB ever ran.
        val gate = StepGate()
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.NO, unchanged = false, route = "key DOWN_ARROW, wait"))
        assertEquals(
            "changing approach after a failure is the loop working",
            StepGate.Decision.Advance,
            gate.evaluate(Confirmed.NO, unchanged = true, route = "key TAB, wait"),
        )
    }

    @Test
    fun repeatingTheRouteThatJustFailedStops() {
        val gate = StepGate()
        gate.evaluate(Confirmed.NO, unchanged = false, route = "key TAB, wait")
        val decision = gate.evaluate(Confirmed.NO, unchanged = false, route = "key TAB, wait")
        assertTrue("the same failure twice is the rule", decision is StepGate.Decision.Stop)
    }

    @Test
    fun aScreenThatWillNotMoveUnderTheSameRouteStops() {
        val gate = StepGate()
        gate.evaluate(Confirmed.NO, unchanged = true, route = "key ENTER")
        val decision = gate.evaluate(Confirmed.NO, unchanged = true, route = "key ENTER")
        assertTrue(decision is StepGate.Decision.Stop)
    }

    @Test
    fun aNewRouteGetsALookBeforeNothingReachesItIsConcluded() {
        val gate = StepGate()
        gate.evaluate(Confirmed.UNKNOWN, unchanged = true, route = "key DOWN_ARROW")
        assertEquals(StepGate.Decision.Advance, gate.evaluate(Confirmed.UNKNOWN, unchanged = true, route = "key TAB"))
    }

    @Test
    fun anUnchangedHashNeverStopsATaskTheModelSaysIsProgressing() {
        // Baba Is You, 2026-09-15: the hash called real movement "unchanged".
        // If the model looking at the photo does not judge the step failed,
        // the hash alone must not end the task — however many times it says so.
        val gate = StepGate()
        repeat(6) {
            assertEquals(
                StepGate.Decision.Advance,
                gate.evaluate(Confirmed.UNKNOWN, unchanged = true, route = "key UP_ARROW"),
            )
        }
        repeat(6) {
            assertEquals(
                StepGate.Decision.Advance,
                gate.evaluate(Confirmed.YES, unchanged = true, route = "key RIGHT_ARROW"),
            )
        }
    }
}
