//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BenchRunner.kt (debug builds only)
//
//  BENCH-1, as specified by chief (2026-09-08):
//    P1 TYPE   "the quick brown fox 0123456789" at the product's typing pace
//    P2 SQUARE rel moves +200 x, +200 y, −200 x, −200 y (≤127 per frame), 200 ms/side
//    P3 BURST  ten 'a' as fast as the pipeline allows (key-up fidelity stress)
//    P4 HOLD   LeftShift held 5 s (C.3 keepalive re-sends every 1 s), then released
//  ~1 s between phases.
//
//  Log format (logcat tag kontrolator-bench), one line per FRAME at the link
//  boundary — i.e. the moment the app hands the frame to BleLink's outbox:
//    BENCH <seq> <phase> n=<frame#> t=<epoch ms, phone clock> mono=<elapsedRealtime ms> <what> frame=<hex>
//  plus "BENCH <seq> START|END|PHASE <p> begin|end t=… mono=…" markers.
//  Radio-level timing (the actual GATT write and its callback) is logged by
//  GattBleSession under tag kontrolator-ble while traceWrites is on.

package am.resonator.kontrolator.bench

import android.os.SystemClock
import android.util.Log
import am.resonator.kontrolator.AppContainer
import am.resonator.kontrolator.ble.GattBleSession
import am.resonator.kontrolator.core.BridgeStatus
import am.resonator.kontrolator.core.CH9329
import am.resonator.kontrolator.core.ControlLink
import am.resonator.kontrolator.core.InputCoordinator
import am.resonator.kontrolator.core.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class BenchRunner(private val container: AppContainer) {

    companion object {
        const val TAG = "kontrolator-bench"
        const val P1_TEXT = "the quick brown fox 0123456789"
        const val TYPING_PACE_MS = 30L
        private var running: Job? = null
    }

    /** Sees every frame on its way to the real link and stamps it. */
    private class LoggingLink(private val inner: ControlLink, private val seq: String) : ControlLink {
        var phase = "-"
        var what = ""
        var n = 0

        override val state: StateFlow<LinkState> get() = inner.state
        override val bridgeStatus: StateFlow<BridgeStatus?> get() = inner.bridgeStatus
        override val framesSent get() = inner.framesSent
        override val lastError get() = inner.lastError
        override fun connect() = inner.connect()
        override fun disconnect() = inner.disconnect()
        override fun note(text: String) = inner.note(text)

        override fun send(frames: List<ByteArray>) {
            val t = System.currentTimeMillis()
            val mono = SystemClock.elapsedRealtime()
            for (frame in frames) {
                n += 1
                Log.i(TAG, "BENCH $seq $phase n=$n t=$t mono=$mono $what frame=${hex(frame)}")
            }
            inner.send(frames)
        }

        override fun releaseAll() {
            val t = System.currentTimeMillis()
            val mono = SystemClock.elapsedRealtime()
            n += 1
            Log.i(TAG, "BENCH $seq $phase n=$n t=$t mono=$mono release-all frame=${hex(CH9329.reset())}")
            inner.releaseAll()
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    fun run(seq: String, phases: List<String>) {
        if (running?.isActive == true) {
            Log.w(TAG, "BENCH $seq REFUSED: a run is already in progress")
            return
        }
        val real = container.activeLink
        if (real == null || !real.state.value.isReady) {
            Log.w(TAG, "BENCH $seq ABORT: no ready link (state=${real?.state?.value})")
            return
        }
        val link = LoggingLink(real, seq)
        val input = InputCoordinator(link, scope)

        running = scope.launch {
            GattBleSession.traceWrites = true
            marker(seq, "START", "link=${real.state.value.info?.implementation?.label} phases=${phases.joinToString(",")}")
            try {
                if ("P1" in phases) phase(seq, link, "P1") {
                    for (c in P1_TEXT) {
                        link.what = "type '${if (c == ' ') "space" else c.toString()}'"
                        if (!input.type(c)) Log.w(TAG, "BENCH $seq P1 cannot type '$c'")
                        delay(TYPING_PACE_MS)
                    }
                }
                if ("P2" in phases) phase(seq, link, "P2") {
                    val sides = listOf(200 to 0, 0 to 200, -200 to 0, 0 to -200)
                    for ((i, side) in sides.withIndex()) {
                        val (dx, dy) = side
                        link.what = "square side ${i + 1} dx=$dx dy=$dy"
                        link.send(InputCoordinator.relativeFrames(dx, dy))
                        if (i < sides.lastIndex) delay(200)
                    }
                }
                if ("P3" in phases) phase(seq, link, "P3") {
                    repeat(10) { i ->
                        link.what = "burst a#${i + 1}"
                        input.type('a')
                    }
                }
                if ("P4" in phases) phase(seq, link, "P4") {
                    link.what = "shift down"
                    input.toggleModifier(CH9329.Modifiers.LEFT_SHIFT)
                    link.what = "shift keepalive"
                    delay(5_000)
                    link.what = "shift up"
                    input.toggleModifier(CH9329.Modifiers.LEFT_SHIFT)
                }
            } finally {
                link.what = "final safety release"
                input.releaseEverything()
                marker(seq, "END", "frames=${link.n}")
                GattBleSession.traceWrites = false
            }
        }
    }

    private suspend fun phase(seq: String, link: LoggingLink, name: String, body: suspend () -> Unit) {
        link.phase = name
        marker(seq, "PHASE $name begin", "")
        body()
        marker(seq, "PHASE $name end", "")
        link.phase = "-"
        delay(1_000)
    }

    private fun marker(seq: String, what: String, extra: String) {
        Log.i(TAG, "BENCH $seq $what t=${System.currentTimeMillis()} mono=${SystemClock.elapsedRealtime()} $extra")
    }
}
