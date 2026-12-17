// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.bench

import am.resonator.kontrolator.pilotator.*
import am.resonator.kontrolator.ui.CameraPreview
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** ADB-only, local CameraX check without a control link. Never log images or planner input. */
class CameraCheckActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        setContent {
            var allowed by remember {
                mutableStateOf(
                    checkSelfPermission(Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            val permission =
                rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    allowed = it
                }
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    if (allowed) CheckPreview { finish() }
                    else
                        Box(contentAlignment = Alignment.Center) {
                            Button({ permission.launch(Manifest.permission.CAMERA) }) {
                                Text("Enable camera for local test")
                            }
                        }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }
}

@Composable
private fun CheckPreview(close: () -> Unit) {
    var capture by remember { mutableStateOf<FrameCapture?>(null) }
    var running by remember { mutableStateOf(false) }
    var message by remember {
        mutableStateOf("Fit the whole display and its bezel in the preview.")
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    Row(Modifier.fillMaxSize().safeDrawingPadding()) {
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            CameraPreview(Modifier.aspectRatio(4f / 3)) { capture = it }
        }
        Column(
            Modifier.width(234.dp)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceEvenly,
        ) {
            Text("Perspective check", style = MaterialTheme.typography.titleLarge)
            Text(message)
            Text(
                "Test logs numbers only. Save stores 8 photos in private cache for ADB.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                enabled = capture != null && !running,
                onClick = {
                    val camera = capture ?: return@Button
                    running = true
                    scope.launch {
                        try {
                            camera.calibration = Calibration(Correction.AUTOMATIC)
                            var hits = 0
                            val rows = mutableListOf<String>()
                            message = "Hold steady…"
                            delay(1500)
                            repeat(8) { i ->
                                val start = SystemClock.elapsedRealtimeNanos()
                                camera.capture()
                                val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                                val d = camera.detection.value
                                if (d.status == "automatic") hits++
                                rows.add(
                                    "sample=${i+1} totalMs=$ms edges=${d.supportedEdges} ${d.metadata()}"
                                )
                                Log.i("RigCamera", rows.last())
                                message =
                                    "${i+1} of 8 · $hits detected\n${d.status} · ${d.millis.toInt()} ms"
                                if (i < 7) delay(450)
                            }
                            withContext(Dispatchers.IO) {
                                File(context.cacheDir, "camera-check.txt")
                                    .writeText(rows.joinToString("\n"))
                            }
                            message = "Done · $hits of 8 detected"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = "Capture failed. Try again."
                            Log.w("RigCamera", "Capture failed ${e.javaClass.simpleName}")
                        } finally {
                            running = false
                        }
                    }
                },
            ) {
                Text("Test 8 photos")
            }
            OutlinedButton(
                enabled = capture != null && !running,
                onClick = {
                    val camera = capture ?: return@OutlinedButton
                    running = true
                    scope.launch {
                        val partial = File(context.cacheDir, "calibration.part")
                        try {
                            message = "Saving locally… Hold steady."
                            delay(1500)
                            withContext(Dispatchers.IO) {
                                ZipOutputStream(partial.outputStream().buffered()).use { zip ->
                                    zip.setLevel(0)
                                    repeat(8) { i ->
                                        val photo = camera.photograph()
                                        zip.putNextEntry(ZipEntry("screen-$i.png"))
                                        try {
                                            check(
                                                photo.compress(Bitmap.CompressFormat.PNG, 100, zip)
                                            )
                                        } finally {
                                            photo.recycle()
                                        }
                                        zip.closeEntry()
                                        withContext(Dispatchers.Main) {
                                            message = "Saved ${i+1} of 8"
                                        }
                                        if (i < 7) delay(400)
                                    }
                                }
                                check(partial.renameTo(File(context.cacheDir, "calibration.zip")))
                            }
                            message = "Saved 8 photos · You can close"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = "Save failed. Try again."
                        } finally {
                            partial.delete()
                            running = false
                        }
                    }
                },
            ) {
                Text("Save test set")
            }
            TextButton(onClick = close) { Text("Close") }
        }
    }
}
