// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.bench

import am.resonator.kontrolator.pilotator.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.serialization.json.*
import rig.Protocol
import rig.b64
import rig.str

internal fun Detection.metadata() = buildJsonObject {
    put("status", status)
    put("confidence", confidence)
    put("ms", millis)
    put("aspect", aspect)
    put(
        "corners",
        buildJsonArray {
            for (c in corners) add(
                buildJsonArray {
                    add(c.x)
                    add(c.y)
                }
            )
        },
    )
}

// A debug-only batch of stills. No control link, planner or provider is started.
internal fun optics(rpc: Protocol) {
    var detector = Perspective()
    rpc.emit("ready")
    while (true) {
        val request = rpc.receive()
        if (request.str("view") == "end") return
        if (request["reset"]?.jsonPrimitive?.boolean == true) detector = Perspective()
        val bytes = Base64.getDecoder().decode(request.str("png"))
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("invalid still")
        val view = request.str("view")
        val corners =
            request["reference"]?.jsonArray?.map {
                Corner(it.jsonArray[0].jsonPrimitive.double, it.jsonArray[1].jsonPrimitive.double)
            }
        val mode =
            when (view) {
                "device-raw" -> Correction.OFF
                "device-manual" -> Correction.MANUAL
                else -> Correction.AUTOMATIC
            }
        val ratio = if (view == "device-oracle") DisplayRatio.WIDE else DisplayRatio.AUTO
        val calibration =
            if (mode == Correction.MANUAL)
                Calibration(mode, ratio, requireNotNull(corners), source.width, source.height)
            else Calibration(mode, ratio)
        val (output, detection) =
            detector.correct(
                source,
                calibration,
                view == "device-crop",
                if (view == "device-oracle") requireNotNull(corners) else null,
            )
        rpc.emit("result") {
            put("detection", detection.metadata())
            if (request["measureOnly"]?.jsonPrimitive?.boolean != true) {
                val png = ByteArrayOutputStream()
                val frame =
                    FrameCapture.encode(output, 0) {
                        it.compress(Bitmap.CompressFormat.PNG, 100, png)
                    }
                put("png", png.toByteArray().b64())
                put("jpeg", frame.jpeg.b64())
            }
        }
        if (source !== output) output.recycle()
        source.recycle()
    }
}
