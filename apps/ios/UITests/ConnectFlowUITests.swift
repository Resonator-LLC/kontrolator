//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ConnectFlowUITests.swift
//
//  Smoke test of the actual product: launch, connect to a bridge, land on the
//  Control screen. Screenshots are attached so a run leaves visual evidence.
//
//  Needs a reachable bridge, so it skips unless KONTROLATOR_LIVE_BRIDGE is set:
//    TEST_RUNNER_KONTROLATOR_LIVE_BRIDGE=192.0.2.1 xcodebuild test …

import XCTest

final class ConnectFlowUITests: XCTestCase {

    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()

        // First launch on a real device raises the camera prompt over the Control
        // screen; without this the run stalls behind a system alert we do not own.
        addUIInterruptionMonitor(withDescription: "camera permission") { alert in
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

    /// Every test states the transport it wants. The app persists the operator's
    /// choice, so a test that relied on whatever the last run left behind would pass
    /// or fail by run order — which is how the device run first went wrong.
    private func launch(transport: String) {
        app.launchArguments += ["-transport", transport]
        app.launch()
    }

    func testBluetoothScreenOffersBridgesAndNoAddressFields() {
        launch(transport: "bluetooth")
        XCTAssertTrue(app.staticTexts["kontrolator"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Bluetooth"].isSelected)
        XCTAssertTrue(app.staticTexts["Bridges"].exists)
        // A bridge is chosen from the scan list, never typed as an address.
        XCTAssertFalse(app.staticTexts["Host"].exists)
        XCTAssertFalse(app.staticTexts["Port"].exists)
        attach("connect-screen")
    }

    func testDevTransportRevealsHostAndPort() {
        launch(transport: "tcp")
        XCTAssertTrue(app.staticTexts["Host"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Port"].exists)
        XCTAssertTrue(app.buttons["Connect"].exists)
        attach("connect-tcp")
    }

    func testConnectingReachesTheControlScreen() throws {
        guard let host = ProcessInfo.processInfo.environment["KONTROLATOR_LIVE_BRIDGE"] else {
            throw XCTSkip("set KONTROLATOR_LIVE_BRIDGE to run the live connect flow")
        }
        // The live flow exercises the dev transport: BLE needs the Pi's GATT side.
        launch(transport: "tcp")

        let hostField = app.textFields.firstMatch
        XCTAssertTrue(hostField.waitForExistence(timeout: 5))
        hostField.tap()
        hostField.press(forDuration: 1.0)
        if app.menuItems["Select All"].waitForExistence(timeout: 1) {
            app.menuItems["Select All"].tap()
        }
        hostField.typeText(host)
        if app.buttons["Done"].exists { app.buttons["Done"].tap() }

        attach("connect-filled")
        app.buttons["Connect"].tap()


        // The Control screen is reached only on a proven link — its release-all
        // control is the marker that we got there.
        //
        // System prompts (local network on first connect, camera on first Control
        // screen) are dismissed straight on springboard rather than by tapping the
        // app: on the Control screen every touch is a click on the TARGET machine,
        // so a nudge-tap fallback would reach out and click someone's desktop.
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let releaseAll = app.buttons["Release all"]
        let deadline = Date().addingTimeInterval(40)

        while !releaseAll.exists && Date() < deadline {
            let alert = springboard.alerts.firstMatch
            if alert.exists {
                attach("system-alert")
                let allow = ["Allow", "OK", "Allow While Using App"]
                    .compactMap { alert.buttons[$0].exists ? alert.buttons[$0] : nil }
                    .first
                allow?.tap()
            }
            Thread.sleep(forTimeInterval: 0.5)
        }

        if !releaseAll.exists {
            attach("stuck")
            let tree = XCTAttachment(string: app.debugDescription)
            tree.name = "element-tree"
            tree.lifetime = .keepAlways
            add(tree)
        }
        XCTAssertTrue(releaseAll.exists, "never reached the Control screen")
        attach("control-screen")

        // The key bar must be usable the moment we arrive.
        XCTAssertTrue(app.buttons["esc"].exists)
        XCTAssertTrue(app.buttons["tab"].exists)
        XCTAssertTrue(app.buttons["⌘"].exists)
    }
}
