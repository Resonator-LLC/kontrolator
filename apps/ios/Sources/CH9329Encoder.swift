//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329Encoder.swift
//
//  TEMPORARY. This file exists only until kontrolator-ffi ships the Rust encoder
//  (stage1.md Amendment 3). Keep it self-contained and free of app dependencies so
//  swapping it out is a one-file deletion.
//
//  Frame contract: docs/ble-protocol.md §Frames characteristic + Addendum A/A.1.
//  A frame is [0x57, 0xAB, 0x00, CMD, LEN, DATA…, SUM], SUM = (Σ preceding) & 0xFF.

import Foundation

public enum CH9329 {

    // MARK: - Framing

    public static let header: [UInt8] = [0x57, 0xAB, 0x00]

    public enum Command: UInt8 {
        case getInfo  = 0x01
        case keyboard = 0x02
        case mouseAbs = 0x04
        case mouseRel = 0x05
        case reset    = 0x0F
    }

    /// Checksum over every byte preceding it, truncated to 8 bits.
    public static func checksum(_ bytes: [UInt8]) -> UInt8 {
        bytes.reduce(UInt8(0)) { $0 &+ $1 }
    }

    /// Build one complete frame. `data` must be at most 255 bytes (LEN is one byte).
    public static func frame(_ command: Command, _ data: [UInt8] = []) -> [UInt8] {
        precondition(data.count <= 255, "CH9329 LEN is a single byte")
        var body = header
        body.append(command.rawValue)
        body.append(UInt8(data.count))
        body.append(contentsOf: data)
        body.append(checksum(body))
        return body
    }

    // MARK: - Commands

    /// 0x0F RESET — the bridge releases all keys and buttons and clears state.
    /// Sent on disconnect and on backgrounding so nothing stays stuck down.
    public static func reset() -> [UInt8] { frame(.reset) }

    /// 0x01 GET_INFO — answered over TCP (Addendum A.1); the reply's version byte
    /// distinguishes the NanoKVM chip (0x38) from the pi-gadget daemon (0x30).
    public static func getInfo() -> [UInt8] { frame(.getInfo) }

    /// 0x02 KB_GENERAL — 8 data bytes: [modifiers, 0x00, k1…k6].
    public static func keyboard(_ report: KeyboardState.Report) -> [UInt8] {
        frame(.keyboard, report.bytes)
    }

    /// 0x05 MOUSE_REL — 5 data bytes: [0x01, buttons, dx, dy, wheel], deltas int8.
    public static func mouseRelative(
        buttons: MouseButtons = [],
        dx: Int8 = 0,
        dy: Int8 = 0,
        wheel: Int8 = 0
    ) -> [UInt8] {
        frame(.mouseRel, [0x01, buttons.rawValue, UInt8(bitPattern: dx), UInt8(bitPattern: dy), UInt8(bitPattern: wheel)])
    }

    /// 0x04 MOUSE_ABS — 7 data bytes: [0x02, buttons, xL, xH, yL, yH, wheel].
    /// x/y are in 4096ths of the screen, little-endian.
    ///
    /// Unused in v1 (the camera feed is not screen coordinates — calibration comes
    /// later, Amendment 3), but the frame contract lives here so the input path can
    /// gain an absolute mode without touching the encoder.
    public static func mouseAbsolute(
        buttons: MouseButtons = [],
        x: UInt16,
        y: UInt16,
        wheel: Int8 = 0
    ) -> [UInt8] {
        let cx = min(x, 4095)
        let cy = min(y, 4095)
        return frame(.mouseAbs, [
            0x02,
            buttons.rawValue,
            UInt8(cx & 0xFF), UInt8(cx >> 8),
            UInt8(cy & 0xFF), UInt8(cy >> 8),
            UInt8(bitPattern: wheel),
        ])
    }

    // MARK: - Mouse buttons

    public struct MouseButtons: OptionSet, Sendable {
        public let rawValue: UInt8
        public init(rawValue: UInt8) { self.rawValue = rawValue }

        public static let left   = MouseButtons(rawValue: 0x01)
        public static let right  = MouseButtons(rawValue: 0x02)
        public static let middle = MouseButtons(rawValue: 0x04)
    }

    // MARK: - Keyboard modifiers

    public struct Modifiers: OptionSet, Sendable {
        public let rawValue: UInt8
        public init(rawValue: UInt8) { self.rawValue = rawValue }

        public static let leftControl  = Modifiers(rawValue: 0x01)
        public static let leftShift    = Modifiers(rawValue: 0x02)
        public static let leftAlt      = Modifiers(rawValue: 0x04)
        public static let leftGUI      = Modifiers(rawValue: 0x08)
        public static let rightControl = Modifiers(rawValue: 0x10)
        public static let rightShift   = Modifiers(rawValue: 0x20)
        public static let rightAlt     = Modifiers(rawValue: 0x40)
        public static let rightGUI     = Modifiers(rawValue: 0x80)
    }

    // MARK: - Keyboard state

    /// The six-slot HID boot-keyboard report, held as state so press/release pairs
    /// stay consistent even when they interleave (a modifier held across a drag, a
    /// key repeating while another is down).
    public struct KeyboardState: Sendable {

