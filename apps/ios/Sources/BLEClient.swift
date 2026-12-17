//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BLEClient.swift
//
//  The product transport under Amendment 4: phone → BLE → Pi (BlueZ GATT) → wired
//  USB HID. Same ControlLink contract as BridgeClient, same guarantees:
//    · nothing is called ready until GET_INFO answers, and
//    · nothing is ever left held down on the target.
//
//  Two things BLE forces that TCP did not:
//    · Writes are write-without-response with no flow control of their own, so
//      they are queued and drained against canSendWithoutResponse. Firing blindly
//      silently drops frames, which for input means a key that never comes up.
//    · Payloads are capped at ATT_MTU−3, and a frame may never be split across a
//      write, so frames are packed whole into each write.

import Foundation
import Observation
import OSLog

@MainActor
@Observable
public final class BLEClient: ControlLink {

    public typealias Policy = RetryPolicy

    /// The BLE path fails in places no screenshot can explain — a tap that does not
    /// reach the client, a peripheral that cannot be retrieved. Log the transitions.
    private static let log = Logger(subsystem: "net.rahar.kontrolator", category: "ble")

    // MARK: - State

    public private(set) var state: LinkState = .idle
    public private(set) var availability: BLEAvailability = .unknown
    /// Bridges seen while scanning, nearest first.
    public private(set) var discovered: [DiscoveredBridge] = []
    public private(set) var framesSent = 0
    public private(set) var lastError: String?
    /// Latest status bitfield, when the bridge serves the status characteristic.
    public private(set) var status: UInt8?

    public var bridgeStatus: BridgeStatus? { status.map(BridgeStatus.init(raw:)) }

    public var policy: Policy

    private let session: any BLESession
    private var parser = CH9329Parser()
    private var outbox: [Data] = []
    private var drainTask: Task<Void, Never>?

    /// How long a frame may wait for the radio before it is written regardless.
    public var writeStallGrace: TimeInterval = 0.1
    private var connectedBridge: UUID?
    private var attempt = 0
    private var retryTask: Task<Void, Never>?
    private var probeTask: Task<Void, Never>?
    private var connectTask: Task<Void, Never>?
    private var isStopping = false
    /// Set once we ask to scan, so a radio that powers on later starts scanning.
    private var wantsScan = false
    /// Bumped on every teardown so a delayed disconnect cannot close a newer link.
    private var generation = 0

    public init(session: any BLESession, policy: Policy = Policy()) {
        self.session = session
        self.policy = policy
        self.availability = session.availability
        session.delegate = self
    }

    // MARK: - Packing

    /// Pack whole frames into writes of at most `maxLength` bytes. A frame is never
    /// split; one too large for a write goes alone rather than being silently
    /// truncated (it cannot happen with the v1 command set — the longest frame is
    /// 14 bytes and the smallest legal ATT payload is 20).
    public nonisolated static func packets(for frames: [[UInt8]], maxLength: Int) -> [Data] {
        guard maxLength > 0 else { return [] }
        var packets: [Data] = []
        var current = Data()

        for frame in frames where !frame.isEmpty {
            if frame.count > maxLength {
                if !current.isEmpty { packets.append(current); current = Data() }
                packets.append(Data(frame))
                continue
            }
            if current.count + frame.count > maxLength {
                packets.append(current)
                current = Data()
            }
            current.append(contentsOf: frame)
        }
        if !current.isEmpty { packets.append(current) }
        return packets
    }

    // MARK: - Scanning

    public func startScanning() {
        Self.log.notice("startScanning()")
        wantsScan = true
        discovered.removeAll()
        isStopping = false
        guard session.availability == .ready else { return }
        state = .scanning
        session.startScan()
    }

    public func stopScanning() {
        wantsScan = false
        session.stopScan()
        if case .scanning = state { state = .idle }
    }

    // MARK: - Lifecycle

    /// Reconnect to the bridge we last used, or start scanning if there is none.
    public func connect() {
        if let connectedBridge {
            connect(to: connectedBridge)
        } else {
            startScanning()
        }
    }

    public func connect(to bridge: UUID) {
        Self.log.notice("connect(to:) called for \(bridge.uuidString, privacy: .public)")
        generation += 1
        cancelPendingWork()
        isStopping = false
        wantsScan = false
        connectedBridge = bridge
        attempt = 0
        openConnection()
    }

