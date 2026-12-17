//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BenchReceiver.kt (debug builds only — see src/debug/AndroidManifest.xml)
//
//  adb shell am broadcast -a am.resonator.kontrolator.BENCH --es seq BENCH-1 [--es phases P2]
//
//  Runs a fixed, scripted input sequence through the app's real pipeline
//  (InputCoordinator → active ControlLink → radio) and logs every frame with
//  send-side timestamps, so a capture on the target can be correlated.

package am.resonator.kontrolator.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import am.resonator.kontrolator.KontrolatorApplication

class BenchReceiver : BroadcastReceiver() {

    companion object {
        const val PROBE = "am.resonator.kontrolator.PROBE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as KontrolatorApplication).container
        val seq = intent.getStringExtra("seq") ?: "BENCH-1"

        // PROBE: one input event, chosen by the caller, for the capability table.
        val step = intent.getStringExtra("step")
        if (intent.action == PROBE || step != null) {
            val settle = intent.getIntExtra("settle", 1_500).toLong()
            Log.i(ProbeRunner.TAG, "broadcast: seq=$seq step='$step' settle=$settle")
            if (step.isNullOrBlank()) {
                Log.w(ProbeRunner.TAG, "PROBE $seq REFUSED: no --es step")
                return
            }
            ProbeRunner(container).run(seq, step, settle)
            return
        }

        val phases = intent.getStringExtra("phases")?.split(',')?.map { it.trim().uppercase() }
            ?: listOf("P1", "P2", "P3", "P4")
        Log.i(BenchRunner.TAG, "broadcast: seq=$seq phases=$phases")
        BenchRunner(container).run(seq, phases)
    }
}
