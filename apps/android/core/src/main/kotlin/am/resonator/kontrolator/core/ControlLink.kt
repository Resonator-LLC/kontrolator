//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ControlLink.kt
//
//  The seam the input path talks through. Three implementations: TcpLink (dev,
//  phone → TCP :8329 → pi-gadget), BleLink (product, phone → BLE → pi-gadget) and
//  HidLink (phone IS the bridge — Bluetooth HID device straight to the target).
//  Nothing above this interface may know about sockets, GATT or HID profiles.
//
//  Threading contract: links are main-thread confined. Every method and every
//  listener callback runs on the single-threaded dispatcher of the CoroutineScope
//  the link was built with (Dispatchers.Main in the app, a test dispatcher in
//  tests). Platform sessions post their callbacks onto that thread.

package am.resonator.kontrolator.core

import am.resonator.kontrolator.core.pilotator.Capabilities
import kotlinx.coroutines.flow.StateFlow

/** Where a link is in its lifecycle. Drives the Connect screen's status line. */
sealed class LinkState {
    data object Idle : LinkState()

    /** Looking for bridges (BLE scan) or waiting for a host to pair (HID mode). */
    data object Scanning : LinkState()

    data object Connecting : LinkState()

    /** Transport is up; GET_INFO sent, reply not yet in. */
    data object Probing : LinkState()

    /** Probe answered — the bridge identified itself. */
    data class Ready(val bridge: BridgeInfo) : LinkState()

    /** Disconnected, will retry at `retryAtMillis` (epoch ms). `reason` is user-facing. */
    data class Retrying(val reason: String, val attempt: Int, val retryAtMillis: Long) : LinkState()

    /** Given up, or a failure retrying cannot fix. */
    data class Failed(val reason: String) : LinkState()

    val info: BridgeInfo? get() = (this as? Ready)?.bridge
    val isReady: Boolean get() = this is Ready
}

/** What the GET_INFO reply told us (docs/ble-protocol.md Addendum A.1). */
data class BridgeInfo(
    val implementation: Implementation,
    /**
     * True when the far side is wired to a live host — for the Pi, the OTG cable
     * is in a target that enumerated the gadget; for HID mode, the Bluetooth host
     * is connected. False means frames go nowhere.
     */
    val targetConnected: Boolean,
    /** Raw reply, kept so the Connect screen can show the bytes. Empty when synthesized. */
    val raw: ByteArray = ByteArray(0),
) {
    /** The version byte distinguishes the things that can be on the far end. */
    sealed class Implementation(val label: String) {
        data object PiGadget : Implementation("pi-gadget") // 0x30 — kontrolator_gadgetd
        data object NanoKvmChip : Implementation("NanoKVM") // 0x38 — the real CH9329
        data object Flipper : Implementation("Flipper") // 0x31 — kontrolator FAP on a Flipper Zero
        /** No probe on the far end at all: this phone is the bridge. */
        data object PhoneHid : Implementation("phone-HID")
        data class Unknown(val versionByte: Int) :
            Implementation("unknown (0x%02X)".format(versionByte))

        companion object {
            fun fromVersionByte(byte: Int): Implementation = when (byte) {
                0x30 -> PiGadget
                0x38 -> NanoKvmChip
                0x31 -> Flipper
                else -> Unknown(byte)
            }
        }
    }

    val hexReply: String get() = raw.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    override fun equals(other: Any?): Boolean =
        other is BridgeInfo && implementation == other.implementation &&
            targetConnected == other.targetConnected && raw.contentEquals(other.raw)

    override fun hashCode(): Int = 31 * implementation.hashCode() + raw.contentHashCode()
}

/**
 * The bridge's live status bitfield (docs/ble-protocol.md §Status characteristic).
 * Only transports with a status channel report it; TCP has none in v1. HID mode
 * synthesizes it from the host's LED output report.
 */
data class BridgeStatus(val raw: Int) {
    val targetLinkUp: Boolean get() = raw and 0x01 != 0
    val numLock: Boolean get() = raw and 0x02 != 0
    val capsLock: Boolean get() = raw and 0x04 != 0
    val scrollLock: Boolean get() = raw and 0x08 != 0
    val absPointerDegraded: Boolean get() = raw and 0x40 != 0
    val lastWriteHadInvalidFrames: Boolean get() = raw and 0x80 != 0
}

/** Anything that can carry CH9329 frames to a target. */
interface ControlLink {
    val state: StateFlow<LinkState>

    /** Live status from the bridge, where the transport has a channel for it. */
    val bridgeStatus: StateFlow<BridgeStatus?>

    /**
     * Frames handed to the transport since the link came up. Diagnostic: it tells
     * an operator whether the app is emitting at all.
     */
    val framesSent: StateFlow<Int>

    /** Last user-facing error, kept for the Connect screen after the state moves on. */
    val lastError: StateFlow<String?>

    /**
     * What this link's far end can actually do (docs/ble-protocol.md Addendum
     * H). Derived from the GET_INFO identity and the status bits until
     * tentacles ship a real capability report; a transport that learns better
     * overrides this.
     *
     * Read by the pilotator so the model is never offered an action the bridge
     * will not perform, and by the Connect screen so a person can see it.
     */
    val capabilities: Capabilities
        get() = Capabilities.derivedFrom(state.value.info, bridgeStatus.value)

    fun connect()
    fun disconnect()

    /**
     * Frames are sent in order. Callers pass complete frames — a frame is never
     * split across a send (docs/ble-protocol.md §Frames characteristic).
     */
    fun send(frames: List<ByteArray>)

    /** RESET + local state clear. Idempotent, and safe to call when not connected. */
    fun releaseAll()

    /**
     * Display text for the bridge's panel (docs/ble-protocol.md Addendum E) —
     * never input. Latest wins; blank clears. Transports without a note channel
     * ignore it, so callers write freely and never ask whether it went anywhere.
     */
    fun note(text: String) {}
}

fun ControlLink.send(frame: ByteArray) = send(listOf(frame))