    private func openConnection() {
        guard let connectedBridge else { return }
        guard session.availability == .ready else {
            state = .failed(reason: session.availability.problem ?? "Bluetooth is unavailable")
            return
        }
        parser = CH9329Parser()
        outbox.removeAll()
        framesSent = 0
        state = .connecting
        Self.log.notice("openConnection → session.connect \(connectedBridge.uuidString, privacy: .public)")
        session.connect(to: connectedBridge)

        // A peripheral can accept the connection and then never finish discovery —
        // observed against the real Pi: connected, no subscribes, dropped 30 s later
        // by the far end while this side sat in `connecting` with nothing to time it
        // out. Cover the whole connect→subscribed stretch, not just the probe.
        connectTask?.cancel()
        connectTask = Task { [policy] in
            try? await Task.sleep(for: .seconds(policy.connectTimeout))
            guard !Task.isCancelled else { return }
            guard case .connecting = self.state else { return }
            self.fail(reason: "The bridge accepted the connection but never finished service discovery")
        }
    }

    public func disconnect() {
        isStopping = true
        wantsScan = false
        cancelPendingWork()
        releaseAll()
        flushOutbox()
        state = .idle

        // Write-without-response has no completion, and tearing the link down the
        // instant after writing can discard the RESET still sitting in the radio's
        // queue — which would leave a key held on the target. Same failure the TCP
        // path had; here it can only be mitigated, not confirmed, so give it a grace
        // period. `generation` makes sure a quick reconnect is not killed by this.
        generation += 1
        let generationAtTeardown = generation
        Task {
            try? await Task.sleep(for: .milliseconds(150))
            guard self.generation == generationAtTeardown else { return }
            self.session.disconnect()
        }
    }

    public func applicationDidEnterBackground() {
        guard state.isReady else { return }
        releaseAll()
        disconnect()
    }

    // MARK: - Probe

    private func probe() {
        enqueue([CH9329.getInfo()])
        probeTask?.cancel()
        probeTask = Task { [policy] in
            try? await Task.sleep(for: .seconds(policy.probeTimeout))
            guard !Task.isCancelled else { return }
            guard case .probing = self.state else { return }
            self.fail(reason: "No GET_INFO reply — the bridge advertised the service but did not answer")
        }
    }

    // MARK: - Send

    public func send(_ frames: [[UInt8]]) {
        guard state.isReady else { return }
        enqueue(frames)
        framesSent += frames.count
    }

    public func releaseAll() {
        // Bypasses the ready gate deliberately: a link tearing down is exactly when
        // a stuck key needs clearing.
        enqueue([CH9329.reset()])
    }

    /// Whether several whole frames may share one write. The contract allows it
    /// (§Frames characteristic: "1..n complete frames"), and with a negotiated MTU
    /// a key-DOWN and its key-UP — 14 bytes each — comfortably fit in one write.
    /// But a bridge that parses only the first frame of a write silently swallows
    /// the rest, and the frame that comes second is the key-UP: the target then
    /// holds the key and auto-repeats it forever. Off until a bridge is PROVEN to
    /// parse n frames per write; one frame per write is always legal.
    public var packsMultipleFramesPerWrite = false

    /// A frames characteristic is a fixed-length attribute, and a write longer than
    /// its declared length is rejected at the ATT layer — regardless of how large an
    /// MTU was negotiated. The Flipper declares 255 bytes while negotiating an MTU of
    /// 411 (Addendum D.1), so the MTU alone is not a safe bound.
    public static let maxCharacteristicWrite = 255

    private var writeLimit: Int {
        min(session.maximumWriteLength, Self.maxCharacteristicWrite)
    }

    private func enqueue(_ frames: [[UInt8]]) {
        if packsMultipleFramesPerWrite {
            outbox.append(contentsOf: Self.packets(for: frames, maxLength: writeLimit))
        } else {
            outbox.append(contentsOf: frames.filter { !$0.isEmpty }.map { Data($0) })
        }
        flushOutbox()
    }

    /// Drain while the radio will take writes. Anything left waits for
    /// `sessionIsReadyToSend` — or, if that never comes, for the drain watchdog.
    private func flushOutbox() {
        while !outbox.isEmpty, session.canSendWithoutResponse {
            session.write(outbox.removeFirst())
        }
        startDrainIfNeeded()
    }

