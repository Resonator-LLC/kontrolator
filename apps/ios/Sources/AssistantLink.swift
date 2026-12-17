//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  AssistantLink.swift
//
//  The seam between "the app wants a plan" and "something produced one". It exists
//  for the same reason ControlLink does: the thing on the other side is slow,
//  remote and occasionally absent, and everything above it should be testable
//  without it.
//
//  One conformer talks to pilotator through an embedded resonator node, on the
//  phone's own key identity — no account, no per-device token.
//  The other is a stub, so the plan UI and the executors can be built and tested
//  with no node, no network and no model spend.

import Foundation

/// What the app sends: a frozen frame and what the operator asked for.
public struct AssistantRequest: Equatable, Sendable {
    /// Downscaled JPEG of the target's screen. Never written to disk.
    public let frame: Data
    /// What the operator typed or said.
    public let instruction: String
    /// Which executor will run the plan — the model's vocabulary depends on it
    /// (Human Tentacle schema: caps.executor ∈ hid | human).
    public let executor: Executor

    public enum Executor: String, Sendable {
        case hid
        case human
    }

    public init(frame: Data, instruction: String, executor: Executor) {
        self.frame = frame
        self.instruction = instruction
        self.executor = executor
    }
}

/// Where the assistant is in its lifecycle, for the UI to render honestly.
public enum AssistantState: Equatable, Sendable {
    case idle
    /// The node exists but has not proved it can reach pilotator.
    case starting
    case ready
    case asking
    case failed(reason: String)

    public var isReady: Bool {
        if case .ready = self { return true }
        return false
    }
}

@MainActor
public protocol AssistantLink: AnyObject {
    var state: AssistantState { get }

    /// Stand up whatever is needed to ask questions. Idempotent.
    func start() async
    /// One round trip. Throws rather than returning a half-answer.
    func plan(for request: AssistantRequest) async throws -> Data
    func stop()
}

/// Errors the UI has to be able to explain to someone holding a phone.
public enum AssistantError: LocalizedError, Equatable {
    case notReady
    case unreachable(String)
    case refused(String)

    public var errorDescription: String? {
        switch self {
        case .notReady:
            return "The assistant is not connected yet."
        case .unreachable(let detail):
            return "Could not reach the assistant: \(detail)"
        case .refused(let detail):
            return "The assistant refused the request: \(detail)"
        }
    }
}
