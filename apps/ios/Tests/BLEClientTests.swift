//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BLEClientTests.swift
//
//  The simulator has no Bluetooth, so the radio is mocked and the state machine is
//  tested for real. The GET_INFO reply used is the one the Pi actually sends over
//  TCP — Addendum C says BLE delivers it byte-identically, and these tests are
//  where that claim gets checked on our side.

import XCTest
@testable import Kontrolator

@MainActor
final class MockBLESession: BLESession {

    weak var delegate: (any BLESessionDelegate)?
    var availability: BLEAvailability = .ready
    var maximumWriteLength = 20
    var canSendWithoutResponse = true

    private(set) var writes: [Data] = []
    private(set) var isScanning = false
    private(set) var connectRequests: [UUID] = []
    private(set) var disconnectCount = 0

    func startScan() { isScanning = true }
    func stopScan() { isScanning = false }
    func connect(to id: UUID) { connectRequests.append(id) }
    func disconnect() { disconnectCount += 1 }
    /// When true, the radio reports itself busy after each write and never calls
    /// peripheralIsReady — the real-world case where a queued frame strands.
    var goesBusyAfterEachWrite = false

    func write(_ data: Data) {
        writes.append(data)
        if goesBusyAfterEachWrite { canSendWithoutResponse = false }
    }

    /// Everything written, concatenated — the byte stream the bridge would see.
    var writtenBytes: [UInt8] { writes.flatMap { [UInt8]($0) } }

    // Driving the client from the "radio" side.

    func simulateAvailability(_ availability: BLEAvailability) {
        self.availability = availability
        delegate?.session(self, availabilityChanged: availability)
    }

    func simulateDiscovery(_ bridge: DiscoveredBridge) {
        delegate?.session(self, didDiscover: bridge)
    }

    func simulateConnected() {
        delegate?.sessionDidConnect(self)
    }

    func simulateGetInfoReply(version: UInt8 = 0x30, targetConnected: Bool = true) {
        var frame: [UInt8] = [0x57, 0xAB, 0x00, 0x81, 0x08, version, targetConnected ? 1 : 0,
                              0, 0, 0, 0, 0, 0]
        frame.append(frame.reduce(UInt8(0)) { $0 &+ $1 })
        delegate?.session(self, didReceiveResponse: frame)
    }

    func simulateStatus(_ byte: UInt8) {
        delegate?.session(self, didReceiveStatus: byte)
    }

    func simulateDisconnect(reason: String? = nil) {
        delegate?.session(self, didDisconnectWith: reason)
    }

    func simulateFailure(_ reason: String) {
        delegate?.session(self, didFailWith: reason)
    }

    func simulateReadyToSend() {
        canSendWithoutResponse = true
        delegate?.sessionIsReadyToSend(self)
    }

    func reset() { writes.removeAll() }
}

@MainActor
final class BLEClientTests: XCTestCase {

    private var session: MockBLESession!
    private var client: BLEClient!
    private let bridgeID = UUID()

    override func setUp() async throws {
        try await super.setUp()
        try await MainActor.run {
            session = MockBLESession()
            var policy = RetryPolicy()
            policy.probeTimeout = 0.2
            policy.connectTimeout = 0.3
            policy.baseRetryDelay = 0.05
            policy.maxRetryDelay = 0.05
            client = BLEClient(session: session, policy: policy)
        }
    }

    private func connectAndProve() {
        client.connect(to: bridgeID)
        session.simulateConnected()
        session.simulateGetInfoReply()
        session.reset()
    }

    private func wait(timeout: TimeInterval = 2, for condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
    }

    // MARK: - Packing

    func testFramesArePackedWholeIntoWrites() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let down = state.frame          // 14 bytes
        state.releaseAll()
        let up = state.frame            // 14 bytes

