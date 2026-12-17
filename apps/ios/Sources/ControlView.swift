//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ControlView.swift
//
//  Point the phone at the target's monitor; the whole screen is both the video
//  feed and the trackpad. Chrome is kept to the edges — the middle of the screen
//  is the thing the operator is actually looking at.

import SwiftUI

struct ControlView: View {

    /// Whichever transport proved itself on the Connect screen.
    let link: any ControlLink
    let input: InputCoordinator
    let camera: CameraController
    var onDisconnect: () -> Void

    @State private var cameraAccess: CameraController.Availability = .unknown
    @State private var isKeyboardUp = false
    /// Diagnostics stay off the operator's glass: the HUD earns its space by being
    /// minimal. Long-press the link badge to reveal them when something needs
    /// explaining — the badge sits in the top bar, so the press never reaches the
    /// trackpad and never becomes a click on the target.
    @State private var showsDiagnostics = false
    @State private var lastFeedback: String?
    @State private var feedbackTask: Task<Void, Never>?

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            switch cameraAccess {
            case .authorized:
                CameraPreview(controller: camera).ignoresSafeArea()
            case .denied:
                cameraMessage(
                    "Camera access is off",
                    detail: "kontrolator shows the target's screen through the camera. Enable it in Settings."
                )
            case .unavailable(let reason):
                cameraMessage("No camera", detail: reason)
            case .unknown:
                ProgressView().tint(.white)
            }

            TrackpadOverlay(
                onMove: { input.moveCursor(dx: $0.x, dy: $0.y) },
                onScroll: { input.scroll(dy: $0) },
                onLeftClick: {
                    input.click(.left)
                    flash("click")
                },
                onRightClick: {
                    input.click(.right)
                    flash("right click")
                },
                onGestureEnded: { input.endGesture() }
            )
            .ignoresSafeArea()

            KeyCaptureField(
                isFocused: $isKeyboardUp,
                onCharacter: { character in
                    if !input.type(character) { flash("no key for “\(character)”") }
                },
                onBackspace: { input.tap(.backspace) },
                onReturn: { input.tap(.enter) }
            )
            .frame(width: 1, height: 1)
            .opacity(0.01)

