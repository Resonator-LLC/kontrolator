//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameChoiceTest {

    @Test
    fun theFirstLookUsesTheFrozenFrame() {
        assertTrue(FrameChoice.useFrozen(step = 0, hasFrozen = true))
    }

    @Test
    fun aStepAfterActionsNeverUsesTheFrozenFrame() {
        // The screen changed because keys were pressed; the freeze predates them.
        for (step in 1..15) assertFalse(FrameChoice.useFrozen(step, hasFrozen = true))
    }

    @Test
    fun nothingFrozenMeansLive() {
        assertFalse(FrameChoice.useFrozen(step = 0, hasFrozen = false))
    }

    @Test
    fun aFinalResultWins() {
        assertEquals("open the launcher", SpokenTurn.finalUtterance(" open the launcher ", "open the", released = true))
    }

    @Test
    fun anEmptyResultAfterReleaseUsesTheLastPartial() {
        assertEquals("open the launcher", SpokenTurn.finalUtterance("", "open the launcher", released = true))
        assertEquals("open the launcher", SpokenTurn.finalUtterance(null, "open the launcher", released = true))
    }

    @Test
    fun anEmptyResultWithoutReleaseIsSilence() {
        assertNull(SpokenTurn.finalUtterance("", "stray partial", released = false))
        assertNull(SpokenTurn.finalUtterance(null, null, released = true))
    }
}
