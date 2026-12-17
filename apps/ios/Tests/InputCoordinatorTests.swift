//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  InputCoordinatorTests.swift
//
//  The gesture→frame mapping, checked against a link that only records.

import XCTest
@testable import Kontrolator

@MainActor
final class RecordingLink: ControlLink {
    var state: LinkState = .ready(
        BridgeInfo(implementation: .piGadget, targetConnected: true, raw: [])
    )
    private(set) var frames: [[UInt8]] = []
    private(set) var releaseAllCount = 0
    var framesSent: Int { frames.count }

    func connect() {}
    func disconnect() {}
    func send(_ frames: [[UInt8]]) { self.frames.append(contentsOf: frames) }
    func releaseAll() { releaseAllCount += 1 }

    /// Data bytes of every MOUSE_REL frame sent, as (buttons, dx, dy, wheel).
    var mouseEvents: [(buttons: UInt8, dx: Int8, dy: Int8, wheel: Int8)] {
        frames.filter { $0.count == 11 && $0[3] == 0x05 }.map {
            (buttons: $0[6],
             dx: Int8(bitPattern: $0[7]),
             dy: Int8(bitPattern: $0[8]),
             wheel: Int8(bitPattern: $0[9]))
        }
    }

    var keyboardFrames: [[UInt8]] {
        frames.filter { $0.count == 14 && $0[3] == 0x02 }
    }

    func reset() { frames.removeAll(); releaseAllCount = 0 }
}

@MainActor
final class InputCoordinatorTests: XCTestCase {

    private var link: RecordingLink!
    private var input: InputCoordinator!

    override func setUp() async throws {
        try await super.setUp()
        try await MainActor.run {
            link = RecordingLink()
            input = InputCoordinator(link: link)
            input.sensitivity = 1.0
            input.scrollSensitivity = 1.0
        }
    }

    // MARK: - Delta splitting

    func testLargeMoveIsSplitAcrossFramesNotClamped() {
        let frames = InputCoordinator.relativeFrames(dx: 300, dy: 0)
        XCTAssertEqual(frames.count, 3)

        let total = frames.reduce(0) { $0 + Int(Int8(bitPattern: $1[7])) }
        XCTAssertEqual(total, 300, "a flick must arrive whole, not clamped to 127")
    }

    func testNegativeLargeMoveSplitsSymmetrically() {
        let frames = InputCoordinator.relativeFrames(dx: -200, dy: -130)
        let totalX = frames.reduce(0) { $0 + Int(Int8(bitPattern: $1[7])) }
        let totalY = frames.reduce(0) { $0 + Int(Int8(bitPattern: $1[8])) }
        XCTAssertEqual(totalX, -200)
        XCTAssertEqual(totalY, -130)
    }

    func testZeroMoveSendsNothing() {
        XCTAssertTrue(InputCoordinator.relativeFrames(dx: 0, dy: 0).isEmpty)
    }

    func testEveryEmittedMoveIsAWellFormedFrame() {
        for frame in InputCoordinator.relativeFrames(dx: 500, dy: -500) {
            XCTAssertEqual(Array(frame.prefix(5)), [0x57, 0xAB, 0x00, 0x05, 0x05])
            XCTAssertEqual(frame.last, frame.dropLast().reduce(UInt8(0)) { $0 &+ $1 })
        }
    }

    // MARK: - Residual carrying

    func testSlowDragEventuallyMovesInsteadOfBeingTruncatedAway() {
        input.sensitivity = 0.3
        for _ in 0..<10 {
            input.moveCursor(dx: 1, dy: 0) // 0.3 px each — truncation alone loses all 10
        }
        let total = link.mouseEvents.reduce(0) { $0 + Int($1.dx) }
        // Ideal arithmetic says 3; 0.3 is not representable in binary, so the carried
        // remainder lands a unit short. Both are fine — vanishing entirely is not.
        XCTAssertGreaterThanOrEqual(total, 2, "fractional movement must accumulate, not vanish")
        XCTAssertLessThanOrEqual(total, 3)
    }

