// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.InputCoordinator
import am.resonator.kontrolator.core.RecordingLink
import am.resonator.kontrolator.pilotator.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerTest {
    private class Fixture(scope: CoroutineScope) : TaskBackend {
        val link = RecordingLink()
        var captures = 0
        var calls = 0
        var mismatch = false
        val controller = PilotatorController(
            backend = { this },
            frames = { FrameSource { Frame(byteArrayOf(1), 1, 1, "frame" + ++captures) } },
            runner = ActionRunner(InputCoordinator(link, scope), scope),
            scope = scope, appVersion = "0.5.0",
        )
        override val ready = true
        override suspend fun prepare() = Result.success(Unit)
        override suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply> {
            calls++
            val plan = Plan("req", "", calls > 1, if (calls == 1) Risk.LOW else Risk.HIGH,
                listOf(Action.Type("a")), frameId = if (mismatch) "stale" else "frame$captures")
            return Result.success(PilotatorReply(plan, null, "test", "test", 0, 0, 0))
        }
    }

    private fun exercise(block: TestScope.(Fixture) -> Unit) = runTest {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try { block(Fixture(scope)) } finally { scope.cancel() }
    }

    @Test fun snapWaitsForReviewAndHighRiskContinuationNeedsConfirmation() = exercise { f ->
        f.controller.captureSnapshot()
        runCurrent()
        f.controller.snap("type")
        runCurrent()
        assertTrue(f.controller.state.value is PilotatorController.State.Preview)
        assertTrue(f.link.frames.isEmpty())
        f.controller.runPreview()
        advanceTimeBy(500)
        assertEquals(1, f.captures)
        advanceUntilIdle()
        assertEquals(2, f.captures)
        assertTrue(f.controller.state.value is PilotatorController.State.NeedsConfirm)
        f.controller.runPreview()
        advanceUntilIdle()
        assertEquals(4, f.link.keyboardFrames.size)
        assertEquals(PilotatorController.State.Idle, f.controller.state.value)
    }

    @Test fun staleRepliesAreRetriedOnceAndNeverExecuted() = exercise { f ->
        f.mismatch = true
        f.controller.snap("type")
        advanceUntilIdle()
        assertEquals(2, f.calls)
        assertTrue(f.controller.state.value is PilotatorController.State.Error)
        assertTrue(f.link.frames.isEmpty())
    }

    @Test fun cancelDuringSettlePreventsNextCapture() = exercise { f ->
        f.controller.snap("type")
        runCurrent()
        f.controller.runPreview()
        advanceTimeBy(500)
        f.controller.cancel()
        advanceUntilIdle()
        assertEquals(1, f.calls)
        assertEquals(PilotatorController.State.Idle, f.controller.state.value)
    }
}
