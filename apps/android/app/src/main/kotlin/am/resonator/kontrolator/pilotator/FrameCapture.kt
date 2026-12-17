//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  FrameCapture.kt
//
//  One still of what the camera sees, sized for the wire: the pilotator
//  request rides in a single ≤256 KiB resonator frame with the JPEG inline
//  as base64, so the image budget is ~150 KiB. The long edge starts at
//  1568 px, the largest the model reads without downscaling; quality steps
//  down, then resolution, until it fits. The bytes live in memory only —
//  nothing is written to disk.
//
//  It was 1024 px, and that was the binding limit rather than the byte
//  budget: on 2026-09-15 a Baba Is You board filled a third of the photo and
//  frames went out at ~57 KB — well under 150 — with each tile a few pixels
//  wide, and the model misjudged Baba's position by a tile, step after step.

package am.resonator.kontrolator.pilotator

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import am.resonator.kontrolator.core.pilotator.PerceptualHash
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

class FrameCapture(
    private val imageCapture: ImageCapture,
    private val executor: Executor,
) : FrameSource {
    private val perspective = Perspective()
    /** The calibration as state, so the Perspective label follows an Apply at once. */
    val calibrationFlow = MutableStateFlow(Calibration())
    var calibration: Calibration
        get() = calibrationFlow.value
        set(value) { calibrationFlow.value = value }
    val detection = MutableStateFlow(Detection())

    companion object {
        const val MAX_BYTES = FrameEncoding.MAX_BYTES
        private const val LONG_EDGE = FrameEncoding.LONG_EDGE

        fun encode(source: Bitmap, rotationDegrees: Int, maxBytes: Int = MAX_BYTES,
                   onScaled: ((Bitmap) -> Unit)? = null): Frame =
            FrameEncoding.encode(rotate(source, rotationDegrees), maxBytes, ::scaleTo,
                compress = { bitmap, quality ->
                    ByteArrayOutputStream().also {
                        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)
                    }.toByteArray()
                },
                finish = { bitmap, jpeg ->
                    onScaled?.invoke(bitmap)
                    Frame(jpeg, bitmap.width, bitmap.height, hash = hashOf(bitmap))
                },
            )

        /**
         * Hashed from the scaled bitmap the model will see, before compression
         * — the one point where the pixels are already in hand and the cost is
         * one read of a small bitmap.
         */
        private fun hashOf(bitmap: Bitmap): LongArray {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return PerceptualHash.of(pixels, bitmap.width, bitmap.height)
        }

        private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees % 360 == 0) return bitmap
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }

        private fun scaleTo(bitmap: Bitmap, longEdge: Int): Bitmap {
            val current = maxOf(bitmap.width, bitmap.height)
            if (current <= longEdge) return bitmap
            val ratio = longEdge.toFloat() / current
            return Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        }
    }

    override suspend fun capture(): Frame = capture(null)

    suspend fun capture(onScaled: ((Bitmap) -> Unit)?): Frame = withContext(Dispatchers.Default) {
        val upright = photograph()
        val (image, result) = perspective.correct(upright, calibration)
        detection.value = result
        encode(image, 0, onScaled = onScaled)
    }

    suspend fun photograph(): Bitmap = withContext(Dispatchers.Default) {
        val proxy = suspendCoroutine<ImageProxy> { continuation ->
            imageCapture.takePicture(
                executor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) = continuation.resume(image)
                    override fun onError(exception: ImageCaptureException) =
                        continuation.resumeWithException(exception)
                },
            )
        }
        proxy.use { image ->
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            // Decode at reduced size straight away: a 12 MP JPEG bitmap is
            // ~50 MB, and we only ever need ~1.5 MP.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= LONG_EDGE) sample *= 2
            val bitmap = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: throw IllegalStateException("could not decode the captured frame")
            rotate(bitmap, image.imageInfo.rotationDegrees)
        }
    }
}
