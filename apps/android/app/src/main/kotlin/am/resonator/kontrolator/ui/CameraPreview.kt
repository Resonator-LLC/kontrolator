//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CameraPreview.kt
//
//  A live viewfinder pointed at the target's monitor — the whole video path
//  of v1 — plus a still-capture use case for the pilotator: a frame is taken
//  only when the operator asks the pilotator something, and lives in memory
//  just long enough to be sent.

package am.resonator.kontrolator.ui

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import am.resonator.kontrolator.pilotator.FrameCapture
import android.util.Size
import android.view.Surface

@Composable
fun CameraPreview(
    modifier: Modifier = Modifier,
    onCaptureReady: (FrameCapture?) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val onReady by rememberUpdatedState(onCaptureReady)
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }

    // The activity handles orientation itself (configChanges), so CameraX is
    // never told about a turn and keeps stamping captures with the rotation of
    // the orientation the screen was opened in: a pilot screen opened in
    // portrait and turned to landscape sent the model sideways photos. Follow
    // the display on every configuration change.
    val configuration = LocalConfiguration.current
    LaunchedEffect(capture, configuration) {
        capture?.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
    }

    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        val executor = ContextCompat.getMainExecutor(context)
        future.addListener({
            val provider = try {
                future.get()
            } catch (_: java.util.concurrent.ExecutionException) {
                // Initialization can fail before bindToLifecycle on camera-less devices.
                onReady(null)
                return@addListener
            }
            val preview = Preview.Builder().build().apply {
                surfaceProvider = previewView.surfaceProvider
            }
            // ~1 MP is all the pilotator needs to read a screen; asking for
            // less than the sensor's max keeps capture fast on the phone.
            val imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        )
                        .build(),
                )
                .build()
            imageCapture.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
            try {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                capture = imageCapture
                onReady(FrameCapture(imageCapture, executor))
            } catch (_: Exception) {
                // No camera, or it is claimed elsewhere — the Control screen
                // shows its own message; input still works.
                onReady(null)
            }
        }, executor)

        onDispose {
            capture = null
            onReady(null)
            if (future.isDone) runCatching { future.get().unbindAll() }
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}