            VStack {
                topBar
                Spacer()
                if let lastFeedback {
                    Text(lastFeedback)
                        .font(.caption.monospaced())
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(.black.opacity(0.6), in: Capsule())
                        .foregroundStyle(.white)
                        .transition(.opacity)
                }
                keyBar
            }
        }
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        .task {
            cameraAccess = await camera.requestAccess()
            if cameraAccess == .authorized { camera.start() }
        }
        .onDisappear {
            camera.stop()
            feedbackTask?.cancel()
        }
    }

    // MARK: - Chrome

    private var topBar: some View {
        HStack(spacing: 12) {
            Button {
                input.releaseEverything()
                camera.stop()
                onDisconnect()
            } label: {
                Label("Disconnect", systemImage: "xmark.circle.fill")
                    .labelStyle(.iconOnly)
                    .font(.title2)
            }

            linkBadge

            Spacer()

            statusBadges

            Button {
                // The escape hatch for a stuck key or button on the target.
                input.releaseEverything()
                flash("released all")
            } label: {
                Label("Release all", systemImage: "hand.raised.slash")
                    .labelStyle(.iconOnly)
                    .font(.title3)
            }

            Button {
                isKeyboardUp.toggle()
            } label: {
                Label("Keyboard", systemImage: isKeyboardUp ? "keyboard.chevron.compact.down" : "keyboard")
                    .labelStyle(.iconOnly)
                    .font(.title3)
            }
        }
        .foregroundStyle(.white)
        .padding(.horizontal)
        .padding(.top, 8)
        .background(.black.opacity(0.35))
    }

    private var linkBadge: some View {
        let ready = link.state.isReady
        return HStack(spacing: 6) {
            Circle()
                .fill(ready ? .green : .orange)
                .frame(width: 8, height: 8)
            // Frame count separates "the app never sent it" from "it sent and
            // something downstream dropped it" — the question a stuck-key report
            // could not answer. Hidden until asked for.
            Text(badgeText(ready: ready))
                .font(.caption2.monospaced())
        }
        .foregroundStyle(.white.opacity(0.85))
        .contentShape(Rectangle())
        .onLongPressGesture { showsDiagnostics.toggle() }
        .accessibilityHint("Long press to show diagnostics")
    }

    private func badgeText(ready: Bool) -> String {
        guard ready else { return "reconnecting…" }
        let bridge = link.state.info?.implementation.label ?? "linked"
        return showsDiagnostics ? "\(bridge) · \(link.framesSent) frames" : bridge
    }

    /// Glanceable, not chatty: only the two things that change what the operator
    /// does next. Target-connected answers "is my input going anywhere at all";
    /// caps-lock answers "why is everything I type in capitals".
    @ViewBuilder
    private var statusBadges: some View {
        if let info = link.state.info, !info.targetConnected {
            Label("no target", systemImage: "cable.connector.slash")
                .labelStyle(.titleAndIcon)
                .font(.caption2)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(.orange.opacity(0.9), in: Capsule())
                .foregroundStyle(.black)
        } else if link.bridgeStatus?.targetLinkUp == false {
            // The bridge says the host went away since we connected.
            Label("target down", systemImage: "cable.connector.slash")
                .labelStyle(.titleAndIcon)
                .font(.caption2)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(.orange.opacity(0.9), in: Capsule())
                .foregroundStyle(.black)
        }

        if link.bridgeStatus?.capsLock == true {
            Text("CAPS")
                .font(.caption2.monospaced().weight(.semibold))
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(.white.opacity(0.9), in: Capsule())
                .foregroundStyle(.black)
        }
    }

    // MARK: - Key bar

    private var keyBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                modifierKey("⌘", .leftGUI)
                modifierKey("⌃", .leftControl)
                modifierKey("⌥", .leftAlt)
                modifierKey("⇧", .leftShift)

                Divider().frame(height: 24).overlay(.white.opacity(0.3))

                specialKey("esc", .escape)
                specialKey("tab", .tab)
                specialKey("⏎", .enter)
                specialKey("del", .forwardDelete)

                Divider().frame(height: 24).overlay(.white.opacity(0.3))

                specialKey("←", .leftArrow)
                specialKey("↓", .downArrow)
                specialKey("↑", .upArrow)
                specialKey("→", .rightArrow)
            }
            .padding(.horizontal)
            .padding(.vertical, 10)
        }
        .background(.black.opacity(0.45))
    }

    private func modifierKey(_ label: String, _ modifier: CH9329.Modifiers) -> some View {
        let latched = input.latchedModifiers.contains(modifier)
        return Button {
            input.toggleModifier(modifier)
        } label: {
            Text(label)
                .font(.system(.body, design: .rounded).weight(.medium))
                .frame(minWidth: 44, minHeight: 34)
                .background(latched ? .white : .white.opacity(0.15), in: RoundedRectangle(cornerRadius: 8))
                .foregroundStyle(latched ? .black : .white)
        }
        .buttonStyle(.plain)
    }

    private func specialKey(_ label: String, _ key: CH9329.Key) -> some View {
        Button {
            input.tap(key)
        } label: {
            Text(label)
                .font(.system(.callout, design: .rounded))
                .frame(minWidth: 44, minHeight: 34)
                .background(.white.opacity(0.15), in: RoundedRectangle(cornerRadius: 8))
                .foregroundStyle(.white)
        }
        .buttonStyle(.plain)
    }

    private func cameraMessage(_ title: String, detail: String) -> some View {
        VStack(spacing: 8) {
            Image(systemName: "video.slash").font(.largeTitle)
            Text(title).font(.headline)
            Text(detail)
                .font(.caption)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)
        }
        .foregroundStyle(.white)
        .padding(40)
    }

    /// Momentary confirmation that a tap did something — without it, a click that
    /// reaches a target with nothing plugged in looks identical to a dead app.
    private func flash(_ message: String) {
        lastFeedback = message
        feedbackTask?.cancel()
        feedbackTask = Task {
            try? await Task.sleep(for: .seconds(1.2))
            guard !Task.isCancelled else { return }
            withAnimation { lastFeedback = nil }
        }
    }
}