    func testEndGestureDropsCarriedRemainder() {
        input.sensitivity = 0.3
        input.moveCursor(dx: 1, dy: 0)
        input.endGesture()
        link.reset()

        for _ in 0..<3 { input.moveCursor(dx: 1, dy: 0) }
        XCTAssertEqual(link.mouseEvents.reduce(0) { $0 + Int($1.dx) }, 0,
                       "a new gesture starts from zero, not from the last one's leftovers")
    }

    func testSensitivityScalesMovement() {
        input.sensitivity = 2.0
        input.moveCursor(dx: 10, dy: -5)
        XCTAssertEqual(link.mouseEvents.first?.dx, 20)
        XCTAssertEqual(link.mouseEvents.first?.dy, -10)
    }

    // MARK: - Clicks

    func testTapSendsPressThenRelease() {
        input.click(.left)
        XCTAssertEqual(link.mouseEvents.map(\.buttons), [0x01, 0x00])
    }

    func testTwoFingerTapSendsRightButton() {
        input.click(.right)
        XCTAssertEqual(link.mouseEvents.map(\.buttons), [0x02, 0x00])
    }

    // MARK: - Scroll

    func testScrollEmitsWheelOnly() {
        input.scroll(dy: 3)
        let events = link.mouseEvents
        XCTAssertEqual(events.count, 1)
        XCTAssertEqual(events.first?.wheel, 3)
        XCTAssertEqual(events.first?.dx, 0)
        XCTAssertEqual(events.first?.dy, 0)
    }

    func testScrollCarriesFractionsToo() {
        input.scrollSensitivity = 0.4
        for _ in 0..<5 { input.scroll(dy: 1) }
        XCTAssertEqual(link.mouseEvents.reduce(0) { $0 + Int($1.wheel) }, 2)
    }

    // MARK: - Keyboard

    func testTypingSendsThePressReleasePair() {
        XCTAssertTrue(input.type("a"))
        XCTAssertEqual(link.keyboardFrames.count, 2)
        XCTAssertEqual(link.keyboardFrames[0][7], CH9329.Key.a.rawValue)
        XCTAssertEqual(link.keyboardFrames[1][7], 0, "the key must come back up")
    }

    func testUppercaseCarriesShift() {
        XCTAssertTrue(input.type("A"))
        XCTAssertEqual(link.keyboardFrames[0][5], CH9329.Modifiers.leftShift.rawValue)
        XCTAssertEqual(link.keyboardFrames[1][5], 0)
    }

    func testUnmappableCharacterIsReportedAndSendsNothing() {
        XCTAssertFalse(input.type("😀"))
        XCTAssertTrue(link.frames.isEmpty)
    }

    func testLatchedModifierAppliesToTheNextKey() {
        input.toggleModifier(.leftGUI)
        link.reset()

        XCTAssertTrue(input.tap(.c))
        XCTAssertEqual(link.keyboardFrames[0][5], CH9329.Modifiers.leftGUI.rawValue)
        XCTAssertEqual(link.keyboardFrames[0][7], CH9329.Key.c.rawValue)
        XCTAssertEqual(link.keyboardFrames[1][5], CH9329.Modifiers.leftGUI.rawValue,
                       "a latched modifier stays down after the key comes up")
    }

    func testTogglingAModifierTellsTheTargetImmediately() {
        input.toggleModifier(.leftGUI)
        XCTAssertEqual(link.keyboardFrames.last?[5], CH9329.Modifiers.leftGUI.rawValue)

        input.toggleModifier(.leftGUI)
        XCTAssertEqual(link.keyboardFrames.last?[5], 0)
        XCTAssertFalse(input.latchedModifiers.contains(.leftGUI))
    }

    func testMultipleLatchedModifiersCombine() {
        input.toggleModifier(.leftGUI)
        input.toggleModifier(.leftShift)
        link.reset()

        input.tap(.four)
        XCTAssertEqual(link.keyboardFrames[0][5], 0x0A) // GUI 0x08 | Shift 0x02
    }

