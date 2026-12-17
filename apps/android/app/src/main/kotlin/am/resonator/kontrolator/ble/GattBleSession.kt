//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  GattBleSession.kt
//
//  BleSessionApi over the real radio: BluetoothLeScanner + BluetoothGatt. The
//  Android-specific traps live here so BleLink stays platform-free:
//    · One outstanding GATT operation at a time, even write-without-response.
//      canSendWithoutResponse = "no write in flight"; onCharacteristicWrite
//      clears it and pokes the link's drain.
//    · The default ATT MTU is 23; requestMtu(185) per the protocol's SHOULD.
//      Purely an optimization — one-frame-per-write fits in 20 bytes anyway —
//      so a peripheral that never answers onMtuChanged gets a fallback timer.
//    · Setup is sequenced through callbacks: connect → MTU → discover →
//      subscribe Responses (CCCD) → subscribe Status → only then didConnect,
//      preserving the invariant that the probe cannot be written before its
//      reply has somewhere to land.
//    · GATT callbacks arrive on binder threads; everything is posted to main.

package am.resonator.kontrolator.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import am.resonator.kontrolator.core.BleAvailability
import am.resonator.kontrolator.core.BleSessionApi
import am.resonator.kontrolator.core.BleSessionListener
import am.resonator.kontrolator.core.BleUuid
import am.resonator.kontrolator.core.DiscoveredBridge
import androidx.core.content.ContextCompat
import java.util.UUID

class GattBleSession(private val context: Context) : BleSessionApi {

