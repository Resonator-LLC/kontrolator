//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329Parser.swift
//
//  Incoming half of the frame contract: the bridge answers GET_INFO on TCP
//  (Addendum A), so the client needs the reader the BLE write-without-response
//  path never did. Resync rule is the bridge's, mirrored: on garbage, discard up
//  to the next 0x57 0xAB.
//
//  Kept out of CH9329Encoder.swift so that file stays the single temporary unit
//  kontrolator-ffi replaces.

import Foundation

public struct CH9329Parser {

    /// A validated inbound frame. `command` has the response bit set by the bridge
    /// (GET_INFO 0x01 comes back as 0x81).
    public struct Frame: Equatable, Sendable {
        public let command: UInt8
        public let data: [UInt8]
        public let raw: [UInt8]
    }

    private var buffer: [UInt8] = []

    /// Frames dropped to resync — diagnostics only, mirrors the bridge's counter.
    public private(set) var discardedBytes = 0

    public init() {}

    /// Feed received bytes; get back every complete, checksum-valid frame they completed.
    public mutating func consume(_ bytes: [UInt8]) -> [Frame] {
        buffer.append(contentsOf: bytes)
        var frames: [Frame] = []

        while true {
            guard let start = resyncIndex() else {
                // No header anywhere: everything buffered is garbage except a
                // possible trailing 0x57 that may begin a header next read.
                let keep = buffer.last == 0x57 ? 1 : 0
                discardedBytes += buffer.count - keep
                buffer = Array(buffer.suffix(keep))
                break
            }
            if start > 0 {
                discardedBytes += start
                buffer.removeFirst(start)
            }
            // Need header(3) + cmd + len before the length is known.
            guard buffer.count >= 5 else { break }
            let length = Int(buffer[4])
            let total = 5 + length + 1
            guard buffer.count >= total else { break }

            let candidate = Array(buffer.prefix(total))
            let expected = candidate.dropLast().reduce(UInt8(0)) { $0 &+ $1 }
            if candidate[total - 1] == expected {
                frames.append(Frame(
                    command: candidate[3],
                    data: Array(candidate[5..<(5 + length)]),
                    raw: candidate
                ))
                buffer.removeFirst(total)
            } else {
                // Bad checksum: this was not a frame. Drop the header and resync.
                discardedBytes += 2
                buffer.removeFirst(2)
            }
        }
        return frames
    }

    /// Index of the next `0x57 0xAB` header, or nil if the buffer holds none.
    private func resyncIndex() -> Int? {
        guard buffer.count >= 2 else { return nil }
        for index in 0...(buffer.count - 2) where buffer[index] == 0x57 && buffer[index + 1] == 0xAB {
            return index
        }
        return nil
    }

    // MARK: - GET_INFO

    /// GET_INFO response command byte (0x01 | response bit).
    public static let getInfoResponse: UInt8 = 0x81

    /// Interpret a GET_INFO reply. Observed from kontrolator_gadgetd on the Pi:
    /// `57 AB 00 81 08 30 00 00 00 00 00 00 00 BB` — version 0x30, target-connected 0.
    /// data[0] = version, data[1] = target connected, data[2] = lock-LED indicators.
    public static func info(from frame: Frame) -> BridgeInfo? {
        guard frame.command == getInfoResponse, frame.data.count >= 2 else { return nil }
        return BridgeInfo(
            implementation: .init(versionByte: frame.data[0]),
            targetConnected: frame.data[1] != 0,
            raw: frame.raw
        )
    }
}
