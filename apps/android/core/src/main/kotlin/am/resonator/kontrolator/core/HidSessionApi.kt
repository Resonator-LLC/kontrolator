//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidSessionApi.kt
//
//  The Bluetooth HID device profile behind an interface, so HidLink's state
//  machine is testable without a radio (the same trick as BleSessionApi). The
//  Android implementation wraps BluetoothHidDevice; callbacks arrive on the
//  link's (main) thread.
//
//  The session owns the platform details — registerApp / SDP record / report
//  descriptors / replyReport for host GET_REPORTs (it caches the last report per
//  ID for that). The link owns policy: state, retries, teardown discipline.

package am.resonator.kontrolator.core

/** A Bluetooth host this phone could serve as a keyboard/mouse. */
data class HidHost(
    /** MAC address. */
    val id: String,
    val name: String,
    /** Bonded (paired) already — connect() can dial it directly. */
    val bonded: Boolean,
    /** Bluetooth Class of Device (major | minor), when the stack reports one. */
    val deviceClass: Int? = null,
) {
    val kind: DeviceKind get() = DeviceKind.fromClassOfDevice(deviceClass)
}

enum class HidAvailability(val problem: String?) {
    UNKNOWN(null),
    READY(null),
    POWERED_OFF("Bluetooth is off. Turn it on in Settings."),
    UNAUTHORIZED("Kontrolator is not allowed to use Bluetooth. Grant the permission."),
    /** The OEM stack does not offer the HID device role, or refused registration. */
    UNSUPPORTED("This phone's Bluetooth stack does not offer HID device mode."),
}

interface HidSessionListener {
    fun availabilityChanged(availability: HidAvailability)

    /** registerApp answered: the phone is (or is no longer) a HID device. */
    fun appStatusChanged(registered: Boolean)

    /** A host connected — input can flow. */
    fun hostConnected(host: HidHost)
    fun hostDisconnected(reason: String?)

    /** The host's LED output report (bit0 num, bit1 caps, bit2 scroll). */
    fun ledsChanged(leds: Int)
}

interface HidSessionApi {
    var listener: HidSessionListener?
    val availability: HidAvailability

    /** Hosts already bonded to this phone (likely targets to offer in the UI). */
    val bondedHosts: List<HidHost>

    /**
     * Register the HID app (SDP record + report map) with the stack. Answered via
     * `appStatusChanged`; some OEM stacks never answer — the link times that out.
     */
    fun register()

    /**
     * Drop the registration. MUST always be called on teardown: a leaked
     * registration blocks every later register() until Bluetooth restarts.
     */
    fun unregister()

    /** Dial a bonded host. Result arrives via hostConnected/hostDisconnected. */
    fun connect(hostId: String)

    /** Disconnect from the current host (the registration stays). */
    fun disconnect()

    /** Ask the OS to make the phone discoverable so a new host can pair with it. */
    fun requestDiscoverable()

    /** One input report to the connected host. False if the stack refused it. */
    fun sendReport(reportId: Int, report: ByteArray): Boolean
}
