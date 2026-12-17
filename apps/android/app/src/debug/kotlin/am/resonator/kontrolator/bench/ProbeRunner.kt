//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ProbeRunner.kt (debug builds only — see src/debug/AndroidManifest.xml)
//
//  Phase 1 of the iPad loop: send ONE input event at a time through the app's
//  real executor and let the caller photograph the result between steps. The
//  sequence comes from the broadcast, so the host script owns the list and the
//  timing and this code stays a dumb, auditable sender.
//
//      adb shell am broadcast \
//          -n am.resonator.kontrolator.debug/am.resonator.kontrolator.bench.BenchReceiver \
//          -a am.resonator.kontrolator.PROBE \
//          --es seq CAP-1 --es step "GUI+H" [--ei settle 1500]
//
//  ONE STEP PER BROADCAST, deliberately: the caller screencaps between steps,
//  and a sequence that cannot run unattended cannot run away.
//
//  WHAT THIS TOOL CANNOT DO, BY CONSTRUCTION (an iPad is the target):
//    · no mouse click unless the step is literally `click:<button>` — a key or
//      move spec can never produce one, so a typo cannot click; use it only on
//      a test machine (added 0.4.4 to verify `point` + `click` on the XPS rig);
//    · no BACKSPACE and no DEL — if focus sits in a field holding his content,
//      those edit it. Refused with a log line even if asked.
//  Both rules live here rather than in the calling script so they survive
//  somebody else writing a different script.

package am.resonator.kontrolator.bench

