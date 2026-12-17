//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PilotatorController.kt
//
//  The pilotator's state machine, for both modes:
//    · snap: the operator types or says one instruction; the phone captures
//      a frame, asks, and shows the plan for review before it runs.
//    · hands-free: the phone listens continuously; every sentence captures,
//      asks, runs (low risk) or asks for a spoken "yes" (high risk), and
//      speaks the pilotator's one-line answer back.
//
//  The recogniser is off while a plan runs and while the phone talks —
//  otherwise it hears the TTS and the target's keyboard clatter as speech.

package am.resonator.kontrolator.pilotator

import am.resonator.kontrolator.core.pilotator.Turns
import am.resonator.kontrolator.core.pilotator.Action
import am.resonator.kontrolator.core.pilotator.Ids
import am.resonator.kontrolator.core.pilotator.Capabilities
import am.resonator.kontrolator.core.pilotator.PerceptualHash
import am.resonator.kontrolator.core.pilotator.StepGate
import am.resonator.kontrolator.core.pilotator.ActionRunner
import am.resonator.kontrolator.core.pilotator.Exchange
import am.resonator.kontrolator.core.pilotator.FrameChoice
import am.resonator.kontrolator.core.pilotator.Plan
import am.resonator.kontrolator.core.pilotator.PlanJson
import am.resonator.kontrolator.core.pilotator.Risk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PilotatorController(
    /** Who answers — a resonator node or a model over HTTPS; read per request. */
    private val backend: () -> TaskBackend,
    private val frames: () -> FrameSource?,
    private val runner: ActionRunner,
    private val speaker: TaskSpeaker = TaskSpeaker.Silent,
    private val listener: TaskListener = TaskListener.Disabled,
    /**
     * What the far end can actually do (Addendum H), read fresh per request.
     * A function rather than the link itself: the pilotator stays independent of
     * the transport, and the service builds the model's action list from this
     * so a bridge with no pointer produces a prompt with no pointer in it.
     */
    private val capabilities: () -> Capabilities = { Capabilities.unknown() },
    /**
     * Which screen the operator says kontrolator is looking at — the skill the
     * pilotator plans with. Read per request, like the capabilities, so changing
     * it mid-session takes effect on the very next step.
     */
    private val screen: () -> String = { "unknown" },
    /**
     * True: plans run without the operator — snap's first step skips the Run
     * review and a high-risk plan skips its confirmation. Read per plan, so
     * switching it off stops the next step from running unasked.
     */
    private val autoApprove: () -> Boolean = { false },
    /** The hosted model to ask for (a `models` id), read per request; blank = the service picks. */
    private val model: () -> String = { "" },
    /** The main-thread scope (the runner's). */
    private val scope: CoroutineScope,
    private val appVersion: String,
    private val newReqId: () -> String = { Ids.newUlid() },
    private val logger: (Boolean, String, String) -> Unit = { _, _, _ -> },
    /**
     * Where a one-line status goes for the bridge's own display (Addendum E) —
     * so someone watching the target sees "thinking…" without the phone.
     */
    private val bridgeNote: (String) -> Unit = {},
    /** Every `act` row carries the credits left; the wallet keeps its number current from this. */
    private val onBalance: (Turns) -> Unit = {},
    /** The wallet is empty: the service refused the turn without asking the model. */
    private val onNoCredits: () -> Unit = {},
) {
    companion object {
        private const val TAG = "kontrolator-pilotator"
        private val CONFIRM = Regex("^(yes|yeah|yep|do it|go ahead|confirm|ok|okay)\\b", RegexOption.IGNORE_CASE)
        private val STOP = Regex("^(stop|cancel|abort|no)\\b", RegexOption.IGNORE_CASE)
    }

    sealed class State {
        data object Idle : State()
        data object Admitting : State()
        data class Listening(val partial: String?) : State()
        data object Capturing : State()
        /** Waiting on the pilotator; `step` > 0 means it is looking at the result of its last step. */
        data class Thinking(val instruction: String, val step: Int = 0) : State()
        /** Snap mode: the plan awaits the operator's Run. */
        data class Preview(val plan: Plan, val reply: ReplyInfo) : State()
        /** Hands-free: a high-risk plan awaits a spoken yes. */
        data class NeedsConfirm(val plan: Plan) : State()
        data class Running(val plan: Plan, val index: Int) : State()
        data class Speaking(val text: String) : State()
        data class Error(val message: String) : State()
    }

    data class ReplyInfo(val provider: String, val model: String, val tokensIn: Long, val tokensOut: Long, val serverMillis: Long)

    private val stateFlow = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = stateFlow

    private val handsFreeFlow = MutableStateFlow(false)
    val handsFree: StateFlow<Boolean> = handsFreeFlow

    /**
     * A frame frozen by the shutter, shown as the background while held.
     * The first look of every question — typed, held-to-talk, or in
     * conversation — uses it instead of capturing at ask time: point at the
     * screen, take the shot, then ask about it at leisure. It is released as
     * soon as a plan's actions run, because from then on the screen has
     * changed and only a live look is true (FrameChoice.useFrozen).
     */
    private val snapshotFlow = MutableStateFlow<Frame?>(null)
    val snapshot: StateFlow<Frame?> = snapshotFlow

    fun captureSnapshot() {
        scope.launch {
            val capture = frames() ?: return@launch failed("The camera is not ready.")
            val previous = stateFlow.value
            stateFlow.value = State.Capturing
            try {
                snapshotFlow.value = capture.capture()
                logger(false, TAG, "snapshot frozen: ${snapshotFlow.value?.jpeg?.size} B")
            } catch (e: Exception) {
                failed("Could not capture the screen: ${e.message}")
                return@launch
            }
            if (stateFlow.value == State.Capturing) stateFlow.value = if (previous is State.Listening) State.Idle else previous
        }
    }

    fun clearSnapshot() {
        snapshotFlow.value = null
    }

    private val history = ArrayDeque<Exchange>()

    /**
     * The task in flight: one goal, driven step by step. After each step's
     * actions run the phone looks again and asks for the next step, until the
     * pilotator says done, asks a question, or the step cap is hit.
     */
    private data class Task(val goal: String, val mode: PlanJson.Mode, val step: Int)

    private var task: Task? = null

    /**
     * The previous step's perceptual hash, for one task only. RAM, never disk,
     * never a log, never the wire: it is derived from an image the product
     * promises not to keep, and a 64-bit fingerprint of a screen is durable
     * even though it cannot be turned back into one.
     */
    private var previousFrameHash: LongArray? = null

    /** What the service discarded from the last plan; handed back with the next photo. */
    private var previousDropped: List<String> = emptyList()

    /** One re-photograph is allowed when a plan answers about an older frame. */
    private var retriedFrameMismatch = false

    /**
     * The loop rules the model must not be trusted to keep: two failed
     * expectations in a row, or a screen that will not move, end the task.
     */
    private val gate = StepGate()

    /** Current step of a running task (0-based), null when no task is in flight. */
    private val taskStepFlow = MutableStateFlow<Int?>(null)
    val taskStep: StateFlow<Int?> = taskStepFlow

    /** Settle time after a step's actions before looking at the result. */
    var settleMillis: Long = 1_200

    /** One line of the spoken conversation, for the on-screen transcript. */
    data class Turn(val fromPilotator: Boolean, val text: String)

    private val transcriptFlow = MutableStateFlow<List<Turn>>(emptyList())
    val transcript: StateFlow<List<Turn>> = transcriptFlow

    private fun note(fromPilotator: Boolean, text: String) {
        if (text.isBlank()) return
        transcriptFlow.value = (transcriptFlow.value + Turn(fromPilotator, text)).takeLast(40)
    }

    /** Wipe the visible conversation (the model's task history is kept). */
    fun clearTranscript() {
        transcriptFlow.value = emptyList()
    }
    private var listenJob: Job? = null
    private var askJob: Job? = null
    private var runJob: Job? = null
    private var pendingInstruction: String? = null

    init {
        scope.launch {
            stateFlow.map(::bridgeNoteFor).distinctUntilChanged().collect { bridgeNote(it) }
        }
        scope.launch {
            runner.events.collect { event ->
                when (event) {
                    is ActionRunner.Event.Progress -> {
                        stateFlow.value = State.Running(event.plan, event.index)
                        val action = event.action
                        if (action is Action.Say) speakLater(action.text)
                    }
                    else -> Unit
                }
            }
        }
    }

    /** The state as one line for the bridge's panel; blank clears it. */
    private fun bridgeNoteFor(state: State): String = when (state) {
        State.Idle -> ""
        State.Admitting -> "pilotator: connecting…"
        // Partials change many times a second; the panel gets the fact, not the stream.
        is State.Listening -> "pilotator: listening…"
        State.Capturing -> "pilotator: looking at the screen…"
        is State.Thinking -> if (state.step == 0) "pilotator: thinking about “${state.instruction}”…"
        else "pilotator: step ${state.step + 1} — looking at the result…"
        is State.Preview -> "pilotator: plan ready — review it on the phone"
        is State.NeedsConfirm -> "pilotator: ⚠ needs your yes — ${state.plan.say}"
        is State.Running -> "pilotator: doing — ${state.plan.say}"
        is State.Speaking -> "pilotator: ${state.text}"
        is State.Error -> "pilotator: error — ${state.message}"
    }

    // MARK: Mode A — snap & instruct

    /** Capture, ask, and show the plan for review. */
    fun snap(instruction: String) {
        val text = instruction.trim()
        if (text.isEmpty()) return
        cancelAsk()
        askJob = scope.launch { ask(text, PlanJson.Mode.SNAP) }
    }

    /** Set when the person lets go of the ear during a hold-to-talk turn. */
    private val holdReleased = MutableStateFlow(false)

    /**
     * Hold-to-talk: listen while the ear is held, and send what was said when
     * it is let go ([holdToTalkEnd]). One instruction, then the same review
     * flow as a typed one. Ignored while conversation mode is on — there the
     * ear's tap is the only gesture.
     */
    fun holdToTalkStart() {
        if (handsFreeFlow.value) return
        stopListening()
        holdReleased.value = false
        // Visible at once, not when the recogniser reports ready.
        stateFlow.value = State.Listening(null)
        listenJob = scope.launch {
            var heard = false
            listener.utterances(continuous = false, release = holdReleased).collect { event ->
                when (event) {
                    is SpeechEvent.Listening -> if (stateFlow.value !is State.Listening) stateFlow.value = State.Listening(null)
                    is SpeechEvent.Partial -> stateFlow.value = State.Listening(event.text)
                    is SpeechEvent.Utterance -> {
                        heard = true
                        listenJob = null
                        snap(event.text)
                    }
                    is SpeechEvent.Quiet -> if (stateFlow.value is State.Listening) stateFlow.value = State.Idle
                    is SpeechEvent.Failed -> stateFlow.value = State.Error(event.reason)
                }
            }
            if (!heard && stateFlow.value is State.Listening) stateFlow.value = State.Idle
        }
    }

    fun holdToTalkEnd() {
        holdReleased.value = true
    }

    /** Run the previewed first step, or confirm a high-risk step, by tap. */
    fun runPreview() {
        when (val current = stateFlow.value) {
            is State.Preview -> execute(current.plan)
            is State.NeedsConfirm -> execute(current.plan)
            else -> Unit
        }
    }

    // MARK: Mode B — hands-free

    fun setHandsFree(on: Boolean) {
        if (handsFreeFlow.value == on) return
        handsFreeFlow.value = on
        if (on) {
            // Show "listening" now, not when the recogniser gets around to
            // reporting ready — the tap must visibly do something at once.
            if (stateFlow.value is State.Idle || stateFlow.value is State.Error) stateFlow.value = State.Listening(null)
            listenContinuously()
        } else {
            stopListening()
            speaker.stop()
            if (stateFlow.value is State.Listening || stateFlow.value is State.Speaking) stateFlow.value = State.Idle
        }
    }

    private fun listenContinuously() {
        stopListening()
        listenJob = scope.launch {
            listener.utterances(continuous = true).collect { event ->
                when (event) {
                    is SpeechEvent.Listening -> if (stateFlow.value is State.Idle || stateFlow.value is State.Listening) {
                        stateFlow.value = State.Listening(null)
                    }
                    is SpeechEvent.Partial -> if (stateFlow.value is State.Listening) {
                        stateFlow.value = State.Listening(event.text)
                    }
                    is SpeechEvent.Utterance -> onHandsFreeUtterance(event.text)
                    is SpeechEvent.Quiet -> Unit
                    is SpeechEvent.Failed -> {
                        stateFlow.value = State.Error(event.reason)
                        handsFreeFlow.value = false
                    }
                }
            }
        }
    }

    private fun onHandsFreeUtterance(text: String) {
        val current = stateFlow.value
        when {
            STOP.containsMatchIn(text) -> {
                cancel()
                speakLater("Stopped.")
            }
            current is State.NeedsConfirm -> {
                if (CONFIRM.containsMatchIn(text)) execute(current.plan) else {
                    stateFlow.value = State.Idle
                    speakLater("Okay, not doing that.")
                }
            }
            current is State.Thinking || current is State.Running || current is State.Capturing -> {
                // The recogniser is paused in these states; anything that
                // slips through is the target's keyboard or our own voice.
            }
            else -> {
                stopListening()
                cancelAsk()
                askJob = scope.launch { ask(text, PlanJson.Mode.HANDS_FREE) }
            }
        }
    }

    // MARK: The ask

    private suspend fun ask(instruction: String, mode: PlanJson.Mode, step: Int = 0) {
        if (step == 0) note(fromPilotator = false, text = instruction)
        task = Task(instruction, mode, step)
        taskStepFlow.value = step
        try {
            val answerer = backend()
            if (!answerer.ready) stateFlow.value = State.Admitting
            answerer.prepare().onFailure { return failed(it.message ?: "Could not reach the pilotator.") }

            val frozen = snapshotFlow.value.takeIf { FrameChoice.useFrozen(step, hasFrozen = true) }
            val frame = if (frozen != null) {
                frozen
            } else {
                stateFlow.value = State.Capturing
                val capture = frames() ?: return failed("The camera is not ready.")
                try {
                    capture.capture()
                } catch (e: Exception) {
                    return failed("Could not capture the screen: ${e.message}")
                }
            }

            stateFlow.value = State.Thinking(instruction, step)
            // Did anything actually happen since the last step? A dead action
            // and a slow one look identical in one photograph; only the
            // comparison tells them apart, and until it existed a bridge that
            // silently dropped what we sent was invisible to the model.
            val previous = previousFrameHash
            val unchangedSince = if (previous != null && step > 0 && previous.size == frame.hash.size &&
                previous.isNotEmpty() && PerceptualHash.isSameScreen(previous, frame.hash)) {
                step - 1
            } else {
                null
            }
            previousFrameHash = frame.hash
            val request = PlanJson.request(
                reqId = newReqId(),
                mode = mode,
                instruction = instruction,
                history = history.toList(),
                imageWidth = frame.width,
                imageHeight = frame.height,
                imageBytes = frame.jpeg.size,
                step = step,
                caps = capabilities(),
                osHint = screen(),
                frameId = frame.id,
                unchangedSinceStep = unchangedSince,
                previousDropped = if (step > 0) previousDropped else emptyList(),
                appVersion = appVersion,
                model = model(),
            )
            val reply = answerer.act(request, frame.jpeg).getOrElse { error ->
                return failed(error.message ?: "The pilotator did not answer.")
            }
            reply.balance?.let(onBalance)
            if (reply.errorKind == PlanJson.NO_CREDITS) {
                // The wallet cannot cover another action. Show it without retrying.
                onNoCredits()
                return failed("You need ½ turn for another AI action.")
            }
            if (reply.errorKind == PlanJson.NOT_ENTITLED) {
                // The service refused this phone's identity for the app: not a
                // wallet problem and not worth a retry.
                return failed("This phone isn't allowed to use the pilotator right now. Contact support with your wallet code.")
            }
            val plan = reply.plan ?: return failed(reply.error ?: "The pilotator returned no plan.")
            // A plan about a different photograph is not this step's plan. The
            // service echoes the frame it was given, so this is deterministic
            // rather than a judgement; blank means an older service that does
            // not stamp, and the check simply does not apply.
            if (plan.frameId.isNotBlank() && plan.frameId != frame.id) {
                logger(true, TAG, "frame mismatch: plan is about ${plan.frameId}, the phone sent ${frame.id}")
                return if (retriedFrameMismatch) {
                    failed("The pilotator keeps answering about an older photo.")
                } else {
                    retriedFrameMismatch = true
                    ask(instruction, mode, step)
                }
            }
            retriedFrameMismatch = false
            previousDropped = plan.dropped
            if (plan.dropped.isNotEmpty()) logger(true, TAG, "  dropped by the service: ${plan.dropped.joinToString(" | ").take(400)}")
            logger(false, TAG, "plan ${plan.reqId} step $step: ${plan.actions.size} actions, risk ${plan.risk}, done=${plan.done}, " +
                "${reply.tokensIn}/${reply.tokensOut} tok via ${reply.provider}/${reply.model} in ${reply.serverMillis} ms")
            logger(false, TAG, "  observe: ${plan.observe.take(200)} | think: ${plan.think.take(200)}")
            logger(false, TAG, "  say: ${plan.say.take(200)} | do: ${plan.summary().take(300)}")

            history.addLast(Exchange(
                instruction = instruction,
                say = plan.say,
                actionsSummary = plan.summary(),
                observe = plan.observe,
                expect = plan.expect,
                confirmed = plan.confirmed,
                changed = if (step > 0) unchangedSince == null else null,
            ))
            while (history.size > PlanJson.MAX_HISTORY) history.removeFirst()
            if (step > 0 && plan.observe.isNotBlank()) note(fromPilotator = true, text = "(${plan.observe})")
            note(fromPilotator = true, text = plan.say)

            val info = ReplyInfo(reply.provider, reply.model, reply.tokensIn, reply.tokensOut, reply.serverMillis)

            // Two failed expectations in a row, or a screen that will not move,
            // end the task. The prompt asks the model to stop; this is what
            // makes stopping true rather than hoped for — and it is the phone's
            // to enforce because only the loop can count.
            val decision = gate.evaluate(
                plan.confirmed,
                unchanged = unchangedSince != null,
                route = plan.summary(),
            )
            if (decision is StepGate.Decision.Stop && plan.actions.isNotEmpty()) {
                task = null
                clearTaskState()
                taskStepFlow.value = null
                stateFlow.value = State.Idle
                note(fromPilotator = true, text = decision.reason)
                if (mode == PlanJson.Mode.HANDS_FREE) {
                    speakThen(decision.reason) { resumeListening() }
                }
                return
            }

            when {
                // A question, or nothing left to do: the task ends here.
                plan.actions.isEmpty() -> {
                    task = null
                    clearTaskState()
                    taskStepFlow.value = null
                    if (mode == PlanJson.Mode.HANDS_FREE) {
                        speakThen(plan.say) { stateFlow.value = State.Idle; resumeListening() }
                    } else {
                        stateFlow.value = State.Preview(plan, info)
                    }
                }
                // Auto-approve runs it as returned, high risk included; the
                // operator can still Stop it like any running step.
                autoApprove() -> if (mode == PlanJson.Mode.HANDS_FREE) speakThen(plan.say) { execute(plan) } else execute(plan)
                // Snap mode reviews the FIRST step; the pilotator earns the rest.
                mode == PlanJson.Mode.SNAP && step == 0 -> stateFlow.value = State.Preview(plan, info)
                plan.risk == Risk.HIGH -> {
                    stateFlow.value = State.NeedsConfirm(plan)
                    if (mode == PlanJson.Mode.HANDS_FREE) {
                        speakThen("${plan.say} Say yes to go ahead.") { resumeListening() }
                    }
                }
                mode == PlanJson.Mode.HANDS_FREE -> speakThen(plan.say) { execute(plan) }
                else -> execute(plan)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        }
    }

    private fun failed(message: String) {
        logger(true, TAG, "pilotator: $message")
        note(fromPilotator = true, text = "(${message})")
        task = null
        taskStepFlow.value = null
        clearTaskState()
        stateFlow.value = State.Error(message)
        if (handsFreeFlow.value) speakThen("Sorry. $message") { stateFlow.value = State.Idle; resumeListening() }
    }

    private fun execute(plan: Plan) {
        stopListening()
        // The screen is about to change: the freeze is released, so the
        // background — and every later step — is live again.
        if (plan.actions.isNotEmpty()) clearSnapshot()
        stateFlow.value = State.Running(plan, 0)
        val job = runner.run(plan)
        runJob = job
        scope.launch {
            job.join()
            if (job.isCancelled) return@launch
            val current = task
            when {
                // More to do: give the target a moment, look again, next step.
                plan.continues && current != null && current.step + 1 < PlanJson.MAX_STEPS -> {
                    stateFlow.value = State.Thinking(current.goal, current.step + 1)
                    delay(settleMillis)
                    if (task !== current) return@launch // cancelled meanwhile
                    cancelAsk()
                    askJob = scope.launch { ask(current.goal, current.mode, current.step + 1) }
                }
                plan.continues && current != null -> {
                    task = null
                    clearTaskState()
                    taskStepFlow.value = null
                    stateFlow.value = State.Idle
                    val limit = "I've taken ${PlanJson.MAX_STEPS} steps on this; tell me how to go on."
                    note(fromPilotator = true, text = limit)
                    if (handsFreeFlow.value) speakThen(limit) { resumeListening() }
                }
                else -> {
                    task = null
                    clearTaskState()
                    taskStepFlow.value = null
                    if (stateFlow.value is State.Running) stateFlow.value = State.Idle
                    // The pilotator's own spoken line already closed the turn; just listen again.
                    if (handsFreeFlow.value) resumeListening()
                }
            }
        }
    }

    /** Stops whatever is happening — the whole task — and releases everything on the target. */
    /**
     * Ends the per-task memory: the previous frame's hash (which must not
     * outlive the task that produced it), the one-shot frame-mismatch retry,
     * and the loop counters.
     */
    private fun clearTaskState() {
        previousFrameHash = null
        previousDropped = emptyList()
        retriedFrameMismatch = false
        gate.reset()
    }

    fun cancel() {
        task = null
        clearTaskState()
        taskStepFlow.value = null
        cancelAsk()
        runner.cancel()
        speaker.stop()
        stateFlow.value = State.Idle
        if (handsFreeFlow.value) resumeListening()
    }

    fun dismissError() {
        if (stateFlow.value is State.Error) stateFlow.value = State.Idle
    }

    /** Everything off — leaving the Control screen, backgrounding. */
    fun shutdown() {
        handsFreeFlow.value = false
        task = null
        clearTaskState()
        taskStepFlow.value = null
        cancelAsk()
        stopListening()
        runner.cancel()
        speaker.stop()
        stateFlow.value = State.Idle
    }

    private fun cancelAsk() {
        askJob?.cancel()
        askJob = null
    }

    private fun stopListening() {
        listenJob?.cancel()
        listenJob = null
    }

    private fun resumeListening() {
        if (handsFreeFlow.value && listenJob?.isActive != true) listenContinuously()
    }

    private fun speakThen(text: String, then: () -> Unit) {
        scope.launch {
            val previous = stateFlow.value
            stateFlow.value = State.Speaking(text)
            speaker.speak(text)
            if (stateFlow.value is State.Speaking) stateFlow.value = if (previous is State.NeedsConfirm) previous else State.Idle
            then()
        }
    }

    private fun speakLater(text: String) {
        scope.launch { speaker.speak(text) }
    }

}
