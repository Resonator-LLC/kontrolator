// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.bench

import am.resonator.kontrolator.KontrolatorApplication
import am.resonator.kontrolator.pilotator.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import rig.Protocol
import rig.b64
import rig.str

/** Debug emulator only. The foreground Control screen owns CameraX. */
class RigReceiver : BroadcastReceiver() {
    companion object { private val busy = AtomicBoolean() }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "am.resonator.kontrolator.RIG" || !Build.HARDWARE.startsWith("ranchu")) return
        val token = intent.getStringExtra("token") ?: return
        if (!token.matches(Regex("[a-f0-9]{64}"))) return
        val container = (context.applicationContext as KontrolatorApplication).container
        if (!busy.compareAndSet(false,true)) return
        container.scope.launch(Dispatchers.IO) {
            try {
                Socket("127.0.0.1", 18331).use { socket ->
                    socket.soTimeout = 100_000
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream().bufferedWriter()
                    fun send(line: String) {
                        output.write(line)
                        output.newLine()
                        output.flush()
                    }
                    send(token)
                    val rpc = Protocol({ Json.parseToJsonElement(input.readLine()).jsonObject }, ::send)
                    val config = rpc.receive()
                    require(config.str("tier") == "b")
                    if (config.str("path")=="optics") {
                        optics(rpc)
                        return@use
                    }
                    val perspective=Perspective()
                    val automatic=config["correction"]?.jsonPrimitive?.content=="automatic"
                    val bluetooth = config.str("transport") == "hid"
                    if (bluetooth) withTimeout(10_000) {
                        while (!container.hid.state.value.isReady) delay(100)
                    }
                    val parts = context.assets.open("pilotator/planner_parts.json").bufferedReader().use { it.readText() }
                    val frames = FrameSource {
                        rpc.emit("capture")
                        val reply = rpc.receive()
                        val scaled = ByteArrayOutputStream()
                        val save: (Bitmap) -> Unit = { it.compress(Bitmap.CompressFormat.PNG, 100, scaled) }
                        var detection: Detection?=null
                        val frame = if (config.str("path") == "android-direct") {
                            val raw = Base64.getDecoder().decode(reply.str("png"))
                            val bitmap=BitmapFactory.decodeByteArray(raw,0,raw.size)
                            val result=perspective.correct(bitmap,Calibration(if (automatic) Correction.AUTOMATIC else Correction.OFF))
                            detection=result.second
                            FrameCapture.encode(result.first,0,onScaled=save)
                        } else {
                            val camera = checkNotNull(container.frameCapture) { "Control camera not ready" }
                            camera.capture(save)
                        }
                        rpc.emit("androidFrame") {
                            detection?.let { put("detection",it.metadata()) }
                            put("png", scaled.toByteArray().b64())
                            put("jpeg", frame.jpeg.b64())
                        }
                        am.resonator.kontrolator.pilotator.Frame(frame.jpeg,frame.width,frame.height,reply.str("id"),frame.hash)
                    }
                    // One dedicated dispatcher confines the input coordinator and TCP state.
                    val sendHid: (List<ByteArray>) -> Unit = { packets ->
                        runBlocking(Dispatchers.Main) {
                            check(container.hid.state.value.isReady)
                            container.hid.send(packets)
                        }
                    }
                    try {
                        runBlocking {
                            rpc.drive(config, parts, frames, "10.0.2.2",
                                forward = if (bluetooth) sendHid else null)
                        }
                    } finally {
                        if (bluetooth) withContext(NonCancellable + Dispatchers.Main) { container.hid.releaseAll() }
                    }
                }
            } catch (e: Exception) {
                Log.e("kontrolator-rig", "Rig stopped: " + e.javaClass.simpleName)
            } finally {
                busy.set(false)
            }
        }
    }
}
