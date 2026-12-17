//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  InputCoordinator.swift
//
//  Gestures and keystrokes in, CH9329 frames out. Everything the UI knows about
//  input lives here; the views hold no protocol knowledge and the link holds no
//  gesture knowledge.
//
//  Two things this has to get right that a naive mapping gets wrong:
//    · MOUSE_REL deltas are int8. A fast swipe is hundreds of points and must be
//      split across frames, not clamped — clamping turns a flick into a stutter.
//    · Touch deltas are fractional. Truncating each one loses slow movement
//      entirely, so the remainder is carried.

import Foundation
import Observation

@MainActor
@Observable
public final class InputCoordinator {

    private let link: any ControlLink
    private var keyboard = CH9329.KeyboardState()

    /// Points of finger travel per unit of cursor travel. Higher = faster cursor.
    public var sensitivity: Double = 1.6
    /// Scroll notches per point of two-finger travel.
    public var scrollSensitivity: Double = 0.06

    /// Sub-integer movement carried between events so slow drags still move.
    private var residualX: Double = 0
    private var residualY: Double = 0
    private var residualScroll: Double = 0

    /// Modifiers latch: tap Cmd, tap a key, tap Cmd again to release. Chosen over
    /// auto-clearing so a chord like Cmd-Shift-4 is possible one finger at a time.
    public private(set) var latchedModifiers: CH9329.Modifiers = []

    /// Buttons currently held down by a gesture (as opposed to a click, which is a
    /// press and release in one go).
    public private(set) var heldButtons: CH9329.MouseButtons = []

    // MARK: - Held-state keepalive (Addendum C.3)

    /// How often held state is re-asserted. The bridge releases everything after 3 s
    /// of silence while something is held, which bounds a stuck key on an abrupt
    /// drop to ~3 s instead of BLE's ~20 s supervision timeout — but only if we keep
    /// talking. Idempotent by construction: it re-sends the state, not an edge.
    public var keepaliveInterval: TimeInterval = 1.0

    private var keepaliveTask: Task<Void, Never>?

    /// True while anything is down on the target and would stay down if we vanished.
    public var hasHeldState: Bool {
        !latchedModifiers.isEmpty
            || keyboard.slots.contains { $0 != 0 }
            || !heldButtons.isEmpty
    }

    public init(link: any ControlLink) {
        self.link = link
    }