    /// Never let a frame sit in the outbox waiting for a callback that may not
    /// arrive. `peripheralIsReady(toSendWriteWithoutResponse:)` is not a guarantee,
    /// and the frame most often left at the back of the queue is a key-UP: the
    /// target then sees a key still held and auto-repeats it forever. After the
    /// grace period we write anyway — a write the radio might drop is strictly
    /// better than a key that never comes up.
    private func startDrainIfNeeded() {
        guard !outbox.isEmpty, drainTask == nil else { return }

        drainTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let grace = self?.writeStallGrace else { return }
                try? await Task.sleep(for: .seconds(grace))

                guard !Task.isCancelled, let self else { return }
                guard !self.outbox.isEmpty else { break }

                if self.session.canSendWithoutResponse {
                    while !self.outbox.isEmpty, self.session.canSendWithoutResponse {
                        self.session.write(self.outbox.removeFirst())
                    }
                } else {
                    self.session.write(self.outbox.removeFirst())
                }
            }
            self?.drainTask = nil
        }
    }

    // MARK: - Failure and retry

    private func fail(reason: String) {
        Self.log.error("fail: \(reason, privacy: .public)")
        guard !isStopping else { return }
        lastError = reason
        session.disconnect()
        drainTask?.cancel(); drainTask = nil
        outbox.removeAll()

        attempt += 1
        if let maxAttempts = policy.maxAttempts, attempt > maxAttempts {
            state = .failed(reason: reason)
            return
        }
        let delay = policy.delay(attempt: attempt)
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
        connectTask?.cancel(); connectTask = nil
        drainTask?.cancel(); drainTask = nil
    }
}

// MARK: - Session delegate

extension BLEClient: BLESessionDelegate {

    public func session(_ session: any BLESession, availabilityChanged availability: BLEAvailability) {
        self.availability = availability
        guard availability == .ready else {
            if let problem = availability.problem, !isStopping {
                lastError = problem
                state = .failed(reason: problem)
            }
            return
        }
        // The radio came up after we asked for something; honour the request now.
        if wantsScan {
            startScanning()
        } else if connectedBridge != nil, !state.isReady, !isStopping {
            openConnection()
        }
    }

    public func session(_ session: any BLESession, didDiscover bridge: DiscoveredBridge) {
        if let index = discovered.firstIndex(where: { $0.id == bridge.id }) {
            // Advertisements arrive many times a second. Rewriting RSSI on every one
            // rebuilds the row that often, which makes the list jitter and — worse —
            // makes it genuinely hard to tap, because the button the finger is
            // landing on keeps being torn down and replaced. Only meaningful signal
            // changes are worth a redraw.
            if abs(discovered[index].rssi - bridge.rssi) >= Self.significantRSSIChange {
                discovered[index].rssi = bridge.rssi
                sortDiscovered()
            }
        } else {
            discovered.append(bridge)
            sortDiscovered()
        }
    }

    /// dBm of change worth redrawing for. Below this it is noise, not movement.
    private static let significantRSSIChange = 6

    /// Nearest first, but bucketed: raw dBm reorders constantly at the same distance,
    /// and a list that reshuffles under the thumb is a list you cannot tap.
    private func sortDiscovered() {
        discovered.sort {
            let left = $0.rssi / Self.significantRSSIChange
            let right = $1.rssi / Self.significantRSSIChange
            if left != right { return left > right }
            return $0.name < $1.name
        }
    }

    public func sessionDidConnect(_ session: any BLESession) {
        Self.log.notice("session connected + subscribed → probing")
        connectTask?.cancel()
        connectTask = nil
        attempt = 0
        state = .probing
        probe()
    }

    public func session(_ session: any BLESession, didFailWith reason: String) {
        fail(reason: reason)
    }

    public func session(_ session: any BLESession, didDisconnectWith reason: String?) {
        guard !isStopping else { return }
        fail(reason: reason ?? "The bridge went away")
    }

    public func session(_ session: any BLESession, didReceiveResponse bytes: [UInt8]) {
        // Byte-identical to the TCP reply (Addendum C), so the same parser applies.
        for frame in parser.consume(bytes) {
            guard let info = CH9329Parser.info(from: frame) else { continue }
            probeTask?.cancel()
            probeTask = nil
            lastError = nil
            state = .ready(info)
        }
    }

    public func session(_ session: any BLESession, didReceiveStatus byte: UInt8) {
        status = byte
    }

    public func sessionIsReadyToSend(_ session: any BLESession) {
        flushOutbox()
    }
}