    companion object {
        const val TAG = "kontrolator-ble"

        /** Log every GATT write and its callback with timestamps (benchmark runs only). */
        @Volatile
        var traceWrites = false
        const val REQUESTED_MTU = 185
        const val MTU_FALLBACK_MILLIS = 1_000L
        /** A write whose callback is this late is presumed lost; the radio is not wedged for it. */
        const val STUCK_WRITE_MILLIS = 1_000L
        val SERVICE: UUID = UUID.fromString(BleUuid.SERVICE)
        val FRAMES: UUID = UUID.fromString(BleUuid.FRAMES)
        val STATUS: UUID = UUID.fromString(BleUuid.STATUS)
        val RESPONSES: UUID = UUID.fromString(BleUuid.RESPONSES)
        val NOTE: UUID = UUID.fromString(BleUuid.NOTE)
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    override var listener: BleSessionListener? = null

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = manager.adapter

    private var gatt: BluetoothGatt? = null
    private var frames: BluetoothGattCharacteristic? = null
    /** Addendum E display text; null on a bridge that does not serve it. */
    private var note: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var writeInFlight = false
    private var writeStartedAt = 0L
    /** Notifications we are still waiting to come up before declaring connected. */
    private val pendingSubscriptions = mutableListOf<BluetoothGattCharacteristic>()
    private var scanning = false

    init {
        // Adapter on/off transitions; permission changes surface on the next call.
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    main.post { listener?.availabilityChanged(availability) }
                }
            },
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
        )
    }

    private fun hasPermission(name: String): Boolean =
        ContextCompat.checkSelfPermission(context, name) == PackageManager.PERMISSION_GRANTED

    private val hasRuntimePermissions: Boolean
        get() = if (Build.VERSION.SDK_INT >= 31) {
            hasPermission(Manifest.permission.BLUETOOTH_SCAN) &&
                hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    override val availability: BleAvailability
        get() {
            val adapter = adapter ?: return BleAvailability.UNSUPPORTED
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
                return BleAvailability.UNSUPPORTED
            }
            if (!hasRuntimePermissions) return BleAvailability.UNAUTHORIZED
            return if (adapter.isEnabled) BleAvailability.READY else BleAvailability.POWERED_OFF
        }

    /** Call after a permission grant so the link re-reads availability. */
    fun refreshAvailability() {
        main.post { listener?.availabilityChanged(availability) }
    }

    override val maximumWriteLength: Int get() = mtu - 3

    override val canSendWithoutResponse: Boolean get() = frames != null && !writeInFlight

    override val supportsNote: Boolean get() = note != null

    // MARK: Scanning

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName
                ?: runCatching { result.device.name }.getOrNull()
                ?: "kontrolator"
            val bridge = DiscoveredBridge(id = result.device.address, name = name, rssi = result.rssi)
            main.post { listener?.discovered(bridge) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post { listener?.sessionFailed("Bluetooth scan failed (code $errorCode)") }
        }
    }

    override fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        // Filter on the service so we never enumerate the neighbourhood's earbuds.
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
        } catch (error: SecurityException) {
            main.post { listener?.availabilityChanged(BleAvailability.UNAUTHORIZED) }
        }
    }

    override fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
        }
    }

    // MARK: Connection

    override fun connect(id: String) {
        val adapter = adapter ?: return
        stopScan()
        closeGatt()
        val device = try {
            adapter.getRemoteDevice(id)
        } catch (error: IllegalArgumentException) {
            main.post { listener?.sessionFailed("That bridge is no longer reachable") }
            return
        }
        mtu = 23
        writeInFlight = false
        try {
            gatt = device.connectGatt(
                context,
                false, // the link's retry ladder owns reconnection
                gattCallback,
                android.bluetooth.BluetoothDevice.TRANSPORT_LE,
            )
        } catch (error: SecurityException) {
            main.post { listener?.availabilityChanged(BleAvailability.UNAUTHORIZED) }
        }
    }

    override fun disconnect() {
        closeGatt()
    }

    private fun closeGatt() {
        val gatt = gatt ?: return
        this.gatt = null
        frames = null
        note = null
        pendingSubscriptions.clear()
        writeInFlight = false
        try {
            gatt.disconnect()
            gatt.close()
        } catch (_: SecurityException) {
        }
    }

    // MARK: Writes

    override fun write(data: ByteArray): Boolean {
        val characteristic = frames ?: return false
        return writeTo(characteristic, data)
    }

    override fun writeNote(data: ByteArray): Boolean {
        Log.d(TAG, "note ${data.size} B: ${data.decodeToString()}")
        return writeTo(note ?: return false, data)
    }

    private fun writeTo(characteristic: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        val gatt = gatt ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (writeInFlight) {
            if (now - writeStartedAt < STUCK_WRITE_MILLIS) {
                // BENCH-1 (2026-09-08): the stack answers GATT_BUSY here and the
                // frame would be gone. Say no; the link keeps it and tries again.
                if (traceWrites) Log.i(TAG, "W-BUSY t=${System.currentTimeMillis()} mono=$now")
                return false
            }
            // A callback that never came: the reason the link's watchdog exists.
            // Treat it as lost rather than wedge the radio forever.
            Log.w(TAG, "write callback missing for ${now - writeStartedAt} ms — assuming lost")
        }
        writeInFlight = true
        writeStartedAt = now
        if (traceWrites) {
            Log.i(
                TAG,
                "W t=${System.currentTimeMillis()} mono=${android.os.SystemClock.elapsedRealtime()} " +
                    "${if (characteristic === frames) "frames" else "note"} ${data.joinToString("") { "%02x".format(it) }}",
            )
        }
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(
                    characteristic,
                    data,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                characteristic.value = data
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        } catch (error: SecurityException) {
            false
        }
        if (!ok) {
            // The stack refused to queue it; do not wedge the drain on a callback
            // that will never come.
            writeInFlight = false
            Log.w(TAG, "writeCharacteristic refused ${data.size} bytes to ${characteristic.uuid}")
        }
        return ok
    }

    // MARK: GATT callbacks (binder thread → main)

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // MTU first; discovery follows from onMtuChanged or the fallback.
                        val requested = try {
                            g.requestMtu(REQUESTED_MTU)
                        } catch (error: SecurityException) {
                            false
                        }
                        if (requested) {
                            main.postDelayed({
                                if (g === gatt && frames == null && pendingSubscriptions.isEmpty()) {
                                    discoverServices(g)
                                }
                            }, MTU_FALLBACK_MILLIS)
                        } else {
                            discoverServices(g)
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        val wasOurs = g === gatt
                        closeGatt()
                        if (wasOurs) {
                            listener?.sessionDisconnected(
                                if (status == BluetoothGatt.GATT_SUCCESS) null
                                else "The bridge went away (status $status)",
                            )
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                if (frames == null && pendingSubscriptions.isEmpty()) discoverServices(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener?.sessionFailed("Service discovery failed (status $status)")
                    return@post
                }
                val service = g.getService(SERVICE)
                if (service == null) {
                    listener?.sessionFailed("That device does not serve the Kontrolator control service")
                    return@post
                }
                val framesChar = service.getCharacteristic(FRAMES)
                if (framesChar == null) {
                    listener?.sessionFailed("The bridge has no frames characteristic")
                    return@post
                }
                val responses = service.getCharacteristic(RESPONSES)
                if (responses == null) {
                    // Without responses there is no way to answer GET_INFO, and a
                    // link we cannot prove is a link we will not use.
                    listener?.sessionFailed("The bridge has no responses characteristic — it predates Addendum C")
                    return@post
                }
                frames = framesChar
                // Optional (Addendum E). Android caches a device's GATT table, so a
                // bridge upgraded to serve it may not show it until Bluetooth is
                // toggled or the phone forgets the device — absence is normal either way.
                note = service.getCharacteristic(NOTE)
                Log.i(TAG, "bridge ${if (note != null) "serves" else "has no"} note characteristic")

                // Subscribe BEFORE anyone can probe: didConnect is withheld until
                // these land — sequenced one at a time through the op queue.
                pendingSubscriptions.clear()
                pendingSubscriptions.add(responses)
                service.getCharacteristic(STATUS)?.let { pendingSubscriptions.add(it) }
                subscribeNext(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener?.sessionFailed("Subscribing to ${descriptor.characteristic.uuid} failed")
                    return@post
                }
                pendingSubscriptions.removeAll { it.uuid == descriptor.characteristic.uuid }
                if (pendingSubscriptions.isEmpty()) {
                    listener?.sessionDidConnect()
                } else {
                    subscribeNext(g)
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g !== gatt) return@post
                writeInFlight = false
                if (traceWrites) {
                    Log.i(TAG, "WACK t=${System.currentTimeMillis()} mono=${android.os.SystemClock.elapsedRealtime()} status=$status")
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "write to ${characteristic.uuid} failed (status $status)")
                }
                listener?.readyToSend()
            }
        }

        // API 33+ shape.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            deliverNotification(g, characteristic.uuid, value)
        }

        // Pre-33 shape (minSdk 28).
        @Deprecated("pre-33 callback")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            deliverNotification(g, characteristic.uuid, characteristic.value ?: return)
        }

        private fun deliverNotification(g: BluetoothGatt, uuid: UUID, value: ByteArray) {
            main.post {
                if (g !== gatt) return@post
                when (uuid) {
                    RESPONSES -> listener?.receivedResponse(value)
                    STATUS -> value.firstOrNull()?.let {
                        listener?.receivedStatus(it.toInt() and 0xFF)
                    }
                }
            }
        }
    }

    private fun discoverServices(g: BluetoothGatt) {
        val ok = try {
            g.discoverServices()
        } catch (error: SecurityException) {
            false
        }
        if (!ok) listener?.sessionFailed("Could not start service discovery")
    }

    private fun subscribeNext(g: BluetoothGatt) {
        val characteristic = pendingSubscriptions.firstOrNull() ?: return
        try {
            g.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(CCCD)
            if (descriptor == null) {
                listener?.sessionFailed("${characteristic.uuid} has no CCCD to subscribe through")
                return
            }
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
            if (!ok) listener?.sessionFailed("Subscribing to ${characteristic.uuid} was refused")
        } catch (error: SecurityException) {
            listener?.availabilityChanged(BleAvailability.UNAUTHORIZED)
        }
    }
}
