//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidLinkTest.kt
//
//  The phone-as-HID state machine against a mocked profile. The invariants are
//  the shared ones (ready is earned, never assumed; teardown releases everything)
//  plus the mode's own: registration is never leaked, and every frame the
//  coordinator can emit maps to exactly the report the Pi would have produced.

package am.resonator.kontrolator.core

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MockHidSession : HidSessionApi {
    override var listener: HidSessionListener? = null
    override var availability = HidAvailability.READY
    override var bondedHosts: List<HidHost> = emptyList()

    data class SentReport(val reportId: Int, val report: ByteArray)

    val reports = mutableListOf<SentReport>()
    var registerCalls = 0
        private set
    var unregisterCalls = 0
        private set
    val connectRequests = mutableListOf<String>()
    var disconnectCount = 0
        private set
    var discoverableRequests = 0
        private set

    override fun register() {
        registerCalls += 1
    }

    override fun unregister() {
        unregisterCalls += 1
    }

    override fun connect(hostId: String) {
        connectRequests.add(hostId)
    }

    override fun disconnect() {
        disconnectCount += 1
    }

    override fun requestDiscoverable() {
        discoverableRequests += 1
    }

    override fun sendReport(reportId: Int, report: ByteArray): Boolean {
        reports.add(SentReport(reportId, report))
        return true
    }

    // Driving the link from the "stack" side.

    fun simulateRegistered() {
        listener?.appStatusChanged(true)
    }

    fun simulateHostConnected(id: String = "AA:BB:CC:DD:EE:FF", name: String = "laptop") {
        listener?.hostConnected(HidHost(id, name, bonded = true))
    }

    fun simulateHostDisconnected(reason: String? = null) {
        listener?.hostDisconnected(reason)
    }

    fun simulateLeds(leds: Int) {
        listener?.ledsChanged(leds)
    }

    fun reset() = reports.clear()
}

class HidLinkTest {

    private val fastPolicy = RetryPolicy(
        probeTimeoutMillis = 200,
        connectTimeoutMillis = 300,
        baseRetryDelayMillis = 50,
        maxRetryDelayMillis = 50,
    )

    private fun TestScope.makeLink(session: MockHidSession) = HidLink(session, this, fastPolicy)

    private fun connectAndServe(link: HidLink, session: MockHidSession, host: String = "AA:BB:CC:DD:EE:FF") {
        link.connect(host)
        session.simulateRegistered()
        session.simulateHostConnected(host)
        session.reset()
    }

    // MARK: The ladder to ready

