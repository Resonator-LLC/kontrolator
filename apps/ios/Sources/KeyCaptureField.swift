//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  KeyCaptureField.swift
//
//  An invisible text field whose only job is to raise the keyboard and forward
//  every keystroke to the target. It never accumulates text: what the operator
//  types goes to the target machine, not into the phone.
//
//  A zero-width sentinel keeps the field non-empty so backspace still reaches us —
//  iOS does not report deletions from an empty field.

import SwiftUI
import UIKit

final class KeyCaptureTextField: UITextField {
    var onDeleteBackward: (() -> Void)?

    override func deleteBackward() {
        onDeleteBackward?()
        // Do not call super: the sentinel must survive so the next backspace also
        // reaches us.
    }
}

struct KeyCaptureField: UIViewRepresentable {

    private static let sentinel = "\u{200B}"

    @Binding var isFocused: Bool
    /// Every inserted character, in order.
    var onCharacter: @MainActor (Character) -> Void
    var onBackspace: @MainActor () -> Void
    var onReturn: @MainActor () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> KeyCaptureTextField {
        let field = KeyCaptureTextField()
        field.delegate = context.coordinator
        field.text = Self.sentinel
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.spellCheckingType = .no
        field.smartQuotesType = .no
        field.smartDashesType = .no
        field.smartInsertDeleteType = .no
        field.inlinePredictionType = .no
        field.keyboardAppearance = .dark
        field.returnKeyType = .default
        field.tintColor = .clear      // no caret over the camera feed
        field.textColor = .clear
        field.backgroundColor = .clear
        field.onDeleteBackward = { [weak coordinator = context.coordinator] in
            coordinator?.parent.onBackspace()
        }
        return field
    }

    func updateUIView(_ uiView: KeyCaptureTextField, context: Context) {
        context.coordinator.parent = self
        if isFocused, !uiView.isFirstResponder {
            uiView.becomeFirstResponder()
        } else if !isFocused, uiView.isFirstResponder {
            uiView.resignFirstResponder()
        }
    }

    @MainActor
    final class Coordinator: NSObject, UITextFieldDelegate {
        var parent: KeyCaptureField

        init(_ parent: KeyCaptureField) {
            self.parent = parent
        }

        func textField(
            _ textField: UITextField,
            shouldChangeCharactersIn range: NSRange,
            replacementString string: String
        ) -> Bool {
            for character in string {
                if character == "\n" || character == "\r" {
                    parent.onReturn()
                } else {
                    parent.onCharacter(character)
                }
            }
            // Never let the field hold text — the target is the only place these
            // characters should appear.
            return false
        }

        func textFieldShouldReturn(_ textField: UITextField) -> Bool {
            parent.onReturn()
            return false
        }

        func textFieldDidEndEditing(_ textField: UITextField) {
            textField.text = KeyCaptureField.sentinel
            parent.isFocused = false
        }
    }
}
