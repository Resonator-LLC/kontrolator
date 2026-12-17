//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BluetoothLadderUITests.swift
//
//  The live BLE ladder: discover → connect → subscribe → probe → ready → input.
//  Opt-in via KONTROLATOR_LIVE_BLE, because it needs something advertising the
//  control service (the Pi, or scratchpad/fakebridge on a Mac).
//
//  Gestures here are safe by construction when run against fakebridge: it decodes
//  and prints frames and drives no USB HID. Against a real Pi with a target
//  attached, this test moves someone's cursor — so it stays opt-in.

import XCTest

final class BluetoothLadderUITests: XCTestCase {

    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        addUIInterruptionMonitor(withDescription: "system permission") { alert in
            for label in ["Allow", "OK", "Allow While Using App"] where alert.buttons[label].exists {
                alert.buttons[label].tap()
                return true
            }
            return false
        }
    }

    private func attach(_ name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    func testDiscoverConnectAndSendInputOverBluetooth() throws {
        guard ProcessInfo.processInfo.environment["KONTROLATOR_LIVE_BLE"] != nil else {
            throw XCTSkip("set KONTROLATOR_LIVE_BLE with a bridge advertising the control service")
        }
        app.launchArguments += ["-transport", "bluetooth"]
        app.launch()

        // Rung 1: discovery. The scan list is the only way to reach a bridge.
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        // Match on the signal reading, not the name. Bridges do not share a naming
        // convention: the Pi advertises "kontrolator-16bf" but a Flipper advertises
        // "kXXXX", because its GAP stack rejects a 6+ character name inside the
        // 28-byte advertisement (Addendum D). Clients scan-filter on the service
        // UUID and treat the name as cosmetic — a test that assumes the Pi's naming
        // would report "no bridge discovered" against a Flipper and send someone
        // hunting a client bug that does not exist.
        let bridge = app.buttons.containing(NSPredicate(format: "label CONTAINS 'dBm'")).firstMatch
        let deadline = Date().addingTimeInterval(30)
        while !bridge.exists && Date() < deadline {
            let alert = springboard.alerts.firstMatch
            if alert.exists {
                for label in ["Allow", "OK"] where alert.buttons[label].exists {
                    alert.buttons[label].tap()
                    break
                }
            }
            Thread.sleep(forTimeInterval: 0.5)
        }
        if !bridge.exists {
            attach("discovery-failed")
            let tree = XCTAttachment(string: app.debugDescription)
            tree.name = "element-tree"
            tree.lifetime = .keepAlways
            add(tree)
        }
        XCTAssertTrue(bridge.exists, "no bridge discovered — is something advertising the control service?")
        attach("ble-discovered")

        // Rung 2-4: connect, subscribe, probe. The Control screen is reached only
        // when GET_INFO has been answered, so arriving proves all three.
        // Coordinate tap rather than element tap: SwiftUI rows inside a Form do not
        // always accept XCUITest's synthesised element tap, and a tap that silently
        // does nothing looks exactly like a client that cannot connect.
        bridge.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        let releaseAll = app.buttons["Release all"]
        if !releaseAll.waitForExistence(timeout: 25) {
            attach("connect-failed")
            let tree = XCTAttachment(string: app.debugDescription)
            tree.name = "connect-failed-tree"
            tree.lifetime = .keepAlways
            add(tree)
        }
        XCTAssertTrue(releaseAll.exists,
                      "never reached the Control screen — discovery worked but the link was never proven")
        attach("ble-control-screen")

        // Rung 5: input. A drag, then its inverse, so a real target would end where
        // it started; then a tap and a key from the bar.
        let surface = app.children(matching: .window).element(boundBy: 0)
        surface.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 0.05,
                   thenDragTo: surface.coordinate(withNormalizedOffset: CGVector(dx: 0.75, dy: 0.6)))
        surface.coordinate(withNormalizedOffset: CGVector(dx: 0.75, dy: 0.6))
            .press(forDuration: 0.05,
                   thenDragTo: surface.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)))

        // A latched modifier rather than a real key: this exercises the keyboard
        // frame path while producing NOTHING on the target. The Pi is wired into
        // a real MacBook — pressing esc here would reach out and cancel
        // whatever he has open.
        app.buttons["⌘"].tap()
        Thread.sleep(forTimeInterval: 2.5)   // let the C.3 keepalive re-assert it
        app.buttons["⌘"].tap()
        attach("ble-after-input")

        // Rung 6: teardown releases everything.
        app.buttons["Disconnect"].tap()
        XCTAssertTrue(app.buttons["Bluetooth"].waitForExistence(timeout: 10),
                      "disconnect should return to the Connect screen")
    }
}