import android.os.SystemClock
import android.util.Log
import am.resonator.kontrolator.AppContainer
import am.resonator.kontrolator.core.CH9329
import am.resonator.kontrolator.core.InputCoordinator
import am.resonator.kontrolator.core.pilotator.ActionRunner
import am.resonator.kontrolator.core.pilotator.PlanJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ProbeRunner(private val container: AppContainer) {

    companion object {
        const val TAG = "kontrolator-probe"

        /** Keys the probe refuses to send, whatever the caller asks for. */
        private val FORBIDDEN = setOf("BACKSPACE", "DELETE", "FORWARD_DELETE", "DEL")

        private var running: Job? = null
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    /**
     * Run one step. Specs:
     *   `GUI+H`, `TAB`, `ESCAPE`, `RIGHT_ARROW`   — one key, optional modifiers
     *   `GUI`, `CTRL+ALT`                         — modifiers alone (the plan's ModifierTap path)
     *   `type:qq`                                 — literal text
     *   `move:120,0`                              — relative pointer movement
     *   `plan:[…actions…]`                       — a real action list via ActionRunner
     *   `point:0.5,0.5`                           — absolute pointer, fractions of the screen
     *   `click:left`                              — a click where the pointer is
     *   `wait:1500`                               — nothing, just time
     */
    fun run(seq: String, spec: String, settleMillis: Long) {
        if (running?.isActive == true) {
            Log.w(TAG, "PROBE $seq REFUSED: a step is still running")
            return
        }
        val link = container.activeLink
        val input = container.input
        if (link == null || input == null || !link.state.value.isReady) {
            Log.w(TAG, "PROBE $seq ABORT: no ready link (state=${link?.state?.value})")
            return
        }
        val bridge = link.state.value.info?.implementation?.label ?: "?"

        running = scope.launch {
            val t = System.currentTimeMillis()
            val mono = SystemClock.elapsedRealtime()
            Log.i(TAG, "PROBE $seq STEP '$spec' via $bridge t=$t mono=$mono")
            val outcome = send(input, spec)
            Log.i(TAG, "PROBE $seq SENT '$spec' -> $outcome")
            delay(settleMillis)
            // Never leave anything held on somebody else's device.
            input.releaseEverything()
            Log.i(TAG, "PROBE $seq DONE '$spec' released, ${System.currentTimeMillis() - t} ms")
        }
    }

    private suspend fun send(input: InputCoordinator, spec: String): String {
        val s = spec.trim()
        return when {
            s.startsWith("type:", ignoreCase = true) -> {
                val text = s.substringAfter(':')
                var typed = 0
                for (c in text) {
                    if (input.type(c)) typed += 1 else Log.w(TAG, "cannot type '$c'")
                }
                "typed $typed/${text.length} chars"
            }

            s.startsWith("move:", ignoreCase = true) -> {
                val parts = s.substringAfter(':').split(',')
                val dx = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                val dy = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                // Straight to the link: no sensitivity scaling, so the number in
                // the spec is the number of counts the host receives.
                for (frame in InputCoordinator.relativeFrames(dx, dy)) {
                    container.activeLink?.send(listOf(frame))
                }
                "moved $dx,$dy (no click — the probe cannot click)"
            }

            s.startsWith("plan:", ignoreCase = true) -> {
                // plan:[{"t":"point","x":0.5,"y":0.5},{"t":"click","button":"left"}] — a real
                // action list through the pilotator's own ActionRunner (pacing included),
                // so a measurement here is what a plan step does on the host.
                val plan = try {
                    PlanJson.parse("""{"actions":${s.substringAfter(':')}}""")
                } catch (e: Exception) {
                    return "bad plan: ${e.message}"
                }
                ActionRunner(input, scope).run(plan).join()
                "ran ${plan.actions.size} actions: ${plan.summary()}"
            }

            s.startsWith("wheelpair:", ignoreCase = true) -> {
                // wheelpair:-5,300 — a one-notch primer, then [gap] ms later ONE report of N.
                val parts = s.substringAfter(':').split(',')
                val n = parts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(-127, 127) ?: return "wheelpair needs N,gap"
                val gap = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: return "wheelpair needs N,gap"
                val step = if (n > 0) 1 else -1
                container.activeLink?.send(listOf(CH9329.mouseRelative(wheel = step)))
                delay(gap)
                container.activeLink?.send(listOf(CH9329.mouseRelative(wheel = n)))
                "sent primer $step, then $n after $gap ms"
            }

            s.startsWith("wheelraw:", ignoreCase = true) -> {
                // wheelraw:-5 — ONE report carrying N notches, the way builds before
                // 0.4.5 sent a plan's scroll; measures what a host accepts in one burst.
                val n = s.substringAfter(':').trim().toIntOrNull()?.coerceIn(-127, 127) ?: return "wheelraw needs N"
                container.activeLink?.send(listOf(CH9329.mouseRelative(wheel = n)))
                "sent one wheel report of $n"
            }

            s.startsWith("point:", ignoreCase = true) -> {
                // point:0.5,0.5 — fractions of the screen, the plan's Action.Point path.
                val parts = s.substringAfter(':').split(',')
                val fx = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return "point needs x,y"
                val fy = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return "point needs x,y"
                input.pointAbsolute(fx, fy)
                "pointed at $fx,$fy"
            }

            s.startsWith("click:", ignoreCase = true) -> {
                // click:left — the plan's Action.Click path, at wherever the pointer is.
                val button = PlanJson.buttonFor(s.substringAfter(':').trim()) ?: return "unknown button"
                input.click(button)
                "clicked ${s.substringAfter(':').trim()}"
            }

            s.startsWith("wait:", ignoreCase = true) ->
                "waited (spec ${s.substringAfter(':')})"

            else -> {
                val parts = s.split('+').map { it.trim() }.filter { it.isNotEmpty() }
                val keyName = parts.lastOrNull() ?: return "empty spec"
                val onlyMods = PlanJson.modifiersFor(parts)
                if (onlyMods != null && onlyMods != 0 && PlanJson.keyFor(keyName) == null) {
                    // Same call ActionRunner makes for Action.ModifierTap.
                    if (!input.tapModifiersHeld(onlyMods)) return "encoder refused $s"
                    return "sent modifier tap ${PlanJson.modifierNames(onlyMods).joinToString("+")}"
                }
                if (keyName.uppercase() in FORBIDDEN) {
                    return "REFUSED: $keyName can edit content on the host"
                }
                val key = PlanJson.keyFor(keyName) ?: return "unknown key '$keyName'"
                val mods = PlanJson.modifiersFor(parts.dropLast(1)) ?: return "unknown modifier in $parts"
                if (!input.tap(key, extraModifiers = mods)) return "encoder refused $s"
                "sent ${PlanJson.modifierNames(mods).joinToString("+")}${if (mods != 0) "+" else ""}${key.name}"
            }
        }
    }
}
