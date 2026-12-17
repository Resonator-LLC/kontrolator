//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Permissions.kt
//
//  Per-mode runtime permission sets. Each transport asks for exactly what it
//  uses, when the operator picks it — never a wall of prompts at launch.

package am.resonator.kontrolator

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

object Permissions {

    /** Scan for and talk to the Pi bridge over BLE. */
    val bleBridge: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // BLE scanning below 31 is location-gated by the platform.
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Serve as a HID device: connect to the host, become discoverable, and post
     *  the foreground service's notification. */
    val phoneHid: Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    val camera: Array<String> = arrayOf(Manifest.permission.CAMERA)

    /** Talk to the pilotator. Requested when the mic is first tapped. */
    val microphone: Array<String> = arrayOf(Manifest.permission.RECORD_AUDIO)

    fun allGranted(context: Context, permissions: Array<String>): Boolean =
        permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
}