    /// Start or stop the keepalive to match what is actually held. Called after every
    /// state change rather than by each caller, so a new input path cannot forget it.
    private func syncKeepalive() {
        guard hasHeldState else {
            keepaliveTask?.cancel()
            keepaliveTask = nil
            return
        }
        guard keepaliveTask == nil else { return }

        // Weak self is what retires this loop when the coordinator goes away: there
        // is no deinit to cancel from, since deinit cannot touch main-actor state.
        keepaliveTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let interval = self?.keepaliveInterval else { return }
                try? await Task.sleep(for: .seconds(interval))
                guard !Task.isCancelled, let self, self.hasHeldState else { return }
                self.sendHeldState()
            }
        }
    }

    /// Re-assert everything currently down. Safe to repeat: these are absolute state
    /// reports, not deltas.
    private func sendHeldState() {
        var frames: [[UInt8]] = []
        if !latchedModifiers.isEmpty || keyboard.slots.contains(where: { $0 != 0 }) {
            frames.append(keyboard.frame)
        }
        if !heldButtons.isEmpty {
            frames.append(CH9329.mouseRelative(buttons: heldButtons))
        }
        guard !frames.isEmpty else { return }
        link.send(frames)
    }

    // MARK: - Pointer

    /// Split a move into as many MOUSE_REL frames as the int8 delta range needs.
    /// Pure and static so the splitting rule is testable without a link.
    public nonisolated static func relativeFrames(
        dx: Int,
        dy: Int,
        buttons: CH9329.MouseButtons = []
    ) -> [[UInt8]] {
        var remainingX = dx
        var remainingY = dy
        var frames: [[UInt8]] = []

        while remainingX != 0 || remainingY != 0 {
            let stepX = max(-127, min(127, remainingX))
            let stepY = max(-127, min(127, remainingY))
            frames.append(CH9329.mouseRelative(
                buttons: buttons,
                dx: Int8(stepX),
                dy: Int8(stepY)
            ))
            remainingX -= stepX
            remainingY -= stepY
        }
        return frames
    }

    /// Feed one gesture increment, in points.
    public func moveCursor(dx: Double, dy: Double, buttons: CH9329.MouseButtons = []) {
        let scaledX = dx * sensitivity + residualX
        let scaledY = dy * sensitivity + residualY

        let stepX = scaledX.rounded(.towardZero)
        let stepY = scaledY.rounded(.towardZero)
        residualX = scaledX - stepX
        residualY = scaledY - stepY

        guard stepX != 0 || stepY != 0 else { return }
        link.send(Self.relativeFrames(dx: Int(stepX), dy: Int(stepY), buttons: buttons))
    }

    /// Press and release in one go — a tap.
    public func click(_ button: CH9329.MouseButtons) {
        link.send([
            CH9329.mouseRelative(buttons: button),
            CH9329.mouseRelative(buttons: []),
        ])
    }

    public func pressButton(_ button: CH9329.MouseButtons) {
        heldButtons.insert(button)
        link.send(CH9329.mouseRelative(buttons: heldButtons))
        syncKeepalive()
    }

    public func releaseButtons() {
        heldButtons = []
        link.send(CH9329.mouseRelative(buttons: []))
        syncKeepalive()
    }

    /// Two-finger drag. Positive `dy` (fingers down) scrolls the content down, the
    /// direction iOS trackpads call natural.
    public func scroll(dy: Double) {
        let scaled = dy * scrollSensitivity + residualScroll
        let notches = scaled.rounded(.towardZero)
        residualScroll = scaled - notches
        guard notches != 0 else { return }

        var remaining = Int(notches)
        while remaining != 0 {
            let step = max(-127, min(127, remaining))
            link.send(CH9329.mouseRelative(wheel: Int8(step)))
            remaining -= step
        }
    }

    /// Drop carried movement — call when a gesture ends so the next one starts clean.
    public func endGesture() {
        residualX = 0
        residualY = 0
        residualScroll = 0
    }

    // MARK: - Keyboard

    /// Type one character, honouring any latched modifiers.
    /// Returns false for characters the US layout cannot reach (the caller should
    /// not silently pretend it typed something).
    @discardableResult
    public func type(_ character: Character) -> Bool {
        guard let (key, needsShift) = CH9329.usage(for: character) else { return false }
        return tap(key, extraModifiers: needsShift ? .leftShift : [])
    }

    /// Press and release one key with the latched modifiers plus `extraModifiers`.
    @discardableResult
    public func tap(_ key: CH9329.Key, extraModifiers: CH9329.Modifiers = []) -> Bool {
        var state = keyboard
        state.press(latchedModifiers)
        state.press(extraModifiers)
        guard state.press(key.rawValue) else { return false }
        let down = state.frame

        state.release(key.rawValue)
        state.release(extraModifiers)
        let up = state.frame

        link.send([down, up])
        return true
    }

    /// Latch or unlatch a modifier (the Cmd/Ctrl/Alt/Shift keys in the bar).
    public func toggleModifier(_ modifier: CH9329.Modifiers) {
        if latchedModifiers.contains(modifier) {
            latchedModifiers.remove(modifier)
        } else {
            latchedModifiers.insert(modifier)
        }
        // Reflect the latch on the target immediately: holding Cmd should raise the
        // app switcher, not wait for a key that may never come.
        keyboard.releaseAll()
        keyboard.press(latchedModifiers)
        link.send(keyboard.frame)
        syncKeepalive()
    }

    /// Everything up, locally and on the target.
    public func releaseEverything() {
        latchedModifiers = []
        heldButtons = []
        keyboard.releaseAll()
        endGesture()
        link.releaseAll()
        syncKeepalive()
    }
}
