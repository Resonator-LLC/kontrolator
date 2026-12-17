//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BridgeClientTests.swift
//
//  The GET_INFO reply used here is not invented: it is what kontrolator_gadgetd on
//  the Pi (192.0.2.1:8329) actually answered on 2026-09-04 —
//  57 AB 00 81 08 30 00 00 00 00 00 00 00 BB.

import Network
import XCTest
@testable import Kontrolator

// MARK: - Parser

final class CH9329ParserTests: XCTestCase {

    /// The live reply from the Pi gadget daemon.
    static let piGetInfoReply: [UInt8] =
        [0x57, 0xAB, 0x00, 0x81, 0x08, 0x30, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xBB]

    func testParsesTheLiveGetInfoReply() {
        var parser = CH9329Parser()
        let frames = parser.consume(Self.piGetInfoReply)
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(frames.first?.command, 0x81)
        XCTAssertEqual(frames.first?.data.count, 8)

        let info = try? XCTUnwrap(frames.first.flatMap(CH9329Parser.info(from:)))
        XCTAssertEqual(info?.implementation, .piGadget)
        XCTAssertEqual(info?.targetConnected, false)
        XCTAssertEqual(info?.hexReply, "57 AB 00 81 08 30 00 00 00 00 00 00 00 BB")
    }

    func testVersionByteDistinguishesImplementations() {
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x30), .piGadget)
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x38), .nanoKVMChip)
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x31), .flipper)
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x31).label, "Flipper")
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x99), .unknown(0x99))
        XCTAssertEqual(BridgeInfo.Implementation(versionByte: 0x30).label, "pi-gadget")
    }

    func testTargetConnectedFlagIsReadFromDataByteOne() {
        var reply = Self.piGetInfoReply
        reply[6] = 0x01
        reply[reply.count - 1] = reply.dropLast().reduce(UInt8(0)) { $0 &+ $1 }

        var parser = CH9329Parser()
        let info = parser.consume(reply).first.flatMap(CH9329Parser.info(from:))
        XCTAssertEqual(info?.targetConnected, true)
    }

    func testFrameSplitAcrossReadsIsReassembled() {
        var parser = CH9329Parser()
        XCTAssertTrue(parser.consume(Array(Self.piGetInfoReply.prefix(4))).isEmpty)
        XCTAssertTrue(parser.consume(Array(Self.piGetInfoReply[4..<9])).isEmpty)
        let frames = parser.consume(Array(Self.piGetInfoReply.suffix(from: 9)))
        XCTAssertEqual(frames.count, 1)
    }

    func testTwoFramesInOneReadBothCome() {
        var parser = CH9329Parser()
        let frames = parser.consume(Self.piGetInfoReply + Self.piGetInfoReply)
        XCTAssertEqual(frames.count, 2)
    }

    func testLeadingGarbageIsDiscardedUpToTheHeader() {
        var parser = CH9329Parser()
        let frames = parser.consume([0xDE, 0xAD, 0xBE, 0xEF] + Self.piGetInfoReply)
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(parser.discardedBytes, 4)
    }

    func testBadChecksumIsRejectedAndTheStreamResyncs() {
        var corrupt = Self.piGetInfoReply
        corrupt[corrupt.count - 1] = 0x00 // wrong sum

        var parser = CH9329Parser()
        let frames = parser.consume(corrupt + Self.piGetInfoReply)
        XCTAssertEqual(frames.count, 1, "the good frame after the corrupt one must still arrive")
        XCTAssertGreaterThan(parser.discardedBytes, 0)
    }

    func testNonInfoFrameYieldsNoBridgeInfo() {
        var parser = CH9329Parser()
        let frames = parser.consume(CH9329.reset())
        XCTAssertEqual(frames.count, 1)
        XCTAssertNil(frames.first.flatMap(CH9329Parser.info(from:)))
    }
}

// MARK: - Backoff

final class BridgeBackoffTests: XCTestCase {