        // 20-byte writes cannot hold two 14-byte frames.
        let packets = BLEClient.packets(for: [down, up], maxLength: 20)
        XCTAssertEqual(packets.count, 2)
        XCTAssertEqual([UInt8](packets[0]), down)
        XCTAssertEqual([UInt8](packets[1]), up)
    }

    func testSmallFramesShareAWrite() {
        let reset = CH9329.reset()      // 6 bytes
        let packets = BLEClient.packets(for: [reset, reset, reset], maxLength: 20)
        XCTAssertEqual(packets.count, 1, "three 6-byte frames fit in one 20-byte write")
        XCTAssertEqual([UInt8](packets[0]), reset + reset + reset)
    }

    func testNoWriteEverExceedsTheLimit() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let frames = Array(repeating: state.frame, count: 9) + Array(repeating: CH9329.reset(), count: 5)

        for maxLength in [20, 23, 64, 185, 512] {
            for packet in BLEClient.packets(for: frames, maxLength: maxLength) {
                XCTAssertLessThanOrEqual(packet.count, maxLength)
            }
        }
    }

    func testPackingLosesNothingAndSplitsNoFrame() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let frames = [state.frame, CH9329.reset(), CH9329.getInfo(), state.frame]
        let joined = BLEClient.packets(for: frames, maxLength: 20).flatMap { [UInt8]($0) }
        XCTAssertEqual(joined, frames.flatMap { $0 })

        // And every write starts on a frame boundary.
        for packet in BLEClient.packets(for: frames, maxLength: 20) {
            XCTAssertEqual(Array([UInt8](packet).prefix(2)), [0x57, 0xAB])
        }
    }

    // MARK: - Scanning

    func testScanningCollectsBridgesNearestFirst() {
        client.startScanning()
        XCTAssertTrue(session.isScanning)
        XCTAssertEqual(client.state, .scanning)

        session.simulateDiscovery(.init(id: UUID(), name: "kontrolator-3abc", rssi: -70))
        let near = UUID()
        session.simulateDiscovery(.init(id: near, name: "kontrolator-beef", rssi: -40))

        XCTAssertEqual(client.discovered.count, 2)
        XCTAssertEqual(client.discovered.first?.id, near, "the nearest bridge tops the list")
    }

    func testRediscoveryUpdatesSignalWithoutDuplicating() {
        client.startScanning()
        let id = UUID()
        session.simulateDiscovery(.init(id: id, name: "kontrolator-3abc", rssi: -80))
        session.simulateDiscovery(.init(id: id, name: "kontrolator-3abc", rssi: -45))

        XCTAssertEqual(client.discovered.count, 1)
        XCTAssertEqual(client.discovered.first?.rssi, -45, "a real move in signal is shown")
    }

    /// Advertisements arrive many times a second with duplicates allowed. If every
    /// one rewrites the row, the list churns and the button cannot be tapped —
    /// which is exactly how the first live ladder run failed.
    func testSignalNoiseDoesNotChurnTheList() {
        client.startScanning()
        let id = UUID()
        session.simulateDiscovery(.init(id: id, name: "kontrolator-16bf", rssi: -70))
        let settled = client.discovered.first?.rssi

        for noise in [-71, -69, -72, -70, -68, -71] {
            session.simulateDiscovery(.init(id: id, name: "kontrolator-16bf", rssi: noise))
        }
        XCTAssertEqual(client.discovered.first?.rssi, settled,
                       "jitter within a few dBm must not redraw the row")
    }

    func testOrderIsStableForBridgesAtSimilarDistance() {
        client.startScanning()
        let a = UUID(), b = UUID()
        session.simulateDiscovery(.init(id: a, name: "kontrolator-aaaa", rssi: -70))
        session.simulateDiscovery(.init(id: b, name: "kontrolator-bbbb", rssi: -68))
        let firstOrder = client.discovered.map(\.id)

        // Signals cross slightly — within the same bucket, so order must not flip.
        session.simulateDiscovery(.init(id: a, name: "kontrolator-aaaa", rssi: -68))
        session.simulateDiscovery(.init(id: b, name: "kontrolator-bbbb", rssi: -70))
        XCTAssertEqual(client.discovered.map(\.id), firstOrder,
                       "rows must not swap under the operator's thumb")
    }

    func testScanWaitsForTheRadioAndStartsWhenItComesUp() {
        session.availability = .poweredOff
        client.startScanning()
        XCTAssertFalse(session.isScanning, "cannot scan with the radio off")

        session.simulateAvailability(.ready)
        XCTAssertTrue(session.isScanning, "scanning starts as soon as Bluetooth comes back")
    }

    func testRadioOffSurfacesAnActionableProblem() {
        session.simulateAvailability(.poweredOff)
        XCTAssertEqual(client.state, .failed(reason: "Bluetooth is off. Turn it on in Control Centre."))
        XCTAssertEqual(client.availability, .poweredOff)
    }

    // MARK: - Probe

    func testProbeIsSentOnlyAfterSubscriptionsAreLive() {
        client.connect(to: bridgeID)
        XCTAssertEqual(session.writtenBytes, [], "nothing may be written before the session says connected")

        session.simulateConnected()
        XCTAssertEqual(session.writtenBytes, CH9329.getInfo(), "GET_INFO is the first thing on the wire")
        XCTAssertEqual(client.state, .probing)
    }

    func testGetInfoReplyOverBLEIsParsedLikeTheTCPOne() {
        client.connect(to: bridgeID)
        session.simulateConnected()
        session.simulateGetInfoReply(version: 0x30, targetConnected: true)

        XCTAssertEqual(client.state.info?.implementation, .piGadget)
        XCTAssertEqual(client.state.info?.targetConnected, true)
    }

    func testReplySplitAcrossNotificationsStillProvesTheLink() {
        client.connect(to: bridgeID)
        session.simulateConnected()

        // A notification is not a frame boundary; the parser has to reassemble.
        var frame: [UInt8] = [0x57, 0xAB, 0x00, 0x81, 0x08, 0x30, 0x01, 0, 0, 0, 0, 0, 0]
        frame.append(frame.reduce(UInt8(0)) { $0 &+ $1 })
        client.session(session, didReceiveResponse: Array(frame.prefix(5)))
        XCTAssertFalse(client.state.isReady)
        client.session(session, didReceiveResponse: Array(frame.dropFirst(5)))
        XCTAssertTrue(client.state.isReady)
    }

    func testSilentBridgeFailsTheProbe() {
        client.connect(to: bridgeID)
        session.simulateConnected()
        wait { if case .retrying = client.state { return true }; return false }

        guard case .retrying(let reason, _, _) = client.state else {
            return XCTFail("expected a retry, got \(client.state)")
        }
        XCTAssertTrue(reason.contains("GET_INFO"), reason)
    }

    /// Seen against the real Pi: it accepted the connection, never subscribed, and
    /// the far end dropped it 30 s later. This side had nothing timing that stretch,
    /// so the UI sat at "Connecting…" with no retry.
    func testAConnectionThatNeverFinishesDiscoveryTimesOutAndRetries() {
        client.connect(to: bridgeID)
        XCTAssertEqual(client.state, .connecting)
        // No simulateConnected() — discovery stalls.

        wait { if case .retrying = client.state { return true }; return false }
        guard case .retrying(let reason, _, _) = client.state else {
            return XCTFail("a stalled connection must not hang forever, got \(client.state)")
        }
        XCTAssertTrue(reason.contains("service discovery"), reason)
    }

    func testConnectTimeoutIsCancelledOnceSubscribed() {
        client.connect(to: bridgeID)
        session.simulateConnected()
        XCTAssertEqual(client.state, .probing)

        // Past the connect timeout: having subscribed, it must not fire.
        let deadline = Date().addingTimeInterval(0.5)
        while Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.02)) }
        if case .retrying(let reason, _, _) = client.state {
            XCTAssertFalse(reason.contains("service discovery"), "connect timeout fired after success")
        }
    }

    // MARK: - Sending

    func testFramesAreRefusedBeforeTheLinkIsProven() {
        client.connect(to: bridgeID)
        session.simulateConnected()
        session.reset()

        client.send(CH9329.mouseRelative(dx: 5, dy: 5))
        XCTAssertEqual(session.writes, [], "no input on an unproven link")
    }

    func testFramesGoOutOnceReady() {
        connectAndProve()
        let move = CH9329.mouseRelative(dx: 5, dy: 5)
        client.send(move)
        XCTAssertEqual(session.writtenBytes, move)
        XCTAssertEqual(client.framesSent, 1)
    }

    func testWritesQueueWhenTheRadioIsBusyAndDrainWhenItIsReady() {
        connectAndProve()
        session.canSendWithoutResponse = false

        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let down = state.frame
        state.releaseAll()
        let up = state.frame
        client.send([down, up])

        XCTAssertEqual(session.writes, [], "a busy radio must not be written to")

        session.simulateReadyToSend()
        XCTAssertEqual(session.writtenBytes, down + up,
                       "queued frames — including the key-up — must all arrive")
    }

    func testAKeyUpIsNeverDroppedByBackpressure() {
        connectAndProve()
        session.canSendWithoutResponse = false

        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        client.send(state.frame)
        state.releaseAll()
        client.send(state.frame)

        session.simulateReadyToSend()
        // The last 14 bytes are the all-zero keyboard report: the key came up.
        XCTAssertEqual(Array(session.writtenBytes.suffix(14)), state.frame)
    }

    /// The reported bug: typing a character made the target repeat it forever. The
    /// key-DOWN went out, the radio went busy, and the key-UP sat in the outbox with
    /// nothing to drain it — so the host saw a key held down and auto-repeated.
    func testKeyUpIsDeliveredEvenWhenTheRadioNeverSignalsReady() {
        connectAndProve()
        session.goesBusyAfterEachWrite = true

        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let down = state.frame
        state.releaseAll()
        let up = state.frame
        client.send([down, up])

        wait { self.session.writtenBytes.count >= down.count + up.count }
        XCTAssertEqual(Array(session.writtenBytes.suffix(up.count)), up,
                       "the key-up must arrive even if the radio never calls back")
    }

    func testTheOutboxAlwaysDrains() {
        connectAndProve()
        session.goesBusyAfterEachWrite = true

        for _ in 0..<5 { client.send(CH9329.mouseRelative(dx: 1, dy: 1)) }
        wait { self.session.writes.count >= 5 }
        XCTAssertGreaterThanOrEqual(session.writes.count, 5, "nothing may strand in the queue")
    }

    /// The reported bug, second cause: a key-down and its key-up fit in one write
    /// once the MTU is negotiated, and a bridge that reads only the first frame
    /// leaves the key held. Each frame gets its own write by default.
    func testKeyDownAndKeyUpNeverShareAWrite() {
        connectAndProve()
        session.maximumWriteLength = 182   // post-negotiation: both frames would fit

        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let down = state.frame
        state.releaseAll()
        let up = state.frame
        client.send([down, up])

        XCTAssertEqual(session.writes.count, 2, "the key-up must be its own write")
        XCTAssertEqual([UInt8](session.writes[0]), down)
        XCTAssertEqual([UInt8](session.writes[1]), up)
    }

    func testEveryWriteHoldsExactlyOneFrameByDefault() {
        connectAndProve()
        session.maximumWriteLength = 182

        client.send([CH9329.reset(), CH9329.reset(), CH9329.reset()])
        XCTAssertEqual(session.writes.count, 3)
        for write in session.writes {
            XCTAssertEqual([UInt8](write), CH9329.reset())
        }
    }

    /// Addendum D.1: the Flipper negotiates MTU 411 but declares the frames
    /// characteristic 255 bytes long, and the ATT layer rejects anything longer.
    /// The negotiated MTU is therefore not a safe bound on its own.
    func testWritesNeverExceedTheCharacteristicLengthEvenWithAHugeMTU() {
        connectAndProve()
        session.maximumWriteLength = 408      // what a Flipper's MTU would allow
        client.packsMultipleFramesPerWrite = true

        client.send(Array(repeating: CH9329.reset(), count: 60))   // 360 bytes of frames
        XCTAssertGreaterThan(session.writes.count, 1, "it must split rather than send one oversized write")
        for write in session.writes {
            XCTAssertLessThanOrEqual(write.count, BLEClient.maxCharacteristicWrite)
        }
        XCTAssertEqual(session.writtenBytes.count, 60 * CH9329.reset().count, "and lose nothing while splitting")
    }

    func testPackingCanBeReenabledOnceABridgeProvesItParsesThem() {
        connectAndProve()
        session.maximumWriteLength = 182
        client.packsMultipleFramesPerWrite = true

        client.send([CH9329.reset(), CH9329.reset()])
        XCTAssertEqual(session.writes.count, 1, "opt-in packing still works for a bridge that supports it")
    }

    // MARK: - Teardown

    func testDisconnectReleasesEverythingFirst() {
        connectAndProve()
        client.disconnect()

        XCTAssertEqual(Array(session.writtenBytes.suffix(CH9329.reset().count)), CH9329.reset(),
                       "RESET must reach the bridge before the link goes away")
        XCTAssertEqual(client.state, .idle)

        // The radio is closed only after the RESET has had time to leave.
        XCTAssertEqual(session.disconnectCount, 0, "closing immediately would discard the RESET")
        wait { self.session.disconnectCount == 1 }
        XCTAssertEqual(session.disconnectCount, 1)
    }

    func testBackgroundingReleasesEverything() {
        connectAndProve()
        client.applicationDidEnterBackground()
        XCTAssertEqual(Array(session.writtenBytes.suffix(CH9329.reset().count)), CH9329.reset())
        XCTAssertEqual(client.state, .idle)
    }

    func testUnexpectedDisconnectRetries() {
        connectAndProve()
        session.simulateDisconnect(reason: "Out of range")

        guard case .retrying(let reason, _, _) = client.state else {
            return XCTFail("expected a retry, got \(client.state)")
        }
        XCTAssertEqual(reason, "Out of range")

        wait { self.session.connectRequests.count >= 2 }
        XCTAssertGreaterThanOrEqual(session.connectRequests.count, 2, "it must dial back on its own")
    }

    func testReconnectingDuringTheResetGracePeriodIsNotTornDown() {
        connectAndProve()
        client.disconnect()
        client.connect(to: bridgeID)      // operator taps the bridge again straight away
        // Let the new link complete, or the connect timeout — not the grace-period
        // teardown — would be what closes the session and the test would lie.
        session.simulateConnected()
        session.simulateGetInfoReply()

        let deadline = Date().addingTimeInterval(0.4)
        while Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.05)) }
        XCTAssertEqual(session.disconnectCount, 0, "the delayed teardown must not close the new link")
    }

    func testDeliberateDisconnectDoesNotRetry() {
        connectAndProve()
        client.disconnect()
        let dials = session.connectRequests.count

        let deadline = Date().addingTimeInterval(0.4)
        while Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.05)) }
        XCTAssertEqual(session.connectRequests.count, dials, "a deliberate disconnect stays disconnected")
    }

    // MARK: - Status

    func testStatusBitfieldIsDecoded() {
        connectAndProve()
        session.simulateStatus(0x45) // link up | caps | abs degraded

        let status = client.bridgeStatus
        XCTAssertEqual(status?.targetLinkUp, true)
        XCTAssertEqual(status?.capsLock, true)
        XCTAssertEqual(status?.absPointerDegraded, true)
        XCTAssertEqual(status?.numLock, false)
        XCTAssertEqual(status?.lastWriteHadInvalidFrames, false)
    }
}
