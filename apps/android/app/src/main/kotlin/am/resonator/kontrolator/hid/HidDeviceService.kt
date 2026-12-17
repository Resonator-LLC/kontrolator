//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidDeviceService.kt
//
//  Foreground service held while a host is connected to the phone's HID device.
//  It exists for one reason: this phone IS somebody's keyboard, and Android must
//  not kill the process (taking the registration and the connection with it)
//  just because the screen went off or the operator switched apps. There is no
//  3 s bridge watchdog in HID mode — process death with a key held leaves it
//  held until the host's own timeout — so process lifetime is the safety story.
//
//  Two Android rules shape the lifecycle below:
//    · every startForegroundService() MUST be answered by startForeground()
//      within seconds, even if a stop arrives first — a host that connects,
//      drops and reconnects during pairing does exactly that, and the naive
//      start/stopService pair crashes the whole app with
//      ForegroundServiceDidNotStartInTimeException. So the service goes
//      foreground in onCreate, and a stop that races a start is remembered
//      and honoured right after.
//    · starting a foreground service from the background is refused on
//      Android 12+; a refusal is logged, not fatal — the HID link keeps
//      working without the service, only its resilience is lost.
//
//  The gateway links deliberately get no service: they are cheap to re-prove and
//  follow the release-and-drop-on-background rule instead.

package am.resonator.kontrolator.hid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import am.resonator.kontrolator.R

class HidDeviceService : Service() {

    companion object {
        private const val TAG = "kontrolator-hid-svc"
        private const val CHANNEL_ID = "hid-device"
        private const val NOTIFICATION_ID = 1

        @Volatile
        private var instance: HidDeviceService? = null

        /** A stop that arrived while a start was still in flight. */
        @Volatile
        private var stopPending = false

        fun start(context: Context) {
            stopPending = false
            if (instance != null) return
            try {
                context.startForegroundService(Intent(context, HidDeviceService::class.java))
            } catch (error: Exception) {
                // IllegalStateException / ForegroundServiceStartNotAllowedException:
                // the app is in the background. The link still works; it is
                // just not shielded from process death until the app returns.
                Log.w(TAG, "could not start the foreground service: $error")
            }
        }

        fun stop(context: Context) {
            val running = instance
            if (running != null) {
                running.finish()
            } else {
                // Started but not yet created: onCreate will go foreground and
                // then stop itself, keeping the OS's bookkeeping happy.
                stopPending = true
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.hid_service_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        // Foreground immediately — before onStartCommand — so no ordering of
        // stop/start can leave a startForegroundService() unanswered.
        goForeground()
        if (stopPending) {
            stopPending = false
            finish()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        // The session restarts us explicitly when a host reconnects; a zombie
        // service with no host would only confuse the notification shade.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun goForeground() {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.hid_service_title))
            .setContentText(getString(R.string.hid_service_text))
            // Status-bar icons must be flat and single-colour: the themed-icon layer is exactly that.
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .build()
        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (error: Exception) {
            // ForegroundServiceStartNotAllowedException and friends: nothing to
            // hold; get out of the OS's way instead of taking the app down.
            Log.w(TAG, "startForeground refused: $error")
            stopSelf()
        }
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
