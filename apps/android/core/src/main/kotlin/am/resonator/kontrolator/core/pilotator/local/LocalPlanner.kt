//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  LocalPlanner.kt
//
//  One `act`, answered on the phone: the same request JSON the pilotator
//  service receives goes in, the same reply comes out — only the model is
//  called directly over HTTPS: the person's own provider, or kontrolator AI,
//  the hosted gateway that meters turns and says so in its headers.
//
//  The pipeline is planner.Planner.plan, in order: parse the request, pick the
//  screen's skill, build prompt and schema from what the far end can do, ask
//  the model, extract its JSON, clamp it. A failure becomes a reply with an
//  error, exactly as the service reports one, so the controller cannot tell
//  the two backends apart.

package am.resonator.kontrolator.core.pilotator.local

import am.resonator.kontrolator.core.pilotator.Turns
import am.resonator.kontrolator.core.pilotator.PilotatorReply
import am.resonator.kontrolator.core.pilotator.PlanJson
import am.resonator.kontrolator.core.pilotator.Scenario

class LocalPlanner(
    private val parts: PlannerParts,
    /** The screen skills, as the service's `scenarios` verb would list them. */
    private val scenarios: List<Scenario>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prompts = Prompts(parts)
    private val clamp = PlanClamp(parts, prompts)

    /** skills.for_screen: the named screen, lowercased, else the unknown row. */
    fun scenarioFor(osHint: String): LocalScenario? {
        val wanted = Py.strip(osHint).lowercase().ifEmpty { Scenario.UNKNOWN }
        val found = scenarios.firstOrNull { it.key == wanted } ?: scenarios.firstOrNull { it.key == Scenario.UNKNOWN }
        return found?.let { LocalScenario(it.prompt, it.pointerWithheld) }
    }

    fun act(requestJson: String, jpeg: ByteArray, provider: ModelProvider): PilotatorReply {
        val started = clock()
        fun failure(message: String, errorKind: String? = null, balance: Turns? = null) = PilotatorReply(
            plan = null, error = message.take(500), provider = provider.name, model = provider.model,
            tokensIn = 0, tokensOut = 0, serverMillis = clock() - started, errorKind = errorKind, balance = balance,
        )

        val request = try {
            LocalRequest.parse(requestJson, parts)
        } catch (e: BadRequest) {
            return failure("bad request: ${e.message}")
        }
        val effort = if (request.step > 0) EFFORT_STEPS else EFFORT_FIRST
        val scenario = scenarioFor(request.osHint)
        // Computed once and used for the prompt AND the clamp, as planner._plan does,
        // so what the model is told it may press and what goes through cannot diverge.
        val modifierTap = parts.modifierTap(request.appVersion)
        val canPoint = parts.canPoint(request.appVersion)
        val scrollDown = parts.scrollDown(request.appVersion)
        val scrollPrimed = parts.scrollPrimed(request.appVersion)
        val system = prompts.systemText(request.caps, request.executor, scenario, modifierTap, canPoint, scrollDown, scrollPrimed)
        val schema = prompts.planSchema(request.caps, request.executor, scenario, canPoint)

        val answer = try {
            provider.complete(system, prompts.userText(request), jpeg, schema, effort)
        } catch (e: ProviderError) {
            // A kontrolator AI gateway names why (no_credits opens the wallet); other providers just fail.
            return failure(e.message ?: "the model did not answer", errorKind = e.kind, balance = e.balance)
        }
        val raw = try {
            PlanClamp.extractJsonObject(answer.text)
        } catch (e: UnparseablePlan) {
            return failure("unparseable plan from ${provider.name}/${provider.model}: ${e.message}")
        }
        val clamped = clamp.clamp(
            raw = raw,
            reqId = request.reqId,
            executor = request.executor,
            step = request.step,
            caps = request.caps,
            frameId = request.frameId,
            withholdPointer = scenario?.withholdsPointer == true,
            modifierTap = modifierTap,
            canPoint = canPoint,
        )
        val plan = try {
            PlanJson.parse(clamped.plan.toString())
        } catch (e: PlanJson.PlanFormatException) {
            return failure("the plan did not fit this app: ${e.message}")
        }
        return PilotatorReply(
            plan = plan,
            error = null,
            provider = provider.name,
            model = answer.model,
            tokensIn = answer.tokensIn,
            tokensOut = answer.tokensOut,
            serverMillis = clock() - started,
            balance = answer.balance,
            charged = answer.charged,
        )
    }

    companion object {
        /** planner.py PILOTATOR_EFFORT / PILOTATOR_EFFORT_TASK defaults. */
        const val EFFORT_FIRST = "low"
        const val EFFORT_STEPS = "medium"
    }
}
