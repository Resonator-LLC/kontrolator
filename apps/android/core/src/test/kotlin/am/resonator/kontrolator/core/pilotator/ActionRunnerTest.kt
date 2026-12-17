//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ActionRunnerTest.kt
//
//  The plan executor against a link that only records, on virtual time.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.CH9329
import am.resonator.kontrolator.core.InputCoordinator
import am.resonator.kontrolator.core.RecordingLink
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionRunnerTest {

    private fun plan(vararg actions: Action, risk: Risk = Risk.LOW) =
        Plan(reqId = "01J8Z6K9Q0V6X4R2P8N3M7T5W1", say = "", done = true, risk = risk, actions = actions.toList())

    @Test
    fun typingSendsPacedPressReleasePairs() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Type("hi\n")))
        advanceUntilIdle()

        val frames = link.keyboardFrames
        // h down/up, i down/up, enter down/up = 6 frames
        assertEquals(6, frames.size)
        assertEquals(CH9329.Key.H.usage, frames[0][7].toInt())
        assertEquals(0, frames[1][7].toInt())
        assertEquals(CH9329.Key.I.usage, frames[2][7].toInt())
        assertEquals(CH9329.Key.ENTER.usage, frames[4][7].toInt())
        assertEquals("the key must come back up", 0, frames[5][7].toInt())
        assertFalse(runner.running.value)
    }

    @Test
    fun keyChordCarriesModifiersForThatPressOnly() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Key(CH9329.Key.SPACE, CH9329.Modifiers.LEFT_GUI)))
        advanceUntilIdle()

        val frames = link.keyboardFrames
        assertEquals(CH9329.Modifiers.LEFT_GUI, frames[0][5].toInt())
        assertEquals(CH9329.Key.SPACE.usage, frames[0][7].toInt())
        assertEquals("modifier released with the key", 0, frames[1][5].toInt())
        assertEquals(0, input.latchedModifiers.value)
    }

    @Test
    fun operatorLatchesAreClearedBeforeAPlanRuns() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        input.toggleModifier(CH9329.Modifiers.LEFT_SHIFT)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Type("a")))
        advanceUntilIdle()

        assertEquals(0, input.latchedModifiers.value)
        val typed = link.keyboardFrames.first { it[7].toInt() == CH9329.Key.A.usage }
        assertEquals("no leaked shift: 'a' stays lowercase", 0, typed[5].toInt())
    }

    @Test
    fun clicksMovesAndScrollsReachTheLink() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this).apply { sensitivity = 2.0; scrollSensitivity = 0.5 }
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Click(CH9329.MouseButtons.RIGHT), Action.Move(100, -30), Action.Scroll(3)))
        advanceUntilIdle()

        val events = link.mouseEvents
        assertEquals(listOf(0x02, 0x00), events.take(2).map { it.buttons })
        assertEquals("model pixels arrive unscaled", 100, events.sumOf { it.dx })
        assertEquals(-30, events.sumOf { it.dy })
        assertEquals("dy > 0 shows content further down: 3 notches toward the person + 1 primer", -4, events.sumOf { it.wheel })
        assertEquals("a primer notch, then one report with all three", listOf(-1, -3), events.filter { it.wheel != 0 }.map { it.wheel })
    }

    @Test
    fun aScrollIsAPrimerThenOneReport() = runTest {
        // GTK drops the first wheel report after a device change (2026-10-05).
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Scroll(-10)))
        advanceUntilIdle()

        val wheel = link.mouseEvents.filter { it.wheel != 0 }
        assertEquals("the primer the host may eat, then all ten in one report", listOf(1, 10), wheel.map { it.wheel })
    }

    @Test
    fun aPointIsOneAbsoluteFrameAtThatFractionOfTheScreen() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Point(0.5, 0.25), Action.Click(CH9329.MouseButtons.LEFT)))
        advanceUntilIdle()

        val abs = link.frames.filter { it.size == 13 && it[3] == 0x04.toByte() }
        assertEquals("one MOUSE_ABS frame", 1, abs.size)
        val x = (abs[0][7].toInt() and 0xFF) or ((abs[0][8].toInt() and 0xFF) shl 8)
        val y = (abs[0][9].toInt() and 0xFF) or ((abs[0][10].toInt() and 0xFF) shl 8)
        assertEquals(2048, x)
        assertEquals(1024, y)
        assertEquals("then a click where it points", listOf(0x01, 0x00), link.mouseEvents.take(2).map { it.buttons })
    }

    @Test
    fun waitIsClampedAndCancellationReleasesEverything() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)
        val events = mutableListOf<ActionRunner.Event>()
        val collector = launch { runner.events.collect { events.add(it) } }

        runner.run(plan(Action.Wait(999_999), Action.Type("never")))
        advanceTimeBy(1_000)
        assertTrue(runner.running.value)
        runner.cancel()
        advanceUntilIdle()

        assertFalse(runner.running.value)
        assertTrue(link.keyboardFrames.isEmpty())
        assertTrue("cancel must release everything", link.releaseAllCount >= 2)
        assertTrue(events.any { it is ActionRunner.Event.Cancelled })
        collector.cancel()
    }

    @Test
    fun unmappableCharactersAreSkippedNotFatal() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)
        val events = mutableListOf<ActionRunner.Event>()
        val collector = launch { runner.events.collect { events.add(it) } }

        runner.run(plan(Action.Type("a€b")))
        advanceUntilIdle()

        assertEquals(4, link.keyboardFrames.size) // a, b
        assertTrue(events.any { it is ActionRunner.Event.Skipped })
        assertTrue(events.last() is ActionRunner.Event.Finished)
        collector.cancel()
    }

    @Test
    fun aNewPlanCancelsTheRunningOne() = runTest {
        val link = RecordingLink()
        val input = InputCoordinator(link, this)
        val runner = ActionRunner(input, this)

        runner.run(plan(Action.Wait(5_000), Action.Type("first")))
        advanceTimeBy(100)
        runner.run(plan(Action.Type("second")))
        advanceUntilIdle()

        val typed = link.keyboardFrames.map { it[7].toInt() }.filter { it != 0 }
        val expected = "second".map { CH9329.usageFor(it)!!.key.usage }
        assertEquals(expected, typed)
    }
}
