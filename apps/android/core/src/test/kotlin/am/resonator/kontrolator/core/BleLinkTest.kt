//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BleLinkTest.kt
//
//  The radio is mocked and the state machine is tested for real — the ported iOS
//  BLEClientTests list. The GET_INFO reply used is the one the Pi actually sends
//  over TCP; Addendum C says BLE delivers it byte-identically.

package am.resonator.kontrolator.core

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MockBleSession : BleSessionApi {
    override var listener: BleSessionListener? = null
    override var availability = BleAvailability.READY
    override var maximumWriteLength = 20
    override var canSendWithoutResponse = true

    val writes = mutableListOf<ByteArray>()
    var isScanning = false
        private set
    val connectRequests = mutableListOf<String>()
    var disconnectCount = 0
        private set

    /**
     * When true, the radio reports itself busy after each write and never calls
     * readyToSend — the real-world case where a queued frame strands.
     */
    var goesBusyAfterEachWrite = false

    override fun startScan() {
        isScanning = true
    }

    override fun stopScan() {
        isScanning = false
    }

    override fun connect(id: String) {
        connectRequests.add(id)
    }

    override fun disconnect() {
        disconnectCount += 1
    }

    /**
     * When true, a write issued while busy is refused (returns false, nothing
     * recorded) — the Android API 33+ GATT_BUSY behaviour seen in BENCH-1.
     */
    var refusesWhenBusy = false
    var refusedWrites = 0
        private set

    override fun write(data: ByteArray): Boolean {
        if (refusesWhenBusy && !canSendWithoutResponse) {
            refusedWrites += 1
            return false
        }
        writes.add(data)
        if (goesBusyAfterEachWrite) canSendWithoutResponse = false
        return true
    }

    /** Addendum E: off by default, like a bridge that predates it. */
    override var supportsNote = false
    val noteWrites = mutableListOf<ByteArray>()

    override fun writeNote(data: ByteArray): Boolean {
        noteWrites.add(data)
        if (goesBusyAfterEachWrite) canSendWithoutResponse = false
        return true
    }

    /** Everything written, concatenated — the byte stream the bridge would see. */
    val writtenBytes: ByteArray get() = writes.fold(ByteArray(0)) { acc, w -> acc + w }

    // Driving the client from the "radio" side.

    fun simulateAvailability(availability: BleAvailability) {
        this.availability = availability
        listener?.availabilityChanged(availability)
    }

    fun simulateDiscovery(bridge: DiscoveredBridge) {
        listener?.discovered(bridge)
    }

    fun simulateConnected() {
        listener?.sessionDidConnect()
    }

    fun simulateGetInfoReply(version: Int = 0x30, targetConnected: Boolean = true) {
        val data = ByteArray(8)
        data[0] = version.toByte()
        data[1] = if (targetConnected) 1 else 0
        listener?.receivedResponse(CH9329.frame(0x81, data))
    }

    fun simulateStatus(byte: Int) {
        listener?.receivedStatus(byte)
    }

    fun simulateDisconnect(reason: String? = null) {
        listener?.sessionDisconnected(reason)
    }

    fun simulateReadyToSend() {
        canSendWithoutResponse = true
        listener?.readyToSend()
    }

    fun reset() = writes.clear()
}

class BleLinkTest {

    private val fastPolicy = RetryPolicy(
        probeTimeoutMillis = 200,
        connectTimeoutMillis = 300,
        baseRetryDelayMillis = 50,
        maxRetryDelayMillis = 50,
    )

    private fun TestScope.makeLink(session: MockBleSession) = BleLink(session, this, fastPolicy)

    private fun connectAndProve(link: BleLink, session: MockBleSession, bridge: String = "AA:BB:CC:DD:EE:FF") {
        link.connect(bridge)
        session.simulateConnected()
        session.simulateGetInfoReply()
        session.reset()
    }

    // MARK: Packing

    @Test
    fun framesArePackedWholeIntoWrites() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val down = state.frame // 14 bytes
        state.releaseAll()
        val up = state.frame