    @Test
    fun silentDialTimesOutIntoTheRetryLadder() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)

        link.connect("host")
        session.simulateRegistered()
        assertEquals(listOf("host"), session.connectRequests)
        assertEquals(LinkState.Connecting, link.state.value)

        // The stack never answers the dial (host off or out of range).
        advanceTimeBy(fastPolicy.connectTimeoutMillis + 1)
        val state = link.state.value
        assertTrue("a silent dial must not stay on Connecting: $state", state is LinkState.Retrying)
        assertEquals("The host did not answer", (state as LinkState.Retrying).reason)

        // ...and the ladder dials again after its delay.
        advanceTimeBy(fastPolicy.maxRetryDelayMillis * 2)
        assertEquals(listOf("host", "host"), session.connectRequests)

        // A host that then answers wins, and no stale timeout knocks it down.
        session.simulateHostConnected("host")
        advanceTimeBy(fastPolicy.connectTimeoutMillis * 2)
        assertTrue(link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun failedDialReportedByTheStackRetries() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)

        link.connect("host")
        session.simulateRegistered()
        session.simulateHostDisconnected("Could not reach the host")
        val state = link.state.value
        assertTrue("$state", state is LinkState.Retrying)
        assertEquals("Could not reach the host", (state as LinkState.Retrying).reason)
        advanceTimeBy(fastPolicy.maxRetryDelayMillis * 2)
        assertEquals(listOf("host", "host"), session.connectRequests)
        link.disconnect()
    }

    @Test
    fun readyOnlyAfterRegistrationAndHostConnection() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)

        link.connect("host")
        assertEquals(LinkState.Connecting, link.state.value)
        assertEquals(1, session.registerCalls)
        assertTrue("must not dial before the app is registered", session.connectRequests.isEmpty())

        session.simulateRegistered()
        assertEquals(listOf("host"), session.connectRequests)
        assertFalse("registered is not connected", link.state.value.isReady)

        session.simulateHostConnected("host")
        assertTrue(link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun theSynthesizedInfoSaysPhoneHid() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        val info = link.state.value.info!!
        assertEquals(BridgeInfo.Implementation.PhoneHid, info.implementation)
        assertTrue(info.targetConnected)
        link.disconnect()
    }

    @Test
    fun pairingModeWaitsForTheHostInsteadOfDialling() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        link.connect(null)
        session.simulateRegistered()

        assertEquals("no host to dial — waiting to be paired with", LinkState.Scanning, link.state.value)
        assertTrue(session.connectRequests.isEmpty())

        // The target's Bluetooth settings connect to us.
        session.simulateHostConnected("new-host")
        assertTrue(link.state.value.isReady)
        assertEquals("the host that came to us is now the target", "new-host", link.targetHost)
        link.disconnect()
    }

    @Test
    fun aStackThatNeverAnswersRegistrationFailsHonestly() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        link.connect("host")
        advanceTimeBy(400)

        val state = link.state.value
        assertTrue("expected Failed, got $state", state is LinkState.Failed)
        assertTrue((state as LinkState.Failed).reason.contains("HID device mode"))
    }

    @Test
    fun aRevokedRegistrationFails() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.appStatusChanged(false) // Bluetooth restarted / another HID app took over
        assertTrue(link.state.value is LinkState.Failed)
    }

    @Test
    fun radioProblemsSurfaceActionably() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        link.availabilityChanged(HidAvailability.POWERED_OFF)
        assertEquals(LinkState.Failed(HidAvailability.POWERED_OFF.problem!!), link.state.value)
    }

    // MARK: Frames → reports

    @Test
    fun framesAreRefusedBeforeAHostIsConnected() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        link.connect("host")
        session.simulateRegistered()

        link.send(CH9329.mouseRelative(dx = 5, dy = 5))
        assertTrue("no input before a host is connected", session.reports.isEmpty())
        link.disconnect()
    }

    @Test
    fun keyboardFramesBecomeKeyboardReports() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        val state = CH9329.KeyboardState()
        state.pressModifiers(CH9329.Modifiers.LEFT_GUI)
        state.press(CH9329.Key.C.usage)
        link.send(state.frame)

        assertEquals(1, session.reports.size)
        assertEquals(HidReportDecoder.KEYBOARD_REPORT_ID, session.reports[0].reportId)
        assertTrue(session.reports[0].report.contentEquals(state.report))
        link.disconnect()
    }

    @Test
    fun mouseFramesBecomeMouseReports() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.mouseRelative(buttons = CH9329.MouseButtons.LEFT, dx = 10, dy = -10))
        assertEquals(1, session.reports.size)
        assertEquals(HidReportDecoder.MOUSE_REPORT_ID, session.reports[0].reportId)
        assertEquals("01 0A F6 00", hex(session.reports[0].report))
        link.disconnect()
    }

    @Test
    fun aTypedCharacterArrivesAsPressThenRelease() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.typeFrames('a')!!)
        assertEquals(2, session.reports.size)
        assertEquals(CH9329.Key.A.usage, session.reports[0].report[2].toInt())
        assertEquals("the key must come back up", 0, session.reports[1].report[2].toInt())
        assertEquals(2, link.framesSent.value)
        link.disconnect()
    }

    @Test
    fun resetFramesZeroBothReports() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.reset())
        assertEquals(2, session.reports.size)
        assertTrue(session.reports.any {
            it.reportId == HidReportDecoder.KEYBOARD_REPORT_ID && it.report.contentEquals(ByteArray(8))
        })
        assertTrue(session.reports.any {
            it.reportId == HidReportDecoder.MOUSE_REPORT_ID && it.report.contentEquals(ByteArray(4))
        })
        link.disconnect()
    }

    @Test
    fun getInfoNeverReachesTheHost() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.getInfo())
        assertTrue("GET_INFO is answered locally, not forwarded", session.reports.isEmpty())
        link.disconnect()
    }

    @Test
    fun mouseAbsBecomesReport3() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.mouseAbsolute(x = 100, y = 200))
        assertEquals(1, session.reports.size)
        assertEquals(HidReportDecoder.ABSOLUTE_REPORT_ID, session.reports[0].reportId)
        assertEquals(6, session.reports[0].report.size)
        assertEquals(0, link.droppedFrames)
        link.disconnect()
    }

    @Test
    fun aResetAfterPointingLiftsButtonsWhereThePointerIs() = runTest {
        // Absolute 0,0 is the top-left corner: a zero report would fling the
        // pointer there. The release keeps x/y and clears only buttons and wheel.
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.send(CH9329.mouseAbsolute(buttons = 1, x = 1000, y = 2000))
        session.reports.clear()
        link.send(CH9329.reset())
        val abs = session.reports.single { it.reportId == HidReportDecoder.ABSOLUTE_REPORT_ID }.report
        assertEquals(0, abs[0].toInt())
        assertEquals(8000, (abs[1].toInt() and 0xFF) or ((abs[2].toInt() and 0xFF) shl 8))
        assertEquals(16000, (abs[3].toInt() and 0xFF) or ((abs[4].toInt() and 0xFF) shl 8))
        link.disconnect()
    }

    @Test
    fun keepaliveResendsAreByteIdentical() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        // The coordinator's keepalive re-sends the same absolute state report; the
        // link must map each to the same report bytes (idempotent on the host).
        val state = CH9329.KeyboardState()
        state.pressModifiers(CH9329.Modifiers.LEFT_CONTROL)
        link.send(state.frame)
        link.send(state.frame)
        assertEquals(2, session.reports.size)
        assertTrue(session.reports[0].report.contentEquals(session.reports[1].report))
        link.disconnect()
    }

    // MARK: Teardown and recovery

    @Test
    fun disconnectReleasesEverythingAndUnregisters() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        link.disconnect()
        // Zero reports on both IDs — the same discipline as RESET-before-close.
        assertTrue(session.reports.any {
            it.reportId == HidReportDecoder.KEYBOARD_REPORT_ID && it.report.contentEquals(ByteArray(8))
        })
        assertTrue(session.reports.any {
            it.reportId == HidReportDecoder.MOUSE_REPORT_ID && it.report.contentEquals(ByteArray(4))
        })
        assertEquals(LinkState.Idle, link.state.value)
        assertEquals(1, session.disconnectCount)
        assertEquals("a leaked registration blocks every later one", 1, session.unregisterCalls)
    }

    @Test
    fun aLostHostRetries() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        session.simulateHostDisconnected("Host powered down")
        val state = link.state.value
        assertTrue("expected a retry, got $state", state is LinkState.Retrying)
        assertEquals("Host powered down", (state as LinkState.Retrying).reason)

        advanceTimeBy(100)
        assertTrue("it must dial back on its own", session.connectRequests.size >= 2)
        link.disconnect()
    }

    @Test
    fun aHostThatReconnectsOnItsOwnWins() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        session.simulateHostDisconnected(null)
        // Before our retry fires, the host dials us (it re-established the link).
        session.simulateHostConnected()
        assertTrue(link.state.value.isReady)

        advanceTimeBy(200)
        assertTrue("a live link must not be redialled", link.state.value.isReady)
        link.disconnect()
    }

    @Test
    fun inPairingModeALostHostGoesBackToWaiting() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        link.connect(null)
        session.simulateRegistered()
        session.simulateHostConnected("new-host")
        assertTrue(link.state.value.isReady)

        // The operator un-paired from the target; targetHost stays, so this is a
        // retry — but if they never had a host, waiting is all there is.
        link.disconnect()
        link.connect(null)
        session.simulateRegistered()
        session.simulateHostDisconnected(null)
        assertEquals(LinkState.Scanning, link.state.value)
        link.disconnect()
    }

    @Test
    fun deliberateDisconnectDoesNotRetry() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)
        link.disconnect()
        val dials = session.connectRequests.size

        advanceTimeBy(400)
        assertEquals(dials, session.connectRequests.size)
        assertEquals(LinkState.Idle, link.state.value)
    }

    @Test
    fun reconnectingReusesTheExistingRegistration() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)
        session.simulateHostDisconnected(null)
        advanceTimeBy(100)

        assertEquals("still registered — no second registerApp", 1, session.registerCalls)
        link.disconnect()
    }

    // MARK: Status

    @Test
    fun hostLedsBecomeTheStatusBitfield() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)

        session.simulateLeds(0x02) // caps
        val status = link.bridgeStatus.value!!
        assertTrue(status.targetLinkUp)
        assertTrue(status.capsLock)
        assertFalse(status.numLock)
        assertFalse(status.scrollLock)
        link.disconnect()
    }

    @Test
    fun connectedHostSetsTargetLinkUpEvenBeforeAnyLeds() = runTest {
        val session = MockHidSession()
        val link = makeLink(session)
        connectAndServe(link, session)
        assertEquals(true, link.bridgeStatus.value?.targetLinkUp)
        link.disconnect()
    }
}

