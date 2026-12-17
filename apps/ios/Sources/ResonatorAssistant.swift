//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ResonatorAssistant.swift
//
//  The embedded resonator node: the phone is a peer with its own key, and pilotator
//  is reached as a peer rather than through an HTTPS endpoint with a per-device
//  token. That is the point — a token is an account by another name, and "no
//  accounts, identity is a key" is a product property, not an implementation
//  detail (ruled 2026-09-09).
//
//  SPIKE STATUS: this stands the node up and reports honestly whether it came up.
//  The pilotator round trip is not wired yet — `plan` throws rather than pretending.

#if canImport(Resonator)
import Foundation
import Observation
import OSLog
import Resonator

@MainActor
@Observable
public final class ResonatorAssistant: AssistantLink {

    private static let log = Logger(subsystem: "net.rahar.kontrolator", category: "assistant")

    public private(set) var state: AssistantState = .idle
    /// The node's endpoint id once it is up — shown in diagnostics, and the thing
    /// pilotator would authorise. Nil until the node serves.
    public private(set) var endpointID: String?

    private var node: Node?

    /// Where the node keeps its identity and database. Application Support rather
    /// than Caches: losing this directory means losing the phone's identity, which
    /// is the one thing that must survive a low-storage sweep.
    private let directory: URL

    public init(directory: URL? = nil) {
        self.directory = directory ?? FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("resonator-node", isDirectory: true)
    }

    public func start() async {
        guard node == nil else { return }
        state = .starting

        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            // offline: false — the whole purpose is to reach pilotator over the
            // phone's own network.
            let node = try Node(dir: directory.path, offline: false)
            let addresses = try node.serve()
            self.node = node
            endpointID = try? node.endpointId()

            Self.log.notice("node serving on \(addresses.count, privacy: .public) address(es)")
            state = .ready
        } catch {
            Self.log.error("node failed to start: \(error.localizedDescription, privacy: .public)")
            state = .failed(reason: error.localizedDescription)
        }
    }

    public func plan(for request: AssistantRequest) async throws -> Data {
        guard state.isReady else { throw AssistantError.notReady }
        // Deliberately unimplemented: the spike proves the node comes up inside the
        // app. Wiring the pilotator call means agreeing the request shape with
        // backend_dev, and a stub that returned a fake plan would be a lie that
        // looked like progress.
        throw AssistantError.unreachable("pilotator round trip not wired yet (spike)")
    }

    public func stop() {
        try? node?.close()
        node = nil
        endpointID = nil
        state = .idle
    }
}
#endif
