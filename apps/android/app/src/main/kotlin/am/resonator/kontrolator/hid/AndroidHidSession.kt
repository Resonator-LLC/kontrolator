//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  AndroidHidSession.kt
//
//  HidSessionApi over BluetoothHidDevice (API 28+). The platform traps owned
//  here, so HidLink stays policy-only:
//    · The profile proxy is asynchronous: register() first binds the proxy, then
//      registerApp()s from onServiceConnected. Some OEM stacks never deliver the
//      proxy or refuse registerApp — HidLink's timeout turns that silence into an
//      honest failure.
//    · unregister() ALWAYS unregisterApp()s and closes the proxy: a leaked
//      registration blocks every register() on the whole phone until Bluetooth
//      restarts.
//    · The host can ask for the current report (GET_REPORT); the session caches
//      the last report per ID and answers from that cache.
//    · LED output reports arrive on the interrupt channel or as SET_REPORT; both
//      funnel into ledsChanged.
//    · While a host is connected, the foreground service keeps the process (and
//      with it the registration and the host's keyboard) alive.

package am.resonator.kontrolator.hid

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import am.resonator.kontrolator.core.HidAvailability
import am.resonator.kontrolator.core.HidHost
import am.resonator.kontrolator.core.HidSessionApi
import am.resonator.kontrolator.core.HidSessionListener
import androidx.core.content.ContextCompat

class AndroidHidSession(private val context: Context) : HidSessionApi {

    private companion object {
        const val TAG = "kontrolator-hid"
        const val DISCOVERABLE_SECONDS = 120
    }

    override var listener: HidSessionListener? = null

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = manager.adapter

    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    /** The host of the dial in flight, until the stack says connected or disconnected. */
    private var dialing: BluetoothDevice? = null
    private var wantsRegistration = false

    /** Last report sent per ID — the GET_REPORT answer. */
    private val lastReports = mutableMapOf<Int, ByteArray>()