        // 20-byte writes cannot hold two 14-byte frames.
        val packets = BleLink.packets(listOf(down, up), maxLength = 20)
        assertEquals(2, packets.size)
        assertTrue(packets[0].contentEquals(down))
        assertTrue(packets[1].contentEquals(up))
    }

    @Test
    fun smallFramesShareAWrite() {
        val reset = CH9329.reset() // 6 bytes
        val packets = BleLink.packets(listOf(reset, reset, reset), maxLength = 20)
        assertEquals("three 6-byte frames fit in one 20-byte write", 1, packets.size)
        assertTrue(packets[0].contentEquals(reset + reset + reset))
    }

    @Test
    fun noWriteEverExceedsTheLimit() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val frames = List(9) { state.frame } + List(5) { CH9329.reset() }

        for (maxLength in listOf(20, 23, 64, 185, 512)) {
            for (packet in BleLink.packets(frames, maxLength)) {
                assertTrue(packet.size <= maxLength)
            }
        }
    }

    @Test
    fun packingLosesNothingAndSplitsNoFrame() {
        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val frames = listOf(state.frame, CH9329.reset(), CH9329.getInfo(), state.frame)
        val joined = BleLink.packets(frames, 20).fold(ByteArray(0)) { acc, p -> acc + p }
        assertTrue(joined.contentEquals(frames.fold(ByteArray(0)) { acc, f -> acc + f }))

        // And every write starts on a frame boundary.
        for (packet in BleLink.packets(frames, 20)) {
            assertEquals(0x57, packet[0].toInt() and 0xFF)
            assertEquals(0xAB, packet[1].toInt() and 0xFF)
        }
    }

    // MARK: Scanning

    @Test
    fun scanningCollectsBridgesNearestFirst() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.startScanning()
        assertTrue(session.isScanning)
        assertEquals(LinkState.Scanning, link.state.value)

        session.simulateDiscovery(DiscoveredBridge("far", "kontrolator-3abc", -70))
        session.simulateDiscovery(DiscoveredBridge("near", "kontrolator-beef", -40))

        assertEquals(2, link.discovered.value.size)
        assertEquals("the nearest bridge tops the list", "near", link.discovered.value.first().id)
    }

    @Test
    fun rediscoveryUpdatesSignalWithoutDuplicating() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.startScanning()
        session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-3abc", -80))
        session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-3abc", -45))

        assertEquals(1, link.discovered.value.size)
        assertEquals("a real move in signal is shown", -45, link.discovered.value.first().rssi)
    }

    @Test
    fun signalNoiseDoesNotChurnTheList() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.startScanning()
        session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-16bf", -70))
        val settled = link.discovered.value.first().rssi

        for (noise in listOf(-71, -69, -72, -70, -68, -71)) {
            session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-16bf", noise))
        }
        assertEquals("jitter within a few dBm must not redraw the row", settled, link.discovered.value.first().rssi)
    }

    @Test
    fun orderIsStableForBridgesAtSimilarDistance() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.startScanning()
        session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-aaaa", -70))
        session.simulateDiscovery(DiscoveredBridge("b", "kontrolator-bbbb", -68))
        val firstOrder = link.discovered.value.map { it.id }

        // Signals cross slightly — within the same bucket, so order must not flip.
        session.simulateDiscovery(DiscoveredBridge("a", "kontrolator-aaaa", -68))
        session.simulateDiscovery(DiscoveredBridge("b", "kontrolator-bbbb", -70))
        assertEquals("rows must not swap under the operator's thumb", firstOrder, link.discovered.value.map { it.id })
    }

    @Test
    fun scanWaitsForTheRadioAndStartsWhenItComesUp() = runTest {
        val session = MockBleSession()
        session.availability = BleAvailability.POWERED_OFF
        val link = makeLink(session)
        link.startScanning()
        assertFalse("cannot scan with the radio off", session.isScanning)

        session.simulateAvailability(BleAvailability.READY)
        assertTrue("scanning starts as soon as Bluetooth comes back", session.isScanning)
    }

    @Test
    fun radioOffSurfacesAnActionableProblem() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        session.simulateAvailability(BleAvailability.POWERED_OFF)
        assertEquals(LinkState.Failed(BleAvailability.POWERED_OFF.problem!!), link.state.value)
        assertEquals(BleAvailability.POWERED_OFF, link.availability.value)
    }

    // MARK: Probe

    @Test
    fun probeIsSentOnlyAfterSubscriptionsAreLive() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        assertEquals("nothing may be written before the session says connected", 0, session.writtenBytes.size)

        session.simulateConnected()
        assertTrue("GET_INFO is the first thing on the wire", session.writtenBytes.contentEquals(CH9329.getInfo()))
        assertEquals(LinkState.Probing, link.state.value)
        link.disconnect()
    }

    @Test
    fun getInfoReplyOverBleIsParsedLikeTheTcpOne() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()
        session.simulateGetInfoReply(version = 0x30, targetConnected = true)

        assertEquals(BridgeInfo.Implementation.PiGadget, link.state.value.info?.implementation)
        assertEquals(true, link.state.value.info?.targetConnected)
        link.disconnect()
    }

    @Test
    fun replySplitAcrossNotificationsStillProvesTheLink() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()

        // A notification is not a frame boundary; the parser has to reassemble.
        val data = ByteArray(8)
        data[0] = 0x30
        data[1] = 1
        val frame = CH9329.frame(0x81, data)
        link.receivedResponse(frame.copyOfRange(0, 5))
        assertFalse(link.state.value.isReady)
        link.receivedResponse(frame.copyOfRange(5, frame.size))
        assertTrue(link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun silentBridgeFailsTheProbe() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()
        // Past the 200 ms probe timeout but before the earliest retry (240 ms).
        advanceTimeBy(210)

        val state = link.state.value
        assertTrue("expected a retry, got $state", state is LinkState.Retrying)
        assertTrue((state as LinkState.Retrying).reason.contains("GET_INFO"))
        link.disconnect()
    }

    @Test
    fun aConnectionThatNeverFinishesDiscoveryTimesOutAndRetries() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        assertEquals(LinkState.Connecting, link.state.value)
        // No simulateConnected() — discovery stalls.

        // Past the 300 ms connect timeout but before the earliest retry (340 ms).
        advanceTimeBy(310)
        val state = link.state.value
        assertTrue("a stalled connection must not hang forever, got $state", state is LinkState.Retrying)
        assertTrue((state as LinkState.Retrying).reason.contains("service discovery"))
        link.disconnect()
    }

    @Test
    fun connectTimeoutIsCancelledOnceSubscribed() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()
        assertEquals(LinkState.Probing, link.state.value)

        // Past the connect timeout: having subscribed, it must not fire. (The probe
        // timeout will — that is a different reason.)
        advanceTimeBy(500)
        val state = link.state.value
        if (state is LinkState.Retrying) {
            assertFalse("connect timeout fired after success", state.reason.contains("service discovery"))
        }
        link.disconnect()
    }

    // MARK: Sending

    @Test
    fun framesAreRefusedBeforeTheLinkIsProven() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()
        session.reset()

        link.send(CH9329.mouseRelative(dx = 5, dy = 5))
        assertEquals("no input on an unproven link", 0, session.writes.size)
        link.disconnect()
    }

    @Test
    fun framesGoOutOnceReady() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        val move = CH9329.mouseRelative(dx = 5, dy = 5)
        link.send(move)
        assertTrue(session.writtenBytes.contentEquals(move))
        assertEquals(1, link.framesSent.value)
        link.disconnect()
    }

    @Test
    fun writesQueueWhenTheRadioIsBusyAndDrainWhenItIsReady() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.canSendWithoutResponse = false

        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val down = state.frame
        state.releaseAll()
        val up = state.frame
        link.send(listOf(down, up))

        assertEquals("a busy radio must not be written to", 0, session.writes.size)

        session.simulateReadyToSend()
        assertTrue(
            "queued frames — including the key-up — must all arrive",
            session.writtenBytes.contentEquals(down + up),
        )
        link.disconnect()
    }

    @Test
    fun aKeyUpIsNeverDroppedByBackpressure() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.canSendWithoutResponse = false

        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        link.send(state.frame)
        state.releaseAll()
        link.send(state.frame)

        session.simulateReadyToSend()
        // The last 14 bytes are the all-zero keyboard report: the key came up.
        val written = session.writtenBytes
        assertTrue(written.copyOfRange(written.size - 14, written.size).contentEquals(state.frame))
        link.disconnect()
    }

    /**
     * The bug the drain watchdog exists for: typing a character made the target
     * repeat it forever. The key-DOWN went out, the radio went busy, and the
     * key-UP sat in the outbox with nothing to drain it.
     */
    @Test
    fun keyUpIsDeliveredEvenWhenTheRadioNeverSignalsReady() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.goesBusyAfterEachWrite = true

        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val down = state.frame
        state.releaseAll()
        val up = state.frame
        link.send(listOf(down, up))

        advanceTimeBy(1_000)
        val written = session.writtenBytes
        assertTrue(written.size >= down.size + up.size)
        assertTrue(
            "the key-up must arrive even if the radio never calls back",
            written.copyOfRange(written.size - up.size, written.size).contentEquals(up),
        )
        link.disconnect()
    }

    /**
     * BENCH-1 on real hardware (2026-09-08, phone → Pi → funberry): the watchdog
     * ticked 3 ms after a key-down write, force-wrote the key-up while the radio
     * was busy, Android answered GATT_BUSY, and the key-up was gone. Four
     * releases lost in one typed sentence.
     */
    @Test
    fun aRefusedWriteIsKeptAndDeliveredLater() = runTest {
        val session = MockBleSession().apply { refusesWhenBusy = true }
        val link = makeLink(session)
        connectAndProve(link, session)
        session.goesBusyAfterEachWrite = true

        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val down = state.frame
        state.releaseAll()
        val up = state.frame
        link.send(listOf(down, up))
        assertEquals("the down goes out, the up waits", 1, session.writes.size)

        // The radio stays silent past the grace period: the watchdog tries, is refused.
        advanceTimeBy(350)
        assertTrue("the watchdog must have tried", session.refusedWrites >= 1)
        assertEquals("a refused frame is not a sent frame", 1, session.writes.size)

        session.simulateReadyToSend()
        assertTrue(
            "the key-up must still be delivered once the radio is free",
            session.writtenBytes.contentEquals(down + up),
        )
        link.disconnect()
        advanceTimeBy(200) // teardown stops the watchdog polling a radio that stays busy
    }

    /**
     * Chief's requirement after BENCH-1: strictly one write in flight, the next
     * gated on the callback, the rest queued — and NO write is ever even
     * attempted while one is in flight, so the stack never gets to refuse one.
     * Down+up arrive far faster than the radio's callback.
     */
    @Test
    fun downAndUpFasterThanTheCallbackCauseZeroRefusalsAndLoseNothing() = runTest {
        val session = MockBleSession().apply { refusesWhenBusy = true }
        val link = makeLink(session)
        connectAndProve(link, session)
        session.goesBusyAfterEachWrite = true

        val state = CH9329.KeyboardState()
        val frames = mutableListOf<ByteArray>()
        for (key in listOf(CH9329.Key.A, CH9329.Key.B, CH9329.Key.C)) {
            state.press(key.usage); frames.add(state.frame)
            state.releaseAll(); frames.add(state.frame)
        }
        // Six frames handed over in the same instant; the radio answers each
        // write ~15 ms later, as the real one did in BENCH-1.
        link.send(frames)
        repeat(frames.size) {
            advanceTimeBy(15)
            session.simulateReadyToSend()
        }

        assertEquals("no write may be attempted while one is in flight", 0, session.refusedWrites)
        assertEquals(frames.size, session.writes.size)
        for ((i, frame) in frames.withIndex()) {
            assertTrue("frame $i out of order or lost", session.writes[i].contentEquals(frame))
        }
        link.disconnect()
        advanceTimeBy(200)
    }

    @Test
    fun theWatchdogGraceIsMeasuredFromTheLastWriteNotFromAnOlderStall() = runTest {
        val session = MockBleSession().apply { refusesWhenBusy = true }
        val link = makeLink(session)
        connectAndProve(link, session)

        // A stall arms the watchdog at t0.
        session.canSendWithoutResponse = false
        link.send(CH9329.mouseRelative(dx = 1, dy = 1))
        advanceTimeBy(95)
        // The radio frees up just before the tick; the next write goes out at once
        // and the one after it queues behind it.
        session.goesBusyAfterEachWrite = true
        session.simulateReadyToSend()
        assertEquals(1, session.writes.size)
        link.send(CH9329.mouseRelative(dx = 2, dy = 2))
        assertEquals("radio busy again: the second frame waits", 1, session.writes.size)

        // The OLD tick (t0 + 100) would fire 5 ms after that write and be refused.
        advanceTimeBy(50)
        assertEquals("no forced write within the grace period of the last write", 0, session.refusedWrites)
        link.disconnect()
        advanceTimeBy(200)
    }

    @Test
    fun theOutboxAlwaysDrains() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.goesBusyAfterEachWrite = true

        repeat(5) { link.send(CH9329.mouseRelative(dx = 1, dy = 1)) }
        advanceTimeBy(2_000)
        assertTrue("nothing may strand in the queue", session.writes.size >= 5)
        link.disconnect()
    }

    /**
     * The second cause of the repeat-forever bug: a key-down and its key-up fit in
     * one write once the MTU is negotiated, and a bridge that reads only the first
     * frame leaves the key held. Each frame gets its own write by default.
     */
    @Test
    fun keyDownAndKeyUpNeverShareAWrite() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.maximumWriteLength = 182 // post-negotiation: both frames would fit

        val state = CH9329.KeyboardState()
        state.press(CH9329.Key.A.usage)
        val down = state.frame
        state.releaseAll()
        val up = state.frame
        link.send(listOf(down, up))

        assertEquals("the key-up must be its own write", 2, session.writes.size)
        assertTrue(session.writes[0].contentEquals(down))
        assertTrue(session.writes[1].contentEquals(up))
        link.disconnect()
    }

    @Test
    fun everyWriteHoldsExactlyOneFrameByDefault() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.maximumWriteLength = 182

        link.send(listOf(CH9329.reset(), CH9329.reset(), CH9329.reset()))
        assertEquals(3, session.writes.size)
        for (write in session.writes) {
            assertTrue(write.contentEquals(CH9329.reset()))
        }
        link.disconnect()
    }

    @Test
    fun packingCanBeReenabledOnceABridgeProvesItParsesThem() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.maximumWriteLength = 182
        link.packsMultipleFramesPerWrite = true

        link.send(listOf(CH9329.reset(), CH9329.reset()))
        assertEquals("opt-in packing still works for a bridge that supports it", 1, session.writes.size)
        link.disconnect()
    }

    // MARK: Teardown

    @Test
    fun disconnectReleasesEverythingFirst() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        link.disconnect()

        val written = session.writtenBytes
        assertTrue(
            "RESET must reach the bridge before the link goes away",
            written.copyOfRange(written.size - 6, written.size).contentEquals(CH9329.reset()),
        )
        assertEquals(LinkState.Idle, link.state.value)

        // The radio is closed only after the RESET has had time to leave.
        assertEquals("closing immediately would discard the RESET", 0, session.disconnectCount)
        advanceTimeBy(200)
        assertEquals(1, session.disconnectCount)
    }

    @Test
    fun unexpectedDisconnectRetries() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.simulateDisconnect(reason = "Out of range")

        val state = link.state.value
        assertTrue("expected a retry, got $state", state is LinkState.Retrying)
        assertEquals("Out of range", (state as LinkState.Retrying).reason)

        advanceTimeBy(100)
        assertTrue("it must dial back on its own", session.connectRequests.size >= 2)
        link.disconnect()
    }

    @Test
    fun reconnectingDuringTheResetGracePeriodIsNotTornDown() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        link.disconnect()
        link.connect("AA:BB:CC:DD:EE:FF") // operator taps the bridge again straight away
        session.simulateConnected()
        session.simulateGetInfoReply()

        advanceTimeBy(400)
        assertEquals("the delayed teardown must not close the new link", 0, session.disconnectCount)
        assertTrue(link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun deliberateDisconnectDoesNotRetry() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        link.disconnect()
        val dials = session.connectRequests.size

        advanceTimeBy(400)
        assertEquals("a deliberate disconnect stays disconnected", dials, session.connectRequests.size)
        assertEquals(LinkState.Idle, link.state.value)
    }

    // MARK: Status

    @Test
    fun statusBitfieldIsDecoded() = runTest {
        val session = MockBleSession()
        val link = makeLink(session)
        connectAndProve(link, session)
        session.simulateStatus(0x45) // link up | caps | abs degraded

        val status = link.bridgeStatus.value!!
        assertTrue(status.targetLinkUp)
        assertTrue(status.capsLock)
        assertTrue(status.absPointerDegraded)
        assertFalse(status.numLock)
        assertFalse(status.lastWriteHadInvalidFrames)
        link.disconnect()
    }

    // MARK: Note (Addendum E)

    @Test
    fun noteIsWrittenAsUtf8ToTheNoteCharacteristicNeverAsAFrame() = runTest {
        val session = MockBleSession().apply { supportsNote = true }
        val link = makeLink(session)
        connectAndProve(link, session)

        link.note("thinking…")
        assertEquals(1, session.noteWrites.size)
        assertTrue(session.noteWrites[0].contentEquals("thinking…".encodeToByteArray()))
        assertEquals("a note must never reach the frames characteristic", 0, session.writes.size)
        assertEquals("a note is not input", 0, link.framesSent.value)
        link.disconnect()
    }

    @Test
    fun aBridgeWithoutTheNoteCharacteristicIsNormal() = runTest {
        val session = MockBleSession() // supportsNote = false
        val link = makeLink(session)
        connectAndProve(link, session)

        link.note("thinking…")
        assertEquals(0, session.noteWrites.size)
        assertEquals(0, session.writes.size)
        assertTrue("the link stays ready and silent", link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun inputGoesBeforeTheNoteAndTheNewestNoteWins() = runTest {
        val session = MockBleSession().apply { supportsNote = true }
        val link = makeLink(session)
        connectAndProve(link, session)
        session.canSendWithoutResponse = false

        link.note("step 1")
        val move = CH9329.mouseRelative(dx = 1, dy = 1)
        link.send(move)
        link.note("step 2")
        assertEquals(0, session.noteWrites.size)

        session.simulateReadyToSend()
        assertTrue("the frame goes first", session.writtenBytes.contentEquals(move))
        assertEquals("only the newest note is sent", 1, session.noteWrites.size)
        assertTrue(session.noteWrites[0].contentEquals("step 2".encodeToByteArray()))
        link.disconnect()
    }

    @Test
    fun unchangedNoteIsNotRewritten() = runTest {
        val session = MockBleSession().apply { supportsNote = true }
        val link = makeLink(session)
        connectAndProve(link, session)

        link.note("listening")
        link.note("listening")
        link.note("  listening  ")
        assertEquals(1, session.noteWrites.size)
        link.disconnect()
    }

    @Test
    fun noteIsRestoredAfterAReconnectAndClearedOnDisconnect() = runTest {
        val session = MockBleSession().apply { supportsNote = true }
        val link = makeLink(session)
        connectAndProve(link, session)
        link.note("step 3")
        assertEquals(1, session.noteWrites.size)

        session.simulateDisconnect("Out of range")
        advanceTimeBy(100)
        session.simulateConnected()
        session.simulateGetInfoReply()
        assertEquals("the panel is blank after a drop; the note comes back", 2, session.noteWrites.size)
        assertTrue(session.noteWrites[1].contentEquals("step 3".encodeToByteArray()))

        link.disconnect()
        assertEquals("a deliberate disconnect clears the panel", 3, session.noteWrites.size)
        assertEquals(0, session.noteWrites[2].size)
    }

    @Test
    fun noteBeforeReadyWaitsForTheProbe() = runTest {
        val session = MockBleSession().apply { supportsNote = true }
        val link = makeLink(session)
        link.connect("bridge")
        session.simulateConnected()
        link.note("hello")
        assertEquals("nothing but the probe before the link is proven", 0, session.noteWrites.size)

        session.simulateGetInfoReply()
        assertEquals(1, session.noteWrites.size)
        link.disconnect()
    }
}
