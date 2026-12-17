//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BleSessionApi.kt
//
//  The radio behind an interface (port of the iOS BLESession protocol). Android's
//  BluetoothGatt cannot be meaningfully faked, so it lives behind `BleSessionApi`
//  in the app module and BleLink's state machine is tested against a mock.
//
//  GATT contract: docs/ble-protocol.md §GATT + Addendum C.
//    service   4b564d00-…  advertised, scan-filtered on
//    frames    4b564d01-…  write-without-response, phone → bridge
//    status    4b564d02-…  read/notify, the status bitfield
//    responses 4b564d03-…  notify, GET_INFO replies byte-identical to TCP
//    note      4b564d04-…  write-without-response, UTF-8 display text (Addendum E,
//                          optional: a bridge without it is normal)
//
//  The session reports `sessionDidConnect` only once the notify subscriptions are
//  live, so a probe can never be written before there is anywhere for the answer
//  to land. Every callback arrives on the link's (main) thread.

package am.resonator.kontrolator.core

object BleUuid {
    const val SERVICE = "4b564d00-6b76-6d5f-6b6e-74726c723031"
    const val FRAMES = "4b564d01-6b76-6d5f-6b6e-74726c723031"
    const val STATUS = "4b564d02-6b76-6d5f-6b6e-74726c723031"
    const val RESPONSES = "4b564d03-6b76-6d5f-6b6e-74726c723031"
    const val NOTE = "4b564d04-6b76-6d5f-6b6e-74726c723031"
}

/** A bridge seen while scanning. `id` is the peripheral's MAC address on Android. */
data class DiscoveredBridge(
    val id: String,
    val name: String,
    /** dBm; closer to zero is nearer. Refreshed on every advertisement. */
    val rssi: Int,
)

/** Why the radio is unusable, in words the operator can act on. */
enum class BleAvailability(val problem: String?) {
    UNKNOWN(null),
    READY(null),
    POWERED_OFF("Bluetooth is off. Turn it on in Settings."),
    UNAUTHORIZED("Kontrolator is not allowed to use Bluetooth. Grant the permission."),
    UNSUPPORTED("This device has no Bluetooth LE."),
}

interface BleSessionListener {
    fun availabilityChanged(availability: BleAvailability)
    fun discovered(bridge: DiscoveredBridge)

    /** Connected, service and characteristics discovered, notifications subscribed. */
    fun sessionDidConnect()
    fun sessionFailed(reason: String)
    fun sessionDisconnected(reason: String?)

    /** Bytes from the responses characteristic (GET_INFO replies). */
    fun receivedResponse(bytes: ByteArray)

    /** The status bitfield (docs/ble-protocol.md §Status characteristic). */
    fun receivedStatus(byte: Int)

    /** Write-without-response has drained; more can be queued. */
    fun readyToSend()
}

interface BleSessionApi {
    var listener: BleSessionListener?
    val availability: BleAvailability

    /** Largest single write-without-response payload (ATT_MTU − 3). */
    val maximumWriteLength: Int

    /**
     * Android allows one outstanding GATT operation, even for write-without-
     * response: false while a write is in flight, true once its callback landed.
     */
    val canSendWithoutResponse: Boolean

    fun startScan()
    fun stopScan()
    fun connect(id: String)
    fun disconnect()

    /**
     * One write-without-response to the frames characteristic. Returns false when
     * the stack refused to queue it (Android answers GATT_BUSY to a write issued
     * while another is in flight) — the frame has NOT left the phone and the
     * caller must keep it.
     */
    fun write(data: ByteArray): Boolean

    /** Whether the connected bridge serves the Note characteristic. False until connected. */
    val supportsNote: Boolean get() = false

    /**
     * One write-without-response to the Note characteristic. Shares the radio's
     * one-operation-at-a-time gate with `write`, so callers hold it to the same
     * `canSendWithoutResponse` discipline. No-op on a bridge without the characteristic.
     */
    fun writeNote(data: ByteArray): Boolean = false
}
