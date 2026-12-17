//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Backoff.swift
//
//  Shared reconnect policy. Both transports drop for the same reasons (the bridge
//  restarts, the operator walks out of range) and should recover the same way, so
//  the schedule lives in one place rather than being reimplemented per transport.

import Foundation

public struct RetryPolicy: Sendable {
    /// How long to wait for the GET_INFO reply before calling the link dead.
    public var probeTimeout: TimeInterval = 3
    /// How long a connection may take to become usable — for BLE that means
    /// connected AND service/characteristic discovery done AND notifications
    /// subscribed. Without this a stalled discovery hangs at "Connecting…" forever,
    /// because the probe timeout only starts once the session reports connected.
    public var connectTimeout: TimeInterval = 8
    public var baseRetryDelay: TimeInterval = 0.5
    public var maxRetryDelay: TimeInterval = 8
    /// Stop retrying after this many consecutive failures. nil = forever.
    public var maxAttempts: Int? = nil

    public init() {}

    /// Doubles from `base`, capped at `max`, ±20% jitter so a flapping bridge does
    /// not get every retry from every client at the same instant.
    public func delay(
        attempt: Int,
        jitter: (ClosedRange<Double>) -> Double = { Double.random(in: $0) }
    ) -> TimeInterval {
        let exponential = baseRetryDelay * pow(2, Double(max(0, attempt - 1)))
        return min(exponential, maxRetryDelay) * jitter(0.8...1.2)
    }
}
