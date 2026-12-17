//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BleLink.kt
//
//  The product transport (Amendment 4): phone → BLE → Pi (BlueZ GATT) → wired
//  USB HID. Same ControlLink contract as TcpLink, same guarantees — nothing is
//  called ready until GET_INFO answers, and nothing is ever left held down on the
//  target. Behaviour port of the iOS BLEClient.swift.
//
//  Two things BLE forces that TCP did not:
//    · Writes are write-without-response with no flow control of their own, so
//      they are queued and drained against canSendWithoutResponse. Firing blindly
//      silently drops frames, which for input means a key that never comes up.
//    · Payloads are capped at ATT_MTU−3, and a frame may never be split across a
//      write, so frames are packed whole into each write.

package am.resonator.kontrolator.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class BleLink(
    private val session: BleSessionApi,
    private val scope: CoroutineScope,
    var policy: RetryPolicy = RetryPolicy(),
) : ControlLink, BleSessionListener {

    private val stateFlow = MutableStateFlow<LinkState>(LinkState.Idle)
    override val state: StateFlow<LinkState> = stateFlow

    private val availabilityFlow = MutableStateFlow(BleAvailability.UNKNOWN)
    val availability: StateFlow<BleAvailability> = availabilityFlow

    /** Bridges seen while scanning, nearest first. */
    private val discoveredFlow = MutableStateFlow<List<DiscoveredBridge>>(emptyList())
    val discovered: StateFlow<List<DiscoveredBridge>> = discoveredFlow

    private val framesSentFlow = MutableStateFlow(0)
    override val framesSent: StateFlow<Int> = framesSentFlow

    private val lastErrorFlow = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = lastErrorFlow

    /** Latest status bitfield, when the bridge serves the status characteristic. */
    private val statusFlow = MutableStateFlow<BridgeStatus?>(null)
    override val bridgeStatus: StateFlow<BridgeStatus?> = statusFlow

    private var parser = CH9329Parser()
    private val outbox = ArrayDeque<ByteArray>()
    private var drainJob: Job? = null

    /**
     * Display text waiting for the radio (Addendum E). One slot, not a queue: a
     * write replaces the previous note, so only the newest is worth sending.
     * Frames always go first — input must never wait behind a status line.
     */
    private var pendingNote: ByteArray? = null

    /** What the bridge last saw, so a duplicate is skipped and a reconnect restores it. */
    private var shownNote: ByteArray? = null
    private var wantedNote: ByteArray? = null

    /** How long a frame may wait for the radio before it is written regardless (ms). */
    var writeStallGraceMillis: Long = 100

    /**
     * Whether several whole frames may share one write. The contract allows it
     * (§Frames characteristic: "1..n complete frames"), but a bridge that parses
     * only the first frame of a write silently swallows the rest, and the frame
     * that comes second is the key-UP: the target then holds the key and
     * auto-repeats it forever. Off until a bridge is PROVEN to parse n frames per
     * write; one frame per write is always legal.
     */
    var packsMultipleFramesPerWrite = false

    private var connectedBridge: String? = null
    private var attempt = 0
    private var retryJob: Job? = null
    private var probeJob: Job? = null
    private var connectJob: Job? = null
    private var isStopping = false

    /** Set once we ask to scan, so a radio that powers on later starts scanning. */
    private var wantsScan = false

    /** Bumped on every teardown so a delayed disconnect cannot close a newer link. */
    private var generation = 0

    init {
        availabilityFlow.value = session.availability
        session.listener = this
    }

    // MARK: Scanning

    fun startScanning() {
        wantsScan = true
        discoveredFlow.value = emptyList()
        isStopping = false
        if (session.availability != BleAvailability.READY) return
        stateFlow.value = LinkState.Scanning
        session.startScan()
    }

    fun stopScanning() {
        wantsScan = false
        session.stopScan()
        if (stateFlow.value == LinkState.Scanning) stateFlow.value = LinkState.Idle
    }

    // MARK: Lifecycle

    /** Reconnect to the bridge we last used, or start scanning if there is none. */
    override fun connect() {
        val bridge = connectedBridge
        if (bridge != null) connect(bridge) else startScanning()
    }

    fun connect(bridge: String) {
        generation += 1
        cancelPendingWork()
        isStopping = false
        wantsScan = false
        connectedBridge = bridge
        attempt = 0
        openConnection()
    }

    private fun openConnection() {
        val bridge = connectedBridge ?: return
        if (session.availability != BleAvailability.READY) {
            stateFlow.value = LinkState.Failed(
                session.availability.problem ?: "Bluetooth is unavailable",
            )
            return
        }
        parser = CH9329Parser()
        outbox.clear()
        pendingNote = null
        shownNote = null
        framesSentFlow.value = 0
        stateFlow.value = LinkState.Connecting
        session.connect(bridge)

        // A peripheral can accept the connection and then never finish discovery —
        // observed against the real Pi: connected, no subscribes, dropped 30 s
        // later by the far end while this side sat in `connecting` with nothing to
        // time it out. Cover the whole connect→subscribed stretch, not just the probe.
        connectJob?.cancel()
        connectJob = scope.launch {
            delay(policy.connectTimeoutMillis)
            if (stateFlow.value != LinkState.Connecting) return@launch
            fail("The bridge accepted the connection but never finished service discovery")
        }
    }

    override fun disconnect() {
        isStopping = true
        wantsScan = false
        cancelPendingWork()
        releaseAll()
        // Do not leave "thinking…" on a panel nobody is driving any more.
        wantedNote = null
        if (shownNote?.isNotEmpty() == true) pendingNote = ByteArray(0)
        flushOutbox()
        stateFlow.value = LinkState.Idle

        // Write-without-response has no completion, and tearing the link down the
        // instant after writing can discard the RESET still sitting in the radio's
        // queue — which would leave a key held on the target. Give it a grace
        // period; `generation` makes sure a quick reconnect is not killed by this.
        generation += 1
        val generationAtTeardown = generation
        scope.launch {
            delay(150)
            if (generation != generationAtTeardown) return@launch
            // Whatever the radio never took is not going anywhere now; stop the
            // watchdog polling a closed session for it.
            drainJob?.cancel(); drainJob = null
            outbox.clear()
            pendingNote = null
            session.disconnect()
        }
    }

    // MARK: Probe

    private fun probe() {
        enqueue(listOf(CH9329.getInfo()))
        probeJob?.cancel()
        probeJob = scope.launch {
            delay(policy.probeTimeoutMillis)
            if (stateFlow.value != LinkState.Probing) return@launch
            fail("No GET_INFO reply — the bridge advertised the service but did not answer")
        }
    }

    // MARK: Send

    override fun send(frames: List<ByteArray>) {
        if (!stateFlow.value.isReady) return
        enqueue(frames)
        framesSentFlow.value += frames.size
    }

    override fun releaseAll() {
        // Bypasses the ready gate deliberately: a link tearing down is exactly when
        // a stuck key needs clearing.
        enqueue(listOf(CH9329.reset()))
    }

    override fun note(text: String) {
        val bytes = Note.encode(text)
        wantedNote = bytes
        if (!session.supportsNote || !stateFlow.value.isReady) return
        if (shownNote?.contentEquals(bytes) == true) {
            pendingNote = null
            return
        }
        pendingNote = bytes
        flushOutbox()
    }

    private fun enqueue(frames: List<ByteArray>) {
        if (packsMultipleFramesPerWrite) {
            outbox.addAll(packets(frames, session.maximumWriteLength))
        } else {
            outbox.addAll(frames.filter { it.isNotEmpty() })
        }
        flushOutbox()
    }

    /**
     * Drain while the radio will take writes. Anything left waits for
     * `readyToSend` — or, if that never comes, for the drain watchdog.
     */
    private fun flushOutbox() {
        while (outbox.isNotEmpty() && session.canSendWithoutResponse) {
            if (!writeHead()) break
        }
        if (outbox.isEmpty()) flushNote()
        startDrainIfNeeded()
    }

    /**
     * Write the frame at the head of the outbox. A refusal (the stack is busy)
     * leaves the frame where it is — BENCH-1 (2026-09-08) caught four key-UP
     * reports discarded here because the old code removed first and asked later.
     * Every write re-arms the drain watchdog, so the grace period is measured
     * from the last write actually issued, never from an older stall.
     */
    private fun writeHead(): Boolean {
        val frame = outbox.first()
        if (!session.write(frame)) return false
        outbox.removeFirst()
        restartDrain()
        return true
    }

    /**
     * The note goes only once the outbox is empty and the radio is free. It is
     * never force-written by the drain watchdog: a status line that arrives late
     * costs nothing, unlike a key-up.
     */
    private fun flushNote() {
        val bytes = pendingNote ?: return
        if (!session.canSendWithoutResponse) return
        pendingNote = null
        shownNote = bytes
        session.writeNote(bytes)
    }

    /**
     * Never let a frame sit in the outbox waiting for a callback that may not
     * arrive. The frame most often left at the back of the queue is a key-UP: the
     * target then sees a key still held and auto-repeats it forever. After the
     * grace period we write anyway — a write the radio might drop is strictly
     * better than a key that never comes up.
     */
    private fun startDrainIfNeeded() {
        if (outbox.isEmpty() || drainJob != null) return
        restartDrain()
    }

    /** (Re)arm the watchdog: the grace period starts now. */
    private fun restartDrain() {
        drainJob?.cancel()
        drainJob = null
        if (outbox.isEmpty()) return
        drainJob = scope.launch {
            while (isActive) {
                delay(writeStallGraceMillis)
                if (outbox.isEmpty()) break
                if (session.canSendWithoutResponse) {
                    while (outbox.isNotEmpty() && session.canSendWithoutResponse) {
                        if (!session.write(outbox.first())) break
                        outbox.removeFirst()
                    }
                } else {
                    // Nothing has come back for a whole grace period: write anyway.
                    // A refusal keeps the frame — we are back here after the next
                    // grace period, and readyToSend() drains it the normal way
                    // the moment the radio speaks.
                    if (session.write(outbox.first())) outbox.removeFirst()
                }
            }
            drainJob = null
        }
    }

    // MARK: Failure and retry

    private fun fail(reason: String) {
        if (isStopping) return
        lastErrorFlow.value = reason
        session.disconnect()
        drainJob?.cancel(); drainJob = null
        outbox.clear()
        pendingNote = null
        shownNote = null

        attempt += 1
        val maxAttempts = policy.maxAttempts
        if (maxAttempts != null && attempt > maxAttempts) {
            stateFlow.value = LinkState.Failed(reason)
            return
        }
        val delayMillis = policy.delayMillis(attempt)
        stateFlow.value = LinkState.Retrying(
            reason = reason,
            attempt = attempt,
            retryAtMillis = System.currentTimeMillis() + delayMillis,
        )

        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMillis)
            if (isStopping) return@launch
            openConnection()
        }
    }

    private fun cancelPendingWork() {
        retryJob?.cancel(); retryJob = null
        probeJob?.cancel(); probeJob = null
        connectJob?.cancel(); connectJob = null
        drainJob?.cancel(); drainJob = null
    }

    // MARK: Session listener

    override fun availabilityChanged(availability: BleAvailability) {
        availabilityFlow.value = availability
        if (availability != BleAvailability.READY) {
            val problem = availability.problem
            if (problem != null && !isStopping) {
                lastErrorFlow.value = problem
                stateFlow.value = LinkState.Failed(problem)
            }
            return
        }
        // The radio came up after we asked for something; honour the request now.
        if (wantsScan) {
            startScanning()
        } else if (connectedBridge != null && !stateFlow.value.isReady && !isStopping) {
            openConnection()
        }
    }

    override fun discovered(bridge: DiscoveredBridge) {
        val current = discoveredFlow.value.toMutableList()
        val index = current.indexOfFirst { it.id == bridge.id }
        if (index >= 0) {
            // Advertisements arrive many times a second. Rewriting RSSI on every one
            // rebuilds the row that often, which makes the list jitter and makes it
            // genuinely hard to tap. Only meaningful signal changes are worth a redraw.
            if (abs(current[index].rssi - bridge.rssi) >= SIGNIFICANT_RSSI_CHANGE) {
                current[index] = current[index].copy(rssi = bridge.rssi)
                discoveredFlow.value = sorted(current)
            }
        } else {
            current.add(bridge)
            discoveredFlow.value = sorted(current)
        }
    }

    /**
     * Nearest first, but bucketed: raw dBm reorders constantly at the same
     * distance, and a list that reshuffles under the thumb is a list you cannot tap.
     */
    private fun sorted(bridges: List<DiscoveredBridge>): List<DiscoveredBridge> =
        bridges.sortedWith(
            compareByDescending<DiscoveredBridge> { it.rssi / SIGNIFICANT_RSSI_CHANGE }
                .thenBy { it.name },
        )

    override fun sessionDidConnect() {
        connectJob?.cancel()
        connectJob = null
        attempt = 0
        stateFlow.value = LinkState.Probing
        probe()
    }

    override fun sessionFailed(reason: String) {
        fail(reason)
    }

    override fun sessionDisconnected(reason: String?) {
        if (isStopping) return
        fail(reason ?: "The bridge went away")
    }

    override fun receivedResponse(bytes: ByteArray) {
        // Byte-identical to the TCP reply (Addendum C), so the same parser applies.
        for (frame in parser.consume(bytes)) {
            val info = CH9329Parser.info(frame) ?: continue
            probeJob?.cancel()
            probeJob = null
            lastErrorFlow.value = null
            stateFlow.value = LinkState.Ready(info)
            // A bridge that came back (or a fresh one) shows nothing until told;
            // restore what the operator last wanted on its panel.
            wantedNote?.let { if (it.isNotEmpty()) note(it.decodeToString()) }
        }
    }

    override fun receivedStatus(byte: Int) {
        statusFlow.value = BridgeStatus(byte)
    }

    override fun readyToSend() {
        flushOutbox()
    }

    companion object {
        /** dBm of change worth redrawing for. Below this it is noise, not movement. */
        const val SIGNIFICANT_RSSI_CHANGE = 6

        /**
         * Pack whole frames into writes of at most `maxLength` bytes. A frame is
         * never split; one too large for a write goes alone rather than being
         * silently truncated (cannot happen with the v1 command set — the longest
         * frame is 14 bytes and the smallest legal ATT payload is 20).
         */
        fun packets(frames: List<ByteArray>, maxLength: Int): List<ByteArray> {
            if (maxLength <= 0) return emptyList()
            val packets = mutableListOf<ByteArray>()
            var current = mutableListOf<Byte>()

            for (frame in frames) {
                if (frame.isEmpty()) continue
                if (frame.size > maxLength) {
                    if (current.isNotEmpty()) {
                        packets.add(current.toByteArray())
                        current = mutableListOf()
                    }
                    packets.add(frame)
                    continue
                }
                if (current.size + frame.size > maxLength) {
                    packets.add(current.toByteArray())
                    current = mutableListOf()
                }
                current.addAll(frame.asList())
            }
            if (current.isNotEmpty()) packets.add(current.toByteArray())
            return packets
        }
    }
}
