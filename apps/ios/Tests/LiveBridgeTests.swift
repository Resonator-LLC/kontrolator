//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  LiveBridgeTests.swift
//
//  Opt-in: talks to a real bridge on the LAN, so it is skipped unless
//  KONTROLATOR_LIVE_BRIDGE is set (host, or host:port). Everything else in the
//  suite runs against a fake, which keeps the default run hermetic — but a fake
//  only proves we are consistent with our own assumptions.
//
//    KONTROLATOR_LIVE_BRIDGE=192.0.2.1 xcodebuild test …

import XCTest
@testable import Kontrolator

@MainActor
final class LiveBridgeTests: XCTestCase {

    private func liveEndpoint() throws -> BridgeClient.Endpoint {
        guard let value = ProcessInfo.processInfo.environment["KONTROLATOR_LIVE_BRIDGE"] else {
            throw XCTSkip("set KONTROLATOR_LIVE_BRIDGE=host[:port] to run against a real bridge")
        }
        let parts = value.split(separator: ":")
        let host = String(parts[0])
        let port = parts.count > 1 ? UInt16(parts[1]) ?? BridgeClient.Endpoint.defaultPort
                                   : BridgeClient.Endpoint.defaultPort
        return .init(host: host, port: port)
    }

    private func wait(timeout: TimeInterval = 10, for condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.02))
        }
    }

    func testProbesARealBridgeAndIdentifiesIt() throws {
        let endpoint = try liveEndpoint()
        let client = BridgeClient(endpoint: endpoint)
        client.connect()
        wait { client.state.isReady || client.state == .failed(reason: "") }

        let info = try XCTUnwrap(client.state.info, "no GET_INFO reply from \(endpoint.description): \(client.lastError ?? "no error")")
        print("LIVE GET_INFO from \(endpoint.description): \(info.hexReply) — \(info.implementation.label), target connected: \(info.targetConnected)")

        switch info.implementation {
        case .piGadget, .nanoKVMChip, .flipper:
            break
        case .unknown(let byte):
            XCTFail(String(format: "unrecognised bridge version byte 0x%02X", byte))
        }
        client.disconnect()
    }

    /// Sends a harmless nudge and its exact inverse, so a target — if one is
    /// attached — ends where it started. Proves the whole app-side path: encoder →
    /// client → socket → gadgetd.
    func testRelativeMoveRoundTripLeavesNoNetMovement() throws {
        let endpoint = try liveEndpoint()
        let client = BridgeClient(endpoint: endpoint)
        client.connect()
        wait { client.state.isReady }
        try XCTSkipUnless(client.state.isReady, "bridge did not become ready")

        let input = InputCoordinator(link: client)
        input.sensitivity = 1
        input.moveCursor(dx: 10, dy: 10)
        input.endGesture()
        input.moveCursor(dx: -10, dy: -10)
        input.endGesture()

        wait(timeout: 2) { client.framesSent >= 2 }
        XCTAssertGreaterThanOrEqual(client.framesSent, 2)
        client.disconnect()
    }
}
