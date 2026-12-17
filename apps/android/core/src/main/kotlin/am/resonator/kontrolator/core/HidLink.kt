//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidLink.kt
//
//  The Android-only third link: no bridge at all — the phone registers as a
//  Bluetooth HID keyboard+mouse and the target machine pairs with IT. Everything
//  above the ControlLink seam (coordinator, keepalive, screens) cannot tell the
//  difference: frames come in, and this link decodes them back into the HID
//  reports they carry (HidReportDecoder) instead of putting them on a wire.
//
//  What maps where:
//    · GET_INFO never leaves the phone — there is no bridge to answer it, so the
//      link synthesizes BridgeInfo(phone-HID) the moment a host connects.
//    · RESET decodes to zero reports on both IDs — same release discipline as the
//      other links' teardown RESET.
//    · The host's LED output report becomes the status bitfield — caps lock on
//      the Control screen, which even the TCP link cannot offer.
//
//  There is no 3 s bridge watchdog in this mode: if the app dies with a key held,
//  the host keeps it held until its own supervision timeout. The mitigations are
//  the foreground service (the process is not killed casually) and release-all on
//  every teardown path; the coordinator's keepalive costs nothing here (identical
//  absolute reports are idempotent) and stays on for uniformity.

package am.resonator.kontrolator.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class HidLink(
    private val session: HidSessionApi,
    private val scope: CoroutineScope,
    var policy: RetryPolicy = RetryPolicy(),
) : ControlLink, HidSessionListener {

    private val stateFlow = MutableStateFlow<LinkState>(LinkState.Idle)
    override val state: StateFlow<LinkState> = stateFlow

    private val availabilityFlow = MutableStateFlow(HidAvailability.UNKNOWN)
    val availability: StateFlow<HidAvailability> = availabilityFlow

    private val framesSentFlow = MutableStateFlow(0)
    override val framesSent: StateFlow<Int> = framesSentFlow

    private val lastErrorFlow = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = lastErrorFlow

    private val statusFlow = MutableStateFlow<BridgeStatus?>(null)
    override val bridgeStatus: StateFlow<BridgeStatus?> = statusFlow

    /** The host we are serving, or dialling. */
    var targetHost: String? = null
        private set

    /** Frames the decoder refused — diagnostics, mirrors the bridge's counter. */
    var droppedFrames = 0
        private set

    private var registered = false
    private var attempt = 0

    /** When the current host connected (epoch ms), to tell a real session from a flap. */
    private var connectedAtMillis = 0L

    /**
     * A host that accepts and drops within this window is refusing us (BlueZ
     * without our HID record, a stack rejecting the descriptor…) — not a
     * blip. Such a connection does not reset the backoff, so the ladder
     * climbs to its cap instead of hammering the host twice a second.
     */
    var flapWindowMillis: Long = 2_000
    private var retryJob: Job? = null
    private var registerJob: Job? = null
    private var dialJob: Job? = null
    private var isStopping = false

    init {
        availabilityFlow.value = session.availability
        session.listener = this
    }

    val bondedHosts: List<HidHost> get() = session.bondedHosts

    // MARK: Lifecycle

    /**
     * Register as a HID device and dial `hostId`, or — with null — register and
     * wait for a host to connect to us (first-time pairing: the operator makes the
     * phone discoverable and pairs from the target's Bluetooth settings).
     */
    fun connect(hostId: String?) {
        cancelPendingWork()
        isStopping = false
        targetHost = hostId
        attempt = 0
        openConnection()
    }

    override fun connect() = connect(targetHost)

    private fun openConnection() {
        if (session.availability != HidAvailability.READY) {
            stateFlow.value = LinkState.Failed(
                session.availability.problem ?: "Bluetooth is unavailable",
            )
            return
        }
        stateFlow.value = LinkState.Connecting

        if (registered) {
            dialOrWait()
            return
        }
        session.register()

        // Some OEM stacks silently refuse the HID device role: registerApp never
        // answers. Time it out into an honest failure instead of "Connecting…".
        registerJob?.cancel()
        registerJob = scope.launch {
            delay(policy.connectTimeoutMillis)
            if (registered || stateFlow.value != LinkState.Connecting) return@launch
            lastErrorFlow.value = HidAvailability.UNSUPPORTED.problem
            stateFlow.value = LinkState.Failed(HidAvailability.UNSUPPORTED.problem!!)
        }
    }

    private fun dialOrWait() {
        val host = targetHost
        if (host != null) {
            dial(host)
        } else {
            // Waiting for the host to come to us — pairing flow. No timeout: the
            // operator is at the target's Bluetooth settings, on their own clock.
            stateFlow.value = LinkState.Scanning
        }
    }

    override fun disconnect() {
        isStopping = true
        cancelPendingWork()
        releaseAll()
        stateFlow.value = LinkState.Idle
        statusFlow.value = null
        session.disconnect()
        // Always drop the registration: leaking it blocks every later register()
        // until Bluetooth restarts — and another HID app on the phone too.
        session.unregister()
        registered = false
    }

    /** Make the phone visible so a new target can pair from its settings. */
    fun requestDiscoverable() = session.requestDiscoverable()

    // MARK: Send

    override fun send(frames: List<ByteArray>) {
        if (!stateFlow.value.isReady) return
        for (frame in frames) deliver(frame)
        framesSentFlow.value += frames.size
    }

    /** The last absolute report sent, so a release can lift buttons where the pointer IS. */
    private var lastAbsolute: ByteArray? = null

    override fun releaseAll() {
        // Bypasses the ready gate deliberately, like every other link: a teardown
        // is exactly when a stuck key needs clearing.
        session.sendReport(HidReportDecoder.KEYBOARD_REPORT_ID, ByteArray(HidReportDecoder.KEYBOARD_REPORT_SIZE))
        session.sendReport(HidReportDecoder.MOUSE_REPORT_ID, ByteArray(HidReportDecoder.MOUSE_REPORT_SIZE))
        // Not a zero report: absolute 0,0 is the top-left corner, so zeroing would
        // fling the pointer there. Buttons up at the last position instead.
        lastAbsolute?.let { last ->
            val up = last.copyOf().also { it[0] = 0; it[5] = 0 }
            session.sendReport(HidReportDecoder.ABSOLUTE_REPORT_ID, up)
            lastAbsolute = up
        }
    }

    private fun deliver(frame: ByteArray) {
        when (val decoded = HidReportDecoder.decode(frame)) {
            is HidReportDecoder.Decoded.Keyboard ->
                session.sendReport(HidReportDecoder.KEYBOARD_REPORT_ID, decoded.report)

            is HidReportDecoder.Decoded.MouseRel ->
                session.sendReport(HidReportDecoder.MOUSE_REPORT_ID, decoded.report)

            is HidReportDecoder.Decoded.MouseAbs -> {
                session.sendReport(HidReportDecoder.ABSOLUTE_REPORT_ID, decoded.report)
                lastAbsolute = decoded.report
            }

            HidReportDecoder.Decoded.Reset -> releaseAll()

            // No bridge to ask; the link synthesized its info when the host connected.
            HidReportDecoder.Decoded.GetInfo -> Unit

            is HidReportDecoder.Decoded.Unsupported -> droppedFrames += 1
        }
    }

    // MARK: Session listener

    override fun availabilityChanged(availability: HidAvailability) {
        availabilityFlow.value = availability
        val problem = availability.problem
        if (problem != null && !isStopping) {
            lastErrorFlow.value = problem
            stateFlow.value = LinkState.Failed(problem)
        }
    }

    override fun appStatusChanged(registered: Boolean) {
        this.registered = registered
        if (registered) {
            registerJob?.cancel()
            registerJob = null
            if (stateFlow.value == LinkState.Connecting) dialOrWait()
            return
        }
        if (isStopping) return
        // The stack pulled the registration out from under us (Bluetooth restart,
        // another HID app took over). Nothing to retry against.
        lastErrorFlow.value = HidAvailability.UNSUPPORTED.problem
        stateFlow.value = LinkState.Failed(HidAvailability.UNSUPPORTED.problem!!)
    }

    override fun hostConnected(host: HidHost) {
        cancelPendingWork()
        targetHost = host.id
        connectedAtMillis = System.currentTimeMillis()
        framesSentFlow.value = 0
        lastErrorFlow.value = null
        statusFlow.value = BridgeStatus(0x01) // target link up; locks unknown yet
        stateFlow.value = LinkState.Ready(
            BridgeInfo(
                implementation = BridgeInfo.Implementation.PhoneHid,
                targetConnected = true,
            ),
        )
    }

    override fun hostDisconnected(reason: String?) {
        if (isStopping) return
        dialJob?.cancel(); dialJob = null
        statusFlow.value = null
        val host = targetHost
        if (host == null) {
            // Pairing mode: go back to waiting rather than dialling nothing.
            stateFlow.value = LinkState.Scanning
            return
        }

        val lasted = System.currentTimeMillis() - connectedAtMillis
        val flapped = connectedAtMillis != 0L && lasted < flapWindowMillis
        // A session that actually lasted earns a fresh ladder; a flap keeps climbing.
        if (!flapped && stateFlow.value is LinkState.Ready) attempt = 0
        val why = reason ?: if (flapped) {
            "The host dropped the link right after connecting — it may not know this phone as a keyboard yet"
        } else {
            "The host went away"
        }
        lastErrorFlow.value = why
        attempt += 1
        val maxAttempts = policy.maxAttempts
        if (maxAttempts != null && attempt > maxAttempts) {
            stateFlow.value = LinkState.Failed(why)
            return
        }
        val delayMillis = policy.delayMillis(attempt)
        stateFlow.value = LinkState.Retrying(
            reason = why,
            attempt = attempt,
            retryAtMillis = System.currentTimeMillis() + delayMillis,
        )
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMillis)
            if (isStopping) return@launch
            // Still registered: the host may also reconnect to us on its own; a
            // host-initiated connection lands as hostConnected and wins.
            if (stateFlow.value !is LinkState.Ready) dial(host)
        }
    }

    /**
     * Dial a host and arm a timeout. A host that is off, out of range or asleep
     * may never produce a connection-state callback (some stacks report nothing
     * for a failed dial), which left the row on "Connecting…" with every Connect
     * button locked. The timeout feeds the ordinary retry ladder instead.
     */
    private fun dial(host: String) {
        dialJob?.cancel()
        session.connect(host)
        dialJob = scope.launch {
            delay(policy.connectTimeoutMillis)
            if (isStopping || stateFlow.value is LinkState.Ready) return@launch
            hostDisconnected("The host did not answer")
        }
    }

    override fun ledsChanged(leds: Int) {
        // LED report bits (num, caps, scroll) → the status bitfield's positions,
        // with target-link-up set — a host that sets LEDs is a host that is there.
        var raw = 0x01
        if (leds and 0x01 != 0) raw = raw or 0x02 // num
        if (leds and 0x02 != 0) raw = raw or 0x04 // caps
        if (leds and 0x04 != 0) raw = raw or 0x08 // scroll
        statusFlow.value = BridgeStatus(raw)
    }

    private fun cancelPendingWork() {
        retryJob?.cancel(); retryJob = null
        registerJob?.cancel(); registerJob = null
        dialJob?.cancel(); dialJob = null
    }
}
