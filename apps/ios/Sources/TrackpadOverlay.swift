//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  TrackpadOverlay.swift
//
//  The transparent layer over the camera feed that turns touches into pointer
//  input. UIKit rather than SwiftUI gestures because the gesture set is defined by
//  touch COUNT (two-finger tap, two-finger drag) and SwiftUI has no vocabulary for
//  that.
//
//  Mapping (brief, milestone 3):
//    drag            → relative mouse move
//    tap             → left click
//    two-finger tap  → right click
//    two-finger drag → wheel

import SwiftUI
import UIKit

struct TrackpadOverlay: UIViewRepresentable {

    /// Incremental movement in points since the last callback.
    var onMove: @MainActor (CGPoint) -> Void
    var onScroll: @MainActor (CGFloat) -> Void
    var onLeftClick: @MainActor () -> Void
    var onRightClick: @MainActor () -> Void
    var onGestureEnded: @MainActor () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.backgroundColor = .clear
        view.isMultipleTouchEnabled = true

        let coordinator = context.coordinator

        let pan = UIPanGestureRecognizer(target: coordinator, action: #selector(Coordinator.handlePan))
        pan.minimumNumberOfTouches = 1
        pan.maximumNumberOfTouches = 1

        let twoFingerPan = UIPanGestureRecognizer(target: coordinator, action: #selector(Coordinator.handleTwoFingerPan))
        twoFingerPan.minimumNumberOfTouches = 2
        twoFingerPan.maximumNumberOfTouches = 2

        let tap = UITapGestureRecognizer(target: coordinator, action: #selector(Coordinator.handleTap))

        let twoFingerTap = UITapGestureRecognizer(target: coordinator, action: #selector(Coordinator.handleTwoFingerTap))
        twoFingerTap.numberOfTouchesRequired = 2

        for recognizer in [pan, twoFingerPan, tap, twoFingerTap] as [UIGestureRecognizer] {
            recognizer.delegate = coordinator
            view.addGestureRecognizer(recognizer)
        }
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.parent = self
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var parent: TrackpadOverlay

        init(_ parent: TrackpadOverlay) {
            self.parent = parent
        }

        @objc func handlePan(_ recognizer: UIPanGestureRecognizer) {
            switch recognizer.state {
            case .changed:
                // Read then zero: the recognizer reports cumulative translation, and
                // the wire protocol wants increments.
                let translation = recognizer.translation(in: recognizer.view)
                recognizer.setTranslation(.zero, in: recognizer.view)
                parent.onMove(translation)
            case .ended, .cancelled, .failed:
                parent.onGestureEnded()
            default:
                break
            }
        }

        @objc func handleTwoFingerPan(_ recognizer: UIPanGestureRecognizer) {
            switch recognizer.state {
            case .changed:
                let translation = recognizer.translation(in: recognizer.view)
                recognizer.setTranslation(.zero, in: recognizer.view)
                parent.onScroll(translation.y)
            case .ended, .cancelled, .failed:
                parent.onGestureEnded()
            default:
                break
            }
        }

        @objc func handleTap(_ recognizer: UITapGestureRecognizer) {
            guard recognizer.state == .ended else { return }
            parent.onLeftClick()
        }

        @objc func handleTwoFingerTap(_ recognizer: UITapGestureRecognizer) {
            guard recognizer.state == .ended else { return }
            parent.onRightClick()
        }

        nonisolated func gestureRecognizer(
            _ gestureRecognizer: UIGestureRecognizer,
            shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer
        ) -> Bool {
            // Taps and pans of different touch counts are mutually exclusive by their
            // own definitions; letting them run together avoids a delay on every tap.
            true
        }
    }
}