        /// The 8 data bytes of a KB_GENERAL frame.
        public struct Report: Equatable, Sendable {
            public let bytes: [UInt8]
            init(modifiers: Modifiers, slots: [UInt8]) {
                bytes = [modifiers.rawValue, 0x00] + slots
            }
        }

        public static let slotCount = 6

        public private(set) var modifiers: Modifiers = []
        public private(set) var slots = [UInt8](repeating: 0, count: slotCount)

        public init() {}

        /// True when all six slots are occupied — further presses are dropped.
        public var isFull: Bool { !slots.contains(0) }

        /// Hold `usage` down. No-op if already held. Returns false if the report is
        /// full (six keys down); the caller decides whether that is worth surfacing.
        @discardableResult
        public mutating func press(_ usage: UInt8) -> Bool {
            guard usage != 0 else { return false }
            if slots.contains(usage) { return true }
            guard let free = slots.firstIndex(of: 0) else { return false }
            slots[free] = usage
            return true
        }

        /// Release `usage`, compacting the remaining keys toward slot 0 so the report
        /// is a stable function of the held set rather than of press order.
        public mutating func release(_ usage: UInt8) {
            guard usage != 0 else { return }
            var held = slots.filter { $0 != 0 && $0 != usage }
            held.append(contentsOf: [UInt8](repeating: 0, count: Self.slotCount - held.count))
            slots = held
        }

        public mutating func press(_ modifier: Modifiers) { modifiers.insert(modifier) }
        public mutating func release(_ modifier: Modifiers) { modifiers.remove(modifier) }

        /// Drop everything — pairs with the RESET frame.
        public mutating func releaseAll() {
            modifiers = []
            slots = [UInt8](repeating: 0, count: Self.slotCount)
        }

        public var report: Report { Report(modifiers: modifiers, slots: slots) }

        /// The KB_GENERAL frame for the current state.
        public var frame: [UInt8] { CH9329.keyboard(report) }
    }

    // MARK: - HID usage codes

    /// USB HID keyboard usage page (0x07) codes — only what v1's key bar and text
    /// field need. Modifiers are not here; they live in `Modifiers`.
    public enum Key: UInt8, Sendable {
        case a = 0x04, b, c, d, e, f, g, h, i, j, k, l, m
        case n, o, p, q, r, s, t, u, v, w, x, y, z
        case one = 0x1E, two, three, four, five, six, seven, eight, nine, zero
        case enter = 0x28, escape, backspace, tab, space
        case minus, equal, leftBracket, rightBracket, backslash
        case nonUSHash, semicolon, quote, grave, comma, period, slash
        case capsLock = 0x39
        case f1 = 0x3A, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12
        case printScreen = 0x46, scrollLock, pause, insert, home, pageUp
        case forwardDelete, end, pageDown
        case rightArrow = 0x4F, leftArrow, downArrow, upArrow
    }

    /// Map one ASCII character to the usage (and shift requirement) that produces it
    /// on a US layout. Returns nil for characters the target layout can't reach this
    /// way — callers should skip rather than send a zero usage.
    public static func usage(for character: Character) -> (key: Key, shift: Bool)? {
        if let ascii = character.asciiValue {
            switch ascii {
            case 0x61...0x7A: // a-z
                return (Key(rawValue: Key.a.rawValue + (ascii - 0x61))!, false)
            case 0x41...0x5A: // A-Z
                return (Key(rawValue: Key.a.rawValue + (ascii - 0x41))!, true)
            case 0x31...0x39: // 1-9
                return (Key(rawValue: Key.one.rawValue + (ascii - 0x31))!, false)
            default:
                break
            }
        }
        switch character {
        case "0": return (.zero, false)
        case "\n", "\r": return (.enter, false)
        case "\t": return (.tab, false)
        case " ": return (.space, false)
        case "-": return (.minus, false)
        case "=": return (.equal, false)
        case "[": return (.leftBracket, false)
        case "]": return (.rightBracket, false)
        case "\\": return (.backslash, false)
        case ";": return (.semicolon, false)
        case "'": return (.quote, false)
        case "`": return (.grave, false)
        case ",": return (.comma, false)
        case ".": return (.period, false)
        case "/": return (.slash, false)
        case "!": return (.one, true)
        case "@": return (.two, true)
        case "#": return (.three, true)
        case "$": return (.four, true)
        case "%": return (.five, true)
        case "^": return (.six, true)
        case "&": return (.seven, true)
        case "*": return (.eight, true)
        case "(": return (.nine, true)
        case ")": return (.zero, true)
        case "_": return (.minus, true)
        case "+": return (.equal, true)
        case "{": return (.leftBracket, true)
        case "}": return (.rightBracket, true)
        case "|": return (.backslash, true)
        case ":": return (.semicolon, true)
        case "\"": return (.quote, true)
        case "~": return (.grave, true)
        case "<": return (.comma, true)
        case ">": return (.period, true)
        case "?": return (.slash, true)
        default: return nil
        }
    }

    /// The press/release frame pair that types one character, or nil if unmappable.
    /// Each character is typed from a clean state so a dropped frame cannot leave a
    /// modifier latched on the target.
    public static func typeFrames(for character: Character) -> [[UInt8]]? {
        guard let (key, shift) = usage(for: character) else { return nil }
        var state = KeyboardState()
        if shift { state.press(.leftShift) }
        state.press(key.rawValue)
        let down = state.frame
        state.releaseAll()
        return [down, state.frame]
    }
}
