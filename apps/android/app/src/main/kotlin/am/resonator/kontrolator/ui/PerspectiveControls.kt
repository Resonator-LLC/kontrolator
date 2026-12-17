// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.ui

import am.resonator.kontrolator.pilotator.*
import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PerspectiveButton(
    camera: FrameCapture,
    modifier: Modifier,
    enabled: Boolean,
    onOpen: () -> Unit,
) {
    val settings by camera.calibrationFlow.collectAsState()
    val result by camera.detection.collectAsState()
    val label =
        when {
            settings.mode == Correction.OFF -> "Perspective"
            result.status == "off" -> "Perspective · " + settings.mode.name.lowercase()
            result.status == "ratio" -> "Original · set ratio"
            result.corners.isEmpty() -> "Original · adjust"
            else -> "Straightened · " + settings.ratio.label
        }
    Text(
        label,
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier =
            modifier
                .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(22.dp))
                .clickable(enabled = enabled, onClick = onOpen)
                .padding(12.dp, 10.dp),
    )
}

/**
 * The calibration panel as a full-screen overlay in the activity's own window.
 * It was a Dialog first; a Dialog window gets no window insets on some phones
 * (Xiaomi, Android 16), so its Cancel and Apply sat under the navigation bar
 * in landscape and off-screen in portrait. In the activity window
 * safeDrawingPadding is the same one the rest of the app relies on.
 */
@Composable
internal fun PerspectiveOverlay(
    camera: FrameCapture,
    onClose: () -> Unit,
    onChanged: () -> Unit,
) {
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        CalibrationPanel(camera, camera.calibration, onClose) {
            camera.calibration = it
            camera.detection.value = Detection()
            onChanged()
            onClose()
        }
    }
}

@Composable
private fun CalibrationPanel(
    camera: FrameCapture,
    initial: Calibration,
    cancel: () -> Unit,
    save: (Calibration) -> Unit,
) {
    var mode by remember { mutableStateOf(initial.mode) }
    var preset by remember { mutableStateOf(initial.ratio) }
    var still by remember { mutableStateOf<Bitmap?>(null) }
    var detection by remember { mutableStateOf(Detection()) }
    var manual by remember { mutableStateOf(initial.corners) }
    var message by remember { mutableStateOf("Capturing display…") }
    // One still per panel; the automatic detection reruns on that still whenever
    // the ratio chip changes, with the same settings Apply will save, so the
    // outline and the "Detected" text describe what the assistant will get.
    LaunchedEffect(camera) {
        try {
            still = camera.photograph()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "Capture failed. Close and retry."
        }
    }
    LaunchedEffect(still, preset) {
        val image = still ?: return@LaunchedEffect
        try {
            detection =
                withContext(Dispatchers.Default) {
                    Perspective().correct(image, Calibration(Correction.AUTOMATIC, preset)).second
                }
            if (
                manual.isEmpty() || initial.width != image.width || initial.height != image.height
            ) {
                manual =
                    detection.corners.ifEmpty {
                        val w = image.width.toDouble()
                        val h = image.height.toDouble()
                        listOf(
                            Corner(w * .1, h * .2),
                            Corner(w * .9, h * .2),
                            Corner(w * .9, h * .8),
                            Corner(w * .1, h * .8),
                        )
                    }
            }
            message =
                if (detection.status == "ratio") "Automatic needs your screen's ratio: choose 16:9, 16:10, 4:3 or 21:9 above."
                else if (detection.corners.isEmpty()) "No clear screen. Use Manual or reposition."
                else
                    "Detected · ${(detection.confidence*100).toInt()}% · ${detection.millis.toInt()} ms"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "Capture failed. Close and retry."
        }
    }
    val photo = still
    val valid = photo != null && DisplayGeometry.valid(manual, photo.width, photo.height)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp)) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Correction.entries.forEach { option ->
                    FilterChip(
                        mode == option,
                        { mode = option },
                        { Text(option.name.lowercase().replaceFirstChar { it.uppercase() }) },
                    )
                }
                if (mode != Correction.OFF)
                    DisplayRatio.entries.forEach { ratio ->
                        FilterChip(preset == ratio, { preset = ratio }, { Text(ratio.label) })
                    }
            }
            Box(
                Modifier.fillMaxWidth().weight(1f).background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                if (photo != null) {
                    val q =
                        when (mode) {
                            Correction.OFF -> emptyList()
                            Correction.MANUAL -> manual
                            Correction.AUTOMATIC -> detection.corners
                        }
                    val current by rememberUpdatedState(q)
                    Box(Modifier.aspectRatio(photo.width.toFloat() / photo.height)) {
                        Image(
                            photo.asImageBitmap(),
                            "Calibration photo",
                            Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                        Canvas(
                            Modifier.matchParentSize().pointerInput(photo, mode) {
                                if (mode != Correction.MANUAL) return@pointerInput
                                var index = 0
                                fun position(p: Offset) =
                                    Corner(
                                        (p.x.toDouble() / size.width).coerceIn(0.0, 1.0) *
                                            photo.width,
                                        (p.y.toDouble() / size.height).coerceIn(0.0, 1.0) *
                                            photo.height,
                                    )
                                detectDragGestures(
                                    onDragStart = { p ->
                                        index =
                                            current.indices.minBy {
                                                (current[it] - position(p)).length()
                                            }
                                    }
                                ) { change, _ ->
                                    change.consume()
                                    manual =
                                        manual.toMutableList().also {
                                            it[index] = position(change.position)
                                        }
                                }
                            }
                        ) {
                            fun screen(c: Corner) =
                                Offset(
                                    (c.x * size.width / photo.width).toFloat(),
                                    (c.y * size.height / photo.height).toFloat(),
                                )
                            val color =
                                if (mode == Correction.MANUAL && !valid) Color.Red else Color.Cyan
                            for (i in q.indices) {
                                drawLine(color, screen(q[i]), screen(q[(i + 1) % 4]), 2.dp.toPx())
                                drawCircle(
                                    color,
                                    9.dp.toPx(),
                                    screen(q[i]),
                                    style = Stroke(3.dp.toPx()),
                                )
                            }
                        }
                    }
                }
            }
            Text(
                if (mode == Correction.MANUAL && photo != null)
                    "Drag corners to the active display. Keep the phone still."
                else message,
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(cancel) { Text("Cancel") }
                Button(
                    onClick = {
                        save(
                            if (mode == Correction.MANUAL && photo != null)
                                Calibration(mode, preset, manual, photo.width, photo.height)
                            else Calibration(mode, preset)
                        )
                    },
                    enabled =
                        when (mode) {
                            Correction.MANUAL -> valid
                            Correction.AUTOMATIC -> preset != DisplayRatio.AUTO
                            Correction.OFF -> true
                        },
                ) {
                    Text("Apply")
                }
            }
        }
    }
}