    init {
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    main.post { listener?.availabilityChanged(availability) }
                }
            },
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
        )
    }

    private val hasConnectPermission: Boolean
        get() = Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    override val availability: HidAvailability
        get() {
            val adapter = adapter ?: return HidAvailability.UNSUPPORTED
            if (!hasConnectPermission) return HidAvailability.UNAUTHORIZED
            return if (adapter.isEnabled) HidAvailability.READY else HidAvailability.POWERED_OFF
        }

    /** Call after a permission grant so the link re-reads availability. */
    fun refreshAvailability() {
        main.post { listener?.availabilityChanged(availability) }
    }

    override val bondedHosts: List<HidHost>
        get() = try {
            adapter?.bondedDevices.orEmpty().map { device ->
                HidHost(
                    id = device.address,
                    name = device.name ?: device.address,
                    bonded = true,
                    deviceClass = device.bluetoothClass?.deviceClass,
                )
            }
        } catch (error: SecurityException) {
            emptyList()
        }

    // MARK: Registration

    override fun register() {
        wantsRegistration = true
        if (hid != null) {
            registerApp()
            return
        }
        val adapter = adapter ?: return
        val bound = adapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile != BluetoothProfile.HID_DEVICE) return
                    main.post {
                        hid = proxy as BluetoothHidDevice
                        if (wantsRegistration) registerApp()
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile != BluetoothProfile.HID_DEVICE) return
                    main.post {
                        hid = null
                        listener?.appStatusChanged(false)
                    }
                }
            },
            BluetoothProfile.HID_DEVICE,
        )
        // false = this stack does not expose the profile at all. Say nothing and
        // let the link's registration timeout produce the honest failure text.
        if (!bound) Log.w(TAG, "getProfileProxy(HID_DEVICE) refused — no HID device role on this stack")
    }

    private fun registerApp() {
        val hid = hid ?: return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "kontrolator",
            "kontrolator phone keyboard and trackpad",
            "rahar",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            HidDescriptors.REPORT_MAP,
        )
        val ok = try {
            hid.registerApp(sdp, null, null, ContextCompat.getMainExecutor(context), callback)
        } catch (error: SecurityException) {
            main.post { listener?.availabilityChanged(HidAvailability.UNAUTHORIZED) }
            return
        }
        if (!ok) Log.w(TAG, "registerApp refused — another HID app may hold the slot")
    }

    override fun unregister() {
        wantsRegistration = false
        val hid = hid ?: return
        try {
            hid.unregisterApp()
        } catch (error: SecurityException) {
            Log.w(TAG, "unregisterApp without permission")
        }
        adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        this.hid = null
        host = null
        lastReports.clear()
        HidDeviceService.stop(context)
    }

    // MARK: Host connection

    override fun connect(hostId: String) {
        val hid = hid ?: return
        val adapter = adapter ?: return
        try {
            val device = adapter.getRemoteDevice(hostId)
            dialing = device
            hid.connect(device)
        } catch (error: SecurityException) {
            main.post { listener?.availabilityChanged(HidAvailability.UNAUTHORIZED) }
        } catch (error: IllegalArgumentException) {
            main.post { listener?.hostDisconnected("That host address is not valid") }
        }
    }

    override fun disconnect() {
        val hid = hid ?: return
        val host = host ?: return
        try {
            hid.disconnect(host)
        } catch (_: SecurityException) {
        }
    }

    override fun requestDiscoverable() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (error: SecurityException) {
            main.post { listener?.availabilityChanged(HidAvailability.UNAUTHORIZED) }
        }
    }

    // MARK: Reports

    override fun sendReport(reportId: Int, report: ByteArray): Boolean {
        val hid = hid ?: return false
        val host = host ?: return false
        lastReports[reportId] = report.copyOf()
        return try {
            hid.sendReport(host, reportId, report)
        } catch (error: SecurityException) {
            false
        }
    }

    // MARK: Profile callbacks (already on the main executor)

    private val callback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.i(TAG, "app registered=$registered plugged=${pluggedDevice?.address}")
            listener?.appStatusChanged(registered)
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.i(
                TAG,
                "host ${device.address} state=" + when (state) {
                    BluetoothProfile.STATE_CONNECTING -> "connecting"
                    BluetoothProfile.STATE_CONNECTED -> "connected"
                    BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
                    BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
                    else -> state.toString()
                },
            )
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    dialing = null
                    HidDeviceService.start(context)
                    listener?.hostConnected(
                        HidHost(
                            id = device.address,
                            name = try {
                                device.name ?: device.address
                            } catch (error: SecurityException) {
                                device.address
                            },
                            bonded = true,
                        ),
                    )
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host?.address == device.address) {
                        host = null
                        dialing = null
                        HidDeviceService.stop(context)
                        listener?.hostDisconnected(null)
                    } else if (dialing?.address == device.address) {
                        // A dial that failed (host off, out of range, refusing):
                        // the stack reports connecting → disconnected without a
                        // connected in between. Report it, or the row stays on
                        // "Connecting…" and the link never retries.
                        dialing = null
                        listener?.hostDisconnected("Could not reach the host")
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val hid = hid ?: return
            val reportId = id.toInt() and 0xFF
            val cached = lastReports[reportId] ?: when (reportId) {
                HidDescriptorsIds.KEYBOARD -> ByteArray(8)
                HidDescriptorsIds.MOUSE -> ByteArray(4)
                HidDescriptorsIds.ABSOLUTE -> ByteArray(6)
                else -> {
                    try {
                        hid.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
                    } catch (_: SecurityException) {
                    }
                    return
                }
            }
            try {
                hid.replyReport(device, type, id, cached)
            } catch (_: SecurityException) {
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            if ((id.toInt() and 0xFF) == HidDescriptorsIds.KEYBOARD && data.isNotEmpty()) {
                listener?.ledsChanged(data[0].toInt() and 0xFF)
            }
            try {
                hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
            } catch (_: SecurityException) {
            }
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            // LED updates usually arrive here rather than as SET_REPORT.
            if ((reportId.toInt() and 0xFF) == HidDescriptorsIds.KEYBOARD && data.isNotEmpty()) {
                listener?.ledsChanged(data[0].toInt() and 0xFF)
            }
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            // Boot or report protocol — our reports are boot-compatible either way.
            Log.i(TAG, "host set protocol $protocol")
        }
    }
}

/** The one CMD→report-ID table, shared in spirit with gadgetd's RID_KB/RID_MOUSE. */
private object HidDescriptorsIds {
    const val KEYBOARD = 1
    const val MOUSE = 2
    const val ABSOLUTE = 3
}
