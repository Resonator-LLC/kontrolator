//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329EncoderTests.swift
//
//  The golden vectors come from docs/ble-protocol.md §Test checklist — the same
//  byte strings that were poked at the bridge by hand. If the encoder disagrees
//  with these, the bridge will not move a cursor.

import XCTest
@testable import Kontrolator

final class CH9329EncoderTests: XCTestCase {

    private func hex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02X", $0) }.joined(separator: " ")
    }

    // MARK: - Golden vectors

    func testGoldenKeyPressA() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        XCTAssertEqual(hex(state.frame), "57 AB 00 02 08 00 00 04 00 00 00 00 00 10")
    }

    func testGoldenKeyReleaseAll() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        state.release(CH9329.Key.a.rawValue)
        XCTAssertEqual(hex(state.frame), "57 AB 00 02 08 00 00 00 00 00 00 00 00 0C")
    }

    func testGoldenReset() {
        XCTAssertEqual(hex(CH9329.reset()), "57 AB 00 0F 00 11")
    }

    func testGoldenRelativeWiggle() {
        let frame = CH9329.mouseRelative(dx: 10, dy: 10)
        XCTAssertEqual(hex(frame), "57 AB 00 05 05 01 00 0A 0A 00 21")
    }

    // MARK: - Framing

    func testChecksumIsSumOfPrecedingBytesTruncated() {
        let frame = CH9329.frame(.keyboard, [0x00, 0x00, 0x04, 0, 0, 0, 0, 0])
        let sum = frame.dropLast().reduce(UInt8(0)) { $0 &+ $1 }
        XCTAssertEqual(frame.last, sum)
    }

    func testEveryFrameCarriesHeaderAndLength() {
        let frames: [[UInt8]] = [
            CH9329.reset(),
            CH9329.getInfo(),
            CH9329.mouseRelative(dx: -1, dy: -1),
            CH9329.mouseAbsolute(x: 0, y: 0),
            CH9329.KeyboardState().frame,
        ]
        for frame in frames {
            XCTAssertEqual(Array(frame.prefix(3)), [0x57, 0xAB, 0x00], "header: \(hex(frame))")
            XCTAssertEqual(Int(frame[4]), frame.count - 6, "LEN must exclude header, cmd, len, sum: \(hex(frame))")
        }
    }

    func testGetInfoIsEmptyPayload() {
        XCTAssertEqual(hex(CH9329.getInfo()), "57 AB 00 01 00 03")
    }

    // MARK: - Mouse

    func testNegativeDeltasEncodeAsTwosComplement() {
        let frame = CH9329.mouseRelative(dx: -1, dy: -128, wheel: -1)
        XCTAssertEqual(Array(frame[5...9]), [0x01, 0x00, 0xFF, 0x80, 0xFF])
    }

    func testButtonsAreABitfield() {
        let frame = CH9329.mouseRelative(buttons: [.left, .right])
        XCTAssertEqual(frame[6], 0x03)
    }

    func testAbsoluteCoordinatesAreLittleEndianAndClamped() {
        let frame = CH9329.mouseAbsolute(x: 0x0123, y: 0xFFFF)
        // x = 0x0123 → 23 01; y clamps to 4095 (0x0FFF) → FF 0F
        XCTAssertEqual(Array(frame[7...10]), [0x23, 0x01, 0xFF, 0x0F])
    }

    // MARK: - Keyboard state

    func testSixSlotsFillThenPressesAreDropped() {
        var state = CH9329.KeyboardState()
        for key in [0x04, 0x05, 0x06, 0x07, 0x08, 0x09] as [UInt8] {
            XCTAssertTrue(state.press(key))
        }
        XCTAssertTrue(state.isFull)
        XCTAssertFalse(state.press(0x0A))
        XCTAssertEqual(state.slots, [0x04, 0x05, 0x06, 0x07, 0x08, 0x09])
    }

    func testRepeatedPressDoesNotConsumeASecondSlot() {
        var state = CH9329.KeyboardState()
        state.press(CH9329.Key.a.rawValue)
        state.press(CH9329.Key.a.rawValue)
        XCTAssertEqual(state.slots, [0x04, 0, 0, 0, 0, 0])
    }

    func testReleaseCompactsRemainingKeys() {
        var state = CH9329.KeyboardState()
        state.press(0x04)
        state.press(0x05)
        state.press(0x06)
        state.release(0x05)
        XCTAssertEqual(state.slots, [0x04, 0x06, 0, 0, 0, 0])
    }

    func testModifiersRideInByteZero() {
        var state = CH9329.KeyboardState()
        state.press(.leftShift)
        state.press(.leftGUI)
        state.press(CH9329.Key.a.rawValue)
        XCTAssertEqual(hex(state.frame), "57 AB 00 02 08 0A 00 04 00 00 00 00 00 1A")
    }

    func testReleaseAllClearsModifiersAndSlots() {
        var state = CH9329.KeyboardState()
        state.press(.leftControl)
        state.press(0x04)
        state.releaseAll()
        XCTAssertEqual(hex(state.frame), "57 AB 00 02 08 00 00 00 00 00 00 00 00 0C")
    }

    // MARK: - Typing

    func testLowercaseTypesWithoutShift() {
        let frames = CH9329.typeFrames(for: "a")
        XCTAssertEqual(frames?.map(hex), [
            "57 AB 00 02 08 00 00 04 00 00 00 00 00 10",
            "57 AB 00 02 08 00 00 00 00 00 00 00 00 0C",
        ])
    }

    func testUppercaseTypesWithLeftShift() {
        let frames = CH9329.typeFrames(for: "A")
        XCTAssertEqual(frames?.first.map(hex), "57 AB 00 02 08 02 00 04 00 00 00 00 00 12")
    }

    func testDigitsAndSymbolsMapToUSLayout() {
        XCTAssertEqual(CH9329.usage(for: "1")?.key, .one)
        XCTAssertEqual(CH9329.usage(for: "0")?.key, .zero)
        XCTAssertEqual(CH9329.usage(for: "9")?.key, .nine)
        XCTAssertEqual(CH9329.usage(for: "!")?.key, .one)
        XCTAssertEqual(CH9329.usage(for: "!")?.shift, true)
        XCTAssertEqual(CH9329.usage(for: "?")?.key, .slash)
        XCTAssertEqual(CH9329.usage(for: " ")?.key, .space)
    }

    func testUnmappableCharacterYieldsNil() {
        XCTAssertNil(CH9329.usage(for: "é"))
        XCTAssertNil(CH9329.typeFrames(for: "😀"))
    }

    func testLetterUsagesCoverTheAlphabetContiguously() {
        for (offset, character) in "abcdefghijklmnopqrstuvwxyz".enumerated() {
            XCTAssertEqual(CH9329.usage(for: character)?.key.rawValue, UInt8(0x04 + offset), "\(character)")
        }
    }
}