class HidLinkFlapTest {

    // The dial timeout is longer than the 2 s these tests advance between flaps:
    // the mock "answers" each redial with the next simulateHostConnected, and a
    // timeout firing first would count as an extra attempt.
    private val policy = RetryPolicy(
        connectTimeoutMillis = 5_000,
        baseRetryDelayMillis = 100,
        maxRetryDelayMillis = 1_600,
    )

    /**
     * Seen against a Pi whose BlueZ had no HID record for the phone: accept,
     * drop 50 ms later, forever. The redial must back off, not hammer.
     */
    @Test
    fun aHostThatDropsRightAfterConnectingKeepsTheBackoffClimbing() = runTest {
        val session = MockHidSession()
        val link = HidLink(session, this, policy)
        link.connect("host")
        session.simulateRegistered()

        val delays = mutableListOf<Long>()
        repeat(5) {
            session.simulateHostConnected("host")
            session.simulateHostDisconnected(null) // 0 ms later — a flap
            val retry = link.state.value as LinkState.Retrying
            assertEquals(it + 1, retry.attempt)
            delays.add(retry.retryAtMillis - System.currentTimeMillis())
            advanceTimeBy(2_000)
        }
        assertTrue("delays must grow: $delays", delays.last() > delays.first())
        assertTrue(link.lastError.value!!.contains("right after connecting"))
        link.disconnect()
    }

    @Test
    fun aSessionThatLastedResetsTheLadder() = runTest {
        val session = MockHidSession()
        val link = HidLink(session, this, policy).apply { flapWindowMillis = 0 }
        link.connect("host")
        session.simulateRegistered()
        session.simulateHostConnected("host")
        session.simulateHostDisconnected(null)
        session.simulateHostDisconnected(null) // still not connected: keeps counting
        advanceTimeBy(500)
        session.simulateHostConnected("host")
        session.simulateHostDisconnected(null)
        assertEquals("a real session resets the attempt count", 1, (link.state.value as LinkState.Retrying).attempt)
        link.disconnect()
    }
}