    func testReleaseEverythingClearsLatchesAndTellsTheLink() {
        input.toggleModifier(.leftControl)
        input.releaseEverything()

        XCTAssertEqual(input.latchedModifiers, [])
        XCTAssertEqual(link.releaseAllCount, 1)
    }
}

// MARK: - Shipped defaults

final class TransportDefaultTests: XCTestCase {
    /// Amendment 4: the product link is Bluetooth. If this ever flips silently, the
    /// app would ship pointing at a dev-only transport.
    func testProductDefaultIsBluetooth() {
        XCTAssertEqual(Transport.productDefault, .bluetooth)
    }
}

// MARK: - Held-state keepalive (Addendum C.3)

@MainActor
final class KeepaliveTests: XCTestCase {

    private var link: RecordingLink!
    private var input: InputCoordinator!

    override func setUp() async throws {
        try await super.setUp()
        try await MainActor.run {
            link = RecordingLink()
            input = InputCoordinator(link: link)
            input.keepaliveInterval = 0.05   // 1 s in production; fast here
        }
    }

    private func wait(_ seconds: TimeInterval) {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
    }

    func testNothingHeldSendsNoKeepalive() {
        wait(0.3)
        XCTAssertTrue(link.frames.isEmpty, "an idle client must stay silent")
        XCTAssertFalse(input.hasHeldState)
    }

    func testALatchedModifierIsReasserted() {
        input.toggleModifier(.leftGUI)
        XCTAssertTrue(input.hasHeldState)
        link.reset()

        wait(0.3)
        XCTAssertGreaterThanOrEqual(link.keyboardFrames.count, 2,
                                    "held state must be re-sent, or the bridge releases it after 3 s")
    }

    func testKeepaliveIsIdempotent() {
        input.toggleModifier(.leftControl)
        link.reset()
        wait(0.3)

        let frames = link.keyboardFrames
        XCTAssertGreaterThanOrEqual(frames.count, 2)
        // Every repeat is the same absolute report — never an edge, never a delta.
        XCTAssertTrue(frames.allSatisfy { $0 == frames[0] })
        XCTAssertEqual(frames[0][5], CH9329.Modifiers.leftControl.rawValue)
    }

    func testUnlatchingStopsTheKeepalive() {
        input.toggleModifier(.leftGUI)
        wait(0.15)
        input.toggleModifier(.leftGUI)      // released
        XCTAssertFalse(input.hasHeldState)
        link.reset()

        wait(0.3)
        XCTAssertTrue(link.frames.isEmpty, "nothing held means nothing to re-assert")
    }

    func testHeldButtonIsReasserted() {
        input.pressButton(.left)
        XCTAssertTrue(input.hasHeldState)
        link.reset()

        wait(0.3)
        let held = link.mouseEvents.filter { $0.buttons == 0x01 }
        XCTAssertGreaterThanOrEqual(held.count, 2, "a held drag button must keep being asserted")
    }

    func testReleasingButtonsStopsTheKeepalive() {
        input.pressButton(.left)
        wait(0.15)
        input.releaseButtons()
        link.reset()

        wait(0.3)
        XCTAssertTrue(link.frames.isEmpty)
    }

    func testReleaseEverythingStopsTheKeepalive() {
        input.toggleModifier(.leftShift)
        input.pressButton(.left)
        input.releaseEverything()
        XCTAssertFalse(input.hasHeldState)
        link.reset()

        wait(0.3)
        XCTAssertTrue(link.frames.isEmpty, "after release-all there is nothing to keep alive")
    }

    func testKeepaliveIntervalFitsInsideTheBridgeReleaseWindow() {
        // Addendum C.3: the bridge releases after 3 s of held-state silence. The
        // shipped interval must leave room for a couple of lost packets.
        let shipped = InputCoordinator(link: RecordingLink()).keepaliveInterval
        XCTAssertEqual(shipped, 1.0)
        XCTAssertLessThanOrEqual(shipped * 3, 3.0, "three strikes must still fit inside the window")
    }
}