    func testDelayDoublesAndCaps() {
        var policy = BridgeClient.Policy()
        policy.baseRetryDelay = 0.5
        policy.maxRetryDelay = 8
        let noJitter: (ClosedRange<Double>) -> Double = { _ in 1.0 }

        let delays = (1...8).map {
            BridgeClient.retryDelay(attempt: $0, policy: policy, jitter: noJitter)
        }
        XCTAssertEqual(delays, [0.5, 1, 2, 4, 8, 8, 8, 8])
    }

    func testJitterStaysWithinTwentyPercent() {
        let policy = BridgeClient.Policy()
        for attempt in 1...10 {
            let delay = BridgeClient.retryDelay(attempt: attempt, policy: policy)
            let base = min(policy.baseRetryDelay * pow(2, Double(attempt - 1)), policy.maxRetryDelay)
            XCTAssertGreaterThanOrEqual(delay, base * 0.8)
            XCTAssertLessThanOrEqual(delay, base * 1.2)
        }
    }
}

// MARK: - Against a fake gadgetd on loopback

/// Stands in for kontrolator_gadgetd: accepts one TCP connection, answers GET_INFO
/// with the Pi's real reply, and records every byte it receives.
final class FakeBridge: @unchecked Sendable {
    private let listener: NWListener
    private var connection: NWConnection?
    private let queue = DispatchQueue(label: "fake-bridge")
    private let lock = NSLock()
    private var _received: [UInt8] = []
    /// When false, the bridge stays silent — used to exercise the probe timeout.
    var answersGetInfo = true

    var received: [UInt8] {
        lock.lock(); defer { lock.unlock() }
        return _received
    }

    var port: UInt16 { listener.port?.rawValue ?? 0 }

    private let ready = DispatchSemaphore(value: 0)

    init() throws {
        let parameters = NWParameters.tcp
        parameters.allowLocalEndpointReuse = true
        listener = try NWListener(using: parameters, on: .any)
        listener.stateUpdateHandler = { [ready] state in
            // The assigned port is only meaningful once the listener is up; signalling
            // from here is what keeps the suite from silently skipping itself.
            if case .ready = state { ready.signal() }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            self.connection = connection
            connection.start(queue: self.queue)
            self.receive(on: connection)
        }
        listener.start(queue: queue)
    }

    func waitUntilReady(timeout: TimeInterval = 5) {
        _ = ready.wait(timeout: .now() + timeout)
    }

    private func receive(on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 512) { [weak self] data, _, isComplete, _ in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.lock.lock()
                self._received.append(contentsOf: [UInt8](data))
                let isGetInfo = [UInt8](data) == CH9329.getInfo()
                self.lock.unlock()

                if isGetInfo && self.answersGetInfo {
                    connection.send(
                        content: Data(CH9329ParserTests.piGetInfoReply),
                        completion: .idempotent
                    )
                }
            }
            guard !isComplete else { return }
            self.receive(on: connection)
        }
    }

    func close() {
        connection?.cancel()
        listener.cancel()
    }
}

@MainActor
final class BridgeClientTests: XCTestCase {

    private var bridge: FakeBridge!

    override func setUpWithError() throws {
        bridge = try FakeBridge()
        bridge.waitUntilReady()
        try XCTSkipIf(bridge.port == 0, "loopback listener did not come up")
    }

    override func tearDown() {
        bridge.close()
        bridge = nil
    }

    private func makeClient(probeTimeout: TimeInterval = 3) -> BridgeClient {
        var policy = BridgeClient.Policy()
        policy.probeTimeout = probeTimeout
        policy.baseRetryDelay = 0.05
        policy.maxRetryDelay = 0.1
        return BridgeClient(
            endpoint: .init(host: "127.0.0.1", port: bridge.port),
            policy: policy
        )
    }

    /// Pumps the main run loop until `condition` holds — the client's callbacks and
    /// its Tasks all land on the main actor.
    private func wait(timeout: TimeInterval = 5, for condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
    }

