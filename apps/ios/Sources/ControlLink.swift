//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ControlLink.swift
//
//  The seam the input path talks through. v1 has exactly one conformer
//  (BridgeClient: phone → TCP :8329 → pi-gadget → wired USB HID). The Rust
//  server/console mode from stage0 will add a second one; per Amendment 3 it is
//  architected for, not built. Nothing above this protocol may know about sockets.

import Foundation

/// Where a link is in its lifecycle. Drives the Connect screen's status line.
public enum LinkState: Equatable, Sendable {
    case idle
    /// Looking for bridges to connect to (BLE only — TCP is dialled by address).
    case scanning
    case connecting
    /// TCP is up; GET_INFO sent, reply not yet in.
    case probing
    /// Probe answered — the bridge identified itself.
    case ready(BridgeInfo)
    /// Disconnected, will retry at `retryAt`. `reason` is user-facing.
    case retrying(reason: String, attempt: Int, retryAt: Date)
    /// Given up, or a failure retrying cannot fix.
    case failed(reason: String)

    public var info: BridgeInfo? {
        if case .ready(let info) = self { return info }
        return nil
    }

    public var isReady: Bool { info != nil }
}

/// What the GET_INFO reply told us (docs/ble-protocol.md Addendum A.1).
public struct BridgeInfo: Equatable, Sendable {

    /// The version byte distinguishes the things that can be on the far end.
    public enum Implementation: Equatable, Sendable {
        case piGadget      // 0x30 — kontrolator_gadgetd
        case nanoKVMChip   // 0x38 — the real CH9329 behind socat
        case flipper       // 0x31 — kontrolator FAP on a Flipper Zero
        case unknown(UInt8)

        public init(versionByte: UInt8) {
            switch versionByte {
            case 0x30: self = .piGadget
            case 0x38: self = .nanoKVMChip
            case 0x31: self = .flipper
            default: self = .unknown(versionByte)
            }
        }

        public var label: String {
            switch self {
            case .piGadget: return "pi-gadget"
            case .nanoKVMChip: return "NanoKVM"
            case .flipper: return "Flipper"
            case .unknown(let byte): return String(format: "unknown (0x%02X)", byte)
            }
        }
    }

    public let implementation: Implementation
    /// True when the gadget is configured by a USB host — i.e. the OTG cable is in
    /// a target that has enumerated it. False means frames go nowhere.
    public let targetConnected: Bool
    /// Raw reply, kept so the Connect screen can show the bytes and reports can quote them.
    public let raw: [UInt8]

    public var hexReply: String {
        raw.map { String(format: "%02X", $0) }.joined(separator: " ")
    }
}

/// The bridge's live status bitfield (docs/ble-protocol.md §Status characteristic).
/// Only transports with a status channel report it; TCP has none in v1.
public struct BridgeStatus: Equatable, Sendable {
    public let raw: UInt8

    public init(raw: UInt8) { self.raw = raw }

    public var targetLinkUp: Bool { raw & 0x01 != 0 }
    public var numLock: Bool { raw & 0x02 != 0 }
    public var capsLock: Bool { raw & 0x04 != 0 }
    public var scrollLock: Bool { raw & 0x08 != 0 }
    public var absPointerDegraded: Bool { raw & 0x40 != 0 }
    public var lastWriteHadInvalidFrames: Bool { raw & 0x80 != 0 }
}

/// Anything that can carry CH9329 frames to a target.
@MainActor
public protocol ControlLink: AnyObject {
    var state: LinkState { get }

    /// Live status from the bridge, where the transport has a channel for it.
    var bridgeStatus: BridgeStatus? { get }

    /// Frames handed to the transport since the link came up. Diagnostic: it tells
    /// an operator whether the app is emitting at all.
    var framesSent: Int { get }

    func connect()
    func disconnect()

    /// Frames are sent in order. Callers pass complete frames — a frame is never
    /// split across a send (docs/ble-protocol.md §Frames characteristic).
    func send(_ frames: [[UInt8]])

    /// RESET + local state clear. Idempotent, and safe to call when not connected.
    func releaseAll()
}

public extension ControlLink {
    func send(_ frame: [UInt8]) { send([frame]) }

    /// Transports without a status channel simply have nothing to report.
    var bridgeStatus: BridgeStatus? { nil }
}
