//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CameraPreview.swift
//
//  The camera IS the video feed (Amendment 3, "point & control"): the operator
//  points the phone at the target's monitor. There is no capture, no recording and
//  no frame processing — pixels go straight to a preview layer.

import AVFoundation
import SwiftUI

/// Owns the capture session. Not an actor: AVCaptureSession has its own internal
/// locking and wants configuration off the main thread, so access is funnelled
/// through `queue` instead.
final class CameraController: @unchecked Sendable {

    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "net.rahar.kontrolator.camera")
    private var isConfigured = false

    enum Availability: Equatable {
        case unknown
        case authorized
        case denied
        case unavailable(String)
    }

    /// Ask once; the Info.plist string explains why we want it.
    func requestAccess() async -> Availability {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            return .authorized
        case .notDetermined:
            return await AVCaptureDevice.requestAccess(for: .video) ? .authorized : .denied
        case .denied, .restricted:
            return .denied
        @unknown default:
            return .denied
        }
    }

    func start() {
        queue.async { [self] in
            if !isConfigured {
                configure()
                isConfigured = true
            }
            guard !session.isRunning else { return }
            session.startRunning()
        }
    }

    func stop() {
        queue.async { [self] in
            guard session.isRunning else { return }
            session.stopRunning()
        }
    }

    private func configure() {
        session.beginConfiguration()
        // A monitor is mostly static; .high is plenty and keeps the phone cool
        // through a long session.
        session.sessionPreset = .high

        guard
            let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
            let input = try? AVCaptureDeviceInput(device: device),
            session.canAddInput(input)
        else {
            session.commitConfiguration()
            return
        }
        session.addInput(input)
        session.commitConfiguration()
    }
}

/// Hosts the preview layer. A plain UIView subclass so the layer resizes with the
/// view instead of being manually tracked.
final class PreviewView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }

    var previewLayer: AVCaptureVideoPreviewLayer {
        layer as! AVCaptureVideoPreviewLayer
    }
}

struct CameraPreview: UIViewRepresentable {
    let controller: CameraController

    func makeUIView(context: Context) -> PreviewView {
        let view = PreviewView()
        view.previewLayer.session = controller.session
        view.previewLayer.videoGravity = .resizeAspectFill
        view.backgroundColor = .black
        return view
    }

    func updateUIView(_ uiView: PreviewView, context: Context) {}
}