    func testDefaultPortIsTheConventionPort() {
        XCTAssertEqual(BridgeClient.Endpoint.defaultPort, 8329)
        XCTAssertEqual(BridgeClient.Endpoint(host: "192.0.2.1").port, 8329)
    }

    func testConnectProbesWithGetInfoAndBecomesReady() {
        let client = makeClient()
        client.connect()
        wait { client.state.isReady }

        XCTAssertEqual(Array(bridge.received.prefix(6)), CH9329.getInfo(), "GET_INFO must be the first thing on the wire")
        XCTAssertEqual(client.state.info?.implementation, .piGadget)
        XCTAssertEqual(client.state.info?.targetConnected, false)
        client.disconnect()
    }

    func testFramesAreNotSentBeforeTheProbeAnswers() {
        let client = makeClient()
        client.send(CH9329.reset())
        XCTAssertEqual(bridge.received, [], "nothing may go out on an unproven link")
        client.disconnect()
    }

    func testSendConcatenatesWithoutSplittingFrames() {
        let client = makeClient()
        client.connect()
        wait { client.state.isReady }

        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        let down = state.frame
        state.releaseAll()
        let up = state.frame

        client.send([down, up])
        wait { self.bridge.received.count >= CH9329.getInfo().count + down.count + up.count }

        XCTAssertEqual(Array(bridge.received.dropFirst(CH9329.getInfo().count)), down + up)
        XCTAssertEqual(client.framesSent, 2)
        client.disconnect()
    }

    func testDisconnectSendsResetSoNothingStaysHeld() {
        let client = makeClient()
        client.connect()
        wait { client.state.isReady }

        let before = bridge.received.count
        client.disconnect()
        wait { self.bridge.received.count > before }

        XCTAssertEqual(Array(bridge.received.suffix(CH9329.reset().count)), CH9329.reset())
        XCTAssertEqual(client.state, .idle)
    }

    func testBackgroundingReleasesAllAndDisconnects() {
        let client = makeClient()
        client.connect()
        wait { client.state.isReady }

        let before = bridge.received.count
        client.applicationDidEnterBackground()
        // State flips synchronously; the bytes still have to reach the wire.
        wait { self.bridge.received.count > before }

        XCTAssertEqual(client.state, .idle)
        XCTAssertEqual(Array(bridge.received.suffix(CH9329.reset().count)), CH9329.reset())
    }

    func testSilentBridgeFailsTheProbeAndSchedulesARetry() {
        bridge.answersGetInfo = false
        let client = makeClient(probeTimeout: 0.2)
        client.connect()

        wait { if case .retrying = client.state { return true }; return false }

        guard case .retrying(let reason, let attempt, _) = client.state else {
            return XCTFail("expected a retry, got \(client.state)")
        }
        XCTAssertTrue(reason.contains("GET_INFO"), reason)
        XCTAssertGreaterThanOrEqual(attempt, 1)
        client.disconnect()
    }

    func testRefusedConnectionGivesUpAfterMaxAttempts() {
        var policy = BridgeClient.Policy()
        policy.probeTimeout = 0.2
        policy.baseRetryDelay = 0.05
        policy.maxRetryDelay = 0.05
        policy.maxAttempts = 1

        // Port 1 on loopback: nothing listens, connection is refused promptly.
        let client = BridgeClient(endpoint: .init(host: "127.0.0.1", port: 1), policy: policy)
        client.connect()
        wait(timeout: 10) { if case .failed = client.state { return true }; return false }

        guard case .failed = client.state else {
            return XCTFail("expected failure, got \(client.state)")
        }
    }

    func testDisconnectStopsRetrying() {
        bridge.answersGetInfo = false
        let client = makeClient(probeTimeout: 0.1)
        client.connect()
        wait { if case .retrying = client.state { return true }; return false }

        client.disconnect()
        XCTAssertEqual(client.state, .idle)

        // Give the cancelled retry a chance to fire if it were still armed.
        let deadline = Date().addingTimeInterval(0.5)
        while Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
        XCTAssertEqual(client.state, .idle, "a cancelled retry must not resurrect the link")
    }
}
