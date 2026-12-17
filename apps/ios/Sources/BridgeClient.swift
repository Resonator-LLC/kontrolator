//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BridgeClient.swift
//
//  v1 transport: plain TCP to a bridge speaking CH9329 frames on :8329
//  (docs/ble-protocol.md Addendum A/A.1). No TLS, no auth — the bridge is on the
//  operator's own LAN and the protocol has none; do not let that assumption leak
//  further than this file.
//
//  Two rules this class exists to guarantee:
//    · every connection is proved with GET_INFO before the UI says "ready", and
//    · nothing is ever left held down on the target — RESET on every teardown.

import Foundation
import Network
import Observation

@MainActor
@Observable
public final class BridgeClient: ControlLink {

    // MARK: - Endpoint

    public struct Endpoint: Equatable, Sendable, Codable {
        public var host: String
        public var port: UInt16

        /// Addendum A.1: 8329 means "CH9329 frames spoken here", on any host.
        public static let defaultPort: UInt16 = 8329

        public init(host: String, port: UInt16 = Endpoint.defaultPort) {
            self.host = host
            self.port = port
        }

        public var description: String { "\(host):\(port)" }
    }

    // MARK: - Tuning

    /// The shared reconnect schedule; kept as a nested name so call sites read
    /// `BridgeClient.Policy` regardless of which transport they are configuring.
    public typealias Policy = RetryPolicy

    /// Backoff schedule, pure so it can be tested without a socket.
    public nonisolated static func retryDelay(
        attempt: Int,
        policy: Policy,
        jitter: (ClosedRange<Double>) -> Double = { Double.random(in: $0) }
    ) -> TimeInterval {
        policy.delay(attempt: attempt, jitter: jitter)
    }

    // MARK: - State

    public private(set) var state: LinkState = .idle
    public private(set) var endpoint: Endpoint
    public var policy: Policy

    /// Frames sent since the current connection came up — surfaced in the UI so the
    /// operator can tell "nothing is happening" from "nothing is arriving".
    public private(set) var framesSent = 0
    public private(set) var lastError: String?

    private var connection: NWConnection?
    private var parser = CH9329Parser()
    private var attempt = 0
    private var retryTask: Task<Void, Never>?
    private var probeTask: Task<Void, Never>?
    /// Set while a teardown is deliberate, so the state handler does not schedule a retry.
    private var isStopping = false

    public init(endpoint: Endpoint, policy: Policy = Policy()) {
        self.endpoint = endpoint
        self.policy = policy
    }

    // MARK: - Lifecycle

    public func connect() {
        connect(to: endpoint)
    }

    public func connect(to endpoint: Endpoint) {
        self.endpoint = endpoint
        cancelPendingWork()
        teardownConnection(sendingReset: false)
        isStopping = false
        attempt = 0
        openConnection()
    }

    public func disconnect() {
        isStopping = true
        cancelPendingWork()
        teardownConnection(sendingReset: true)
        state = .idle
    }

    /// The app going to the background must not leave a key or button held on the
    /// target — the operator cannot see the phone to fix it.
    public func applicationDidEnterBackground() {
        guard state.isReady else { return }
        releaseAll()
        disconnect()
    }

    private func openConnection() {
        guard let port = NWEndpoint.Port(rawValue: endpoint.port) else {
            state = .failed(reason: "Invalid port \(endpoint.port)")
            return
        }
        let host = NWEndpoint.Host(endpoint.host)

        let parameters = NWParameters.tcp
        parameters.serviceClass = .responsiveData
        // Input latency is the whole product; Nagle would batch our tiny frames.
        if let tcp = parameters.defaultProtocolStack.internetProtocol as? NWProtocolTCP.Options {
            tcp.noDelay = true
            tcp.connectionTimeout = 5
        }

        parser = CH9329Parser()
        framesSent = 0
        state = .connecting

        let connection = NWConnection(host: host, port: port, using: parameters)
        self.connection = connection

        connection.stateUpdateHandler = { [weak self] newState in
            MainActor.assumeIsolated {
                self?.handle(connectionState: newState, for: connection)
            }
        }
        connection.start(queue: .main)
    }

