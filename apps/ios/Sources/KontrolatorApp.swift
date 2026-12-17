//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  KontrolatorApp.swift
//
//  v1 is two screens: pick a bridge, then point and control.

import SwiftUI

@main
struct KontrolatorApp: App {
    var body: some Scene {
        WindowGroup {
            RootView()
        }
    }
}

struct RootView: View {

    @State private var client = BridgeClient(endpoint: .init(host: "127.0.0.1"))
    @State private var ble = BLEClient(session: CoreBluetoothSession())
    @State private var input: InputCoordinator?
    @State private var camera = CameraController()
    @State private var isControlling = false
    /// Which link the Control screen is driving.
    @State private var activeLink: (any ControlLink)?

    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            if isControlling, let input, let activeLink {
                ControlView(link: activeLink, input: input, camera: camera) {
                    isControlling = false
                }
            } else {
                ConnectView(client: client, ble: ble)
            }
        }
        .onChange(of: ble.state) { _, newState in
            enter(newState, over: ble)
        }
        .onChange(of: client.state) { _, newState in
            enter(newState, over: client)
        }
        .onChange(of: scenePhase) { _, phase in
            // Backgrounding must not leave a key or button held on the target.
            if phase != .active {
                input?.releaseEverything()
                client.applicationDidEnterBackground()
                ble.applicationDidEnterBackground()
                camera.stop()
            }
        }
    }

    /// The Control screen opens only on a proven link, and closes when the link it
    /// is driving goes away. A transport that is not the active one cannot pull the
    /// operator off a working session.
    private func enter(_ newState: LinkState, over link: any ControlLink) {
        if newState.isReady {
            activeLink = link
            input = InputCoordinator(link: link)
            isControlling = true
            return
        }
        guard activeLink === link else { return }
        switch newState {
        case .idle, .failed:
            isControlling = false
        default:
            break
        }
    }
}