    private func handle(connectionState: NWConnection.State, for connection: NWConnection) {
        // Ignore callbacks from a connection we have already replaced.
        guard connection === self.connection else { return }

        switch connectionState {
        case .ready:
            attempt = 0
            state = .probing
            receiveLoop(on: connection)
            probe()
        case .waiting(let error):
            // Network.framework parks refused/unroutable connections in .waiting and
            // retries them on its own schedule — which would strand us in `connecting`
            // forever, never counting an attempt and never honouring maxAttempts. We
            // run our own backoff, so treat waiting as a failure and drive the retry.
            fail(reason: error.localizedDescription)
        case .failed(let error):
            fail(reason: error.localizedDescription)
        case .cancelled:
            break
        case .setup, .preparing:
            break
        @unknown default:
            break
        }
    }

    // MARK: - Probe

    private func probe() {
        guard let connection else { return }
        write(CH9329.getInfo(), on: connection)

        probeTask?.cancel()
        probeTask = Task { [policy] in
            try? await Task.sleep(for: .seconds(policy.probeTimeout))
            guard !Task.isCancelled else { return }
            guard case .probing = self.state else { return }
            self.fail(reason: "No GET_INFO reply from \(self.endpoint.description) — is the bridge daemon running?")
        }
    }

    private func handle(frame: CH9329Parser.Frame) {
        guard let info = CH9329Parser.info(from: frame) else { return }
        probeTask?.cancel()
        probeTask = nil
        lastError = nil
        state = .ready(info)
    }

    // MARK: - Receive

    private func receiveLoop(on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 512) { [weak self] data, _, isComplete, error in
            MainActor.assumeIsolated {
                guard let self, connection === self.connection else { return }

                if let data, !data.isEmpty {
                    for frame in self.parser.consume([UInt8](data)) {
                        self.handle(frame: frame)
                    }
                }
                if let error {
                    self.fail(reason: error.localizedDescription)
                    return
                }
                if isComplete {
                    self.fail(reason: "Bridge closed the connection")
                    return
                }
                self.receiveLoop(on: connection)
            }
        }
    }

    // MARK: - Send

    public func send(_ frames: [[UInt8]]) {
        guard let connection, state.isReady else { return }
        // Concatenating is allowed and cheaper than a send per frame; the contract
        // only forbids splitting a frame across a write.
        let payload = frames.flatMap { $0 }
        guard !payload.isEmpty else { return }
        write(payload, on: connection)
        framesSent += frames.count
    }

    public func releaseAll() {
        guard let connection else { return }
        // Deliberately bypasses `send`'s isReady gate: a link that is tearing down
        // is exactly when a stuck key needs clearing.
        write(CH9329.reset(), on: connection)
    }

    private func write(_ bytes: [UInt8], on connection: NWConnection) {
        connection.send(content: Data(bytes), completion: .contentProcessed { [weak self] error in
            guard let error else { return }
            MainActor.assumeIsolated {
                self?.fail(reason: error.localizedDescription)
            }
        })
    }

    // MARK: - Failure and retry

    private func fail(reason: String) {
        guard !isStopping else { return }
        lastError = reason
        teardownConnection(sendingReset: false)

        attempt += 1
        if let maxAttempts = policy.maxAttempts, attempt > maxAttempts {
            state = .failed(reason: reason)
            return
        }

        let delay = Self.retryDelay(attempt: attempt, policy: policy)
        state = .retrying(reason: reason, attempt: attempt, retryAt: Date().addingTimeInterval(delay))

        retryTask?.cancel()
        retryTask = Task {
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, !self.isStopping else { return }
            self.openConnection()
        }
    }

    private func cancelPendingWork() {
        retryTask?.cancel(); retryTask = nil
        probeTask?.cancel(); probeTask = nil
    }

    private func teardownConnection(sendingReset: Bool) {
        guard let connection else { return }
        connection.stateUpdateHandler = nil
        self.connection = nil

        guard sendingReset else {
            connection.cancel()
            return
        }

        // cancel() discards sends that are still in flight, so the RESET has to be
        // acknowledged before the socket goes away — otherwise backgrounding the app
        // mid-keypress leaves that key held down on the target with no way to clear it.
        connection.send(content: Data(CH9329.reset()), completion: .contentProcessed { _ in
            connection.cancel()
        })
        // Belt and braces: never let a wedged send keep the socket alive.
        Task {
            try? await Task.sleep(for: .seconds(1))
            connection.cancel()
        }
    }
}
