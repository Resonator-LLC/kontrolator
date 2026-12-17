//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ConnectView.swift
//
//  Pick a transport and a bridge. BLE is the product path (Amendment 4); the TCP
//  path is kept for development and is labelled as such, so nobody mistakes it for
//  the shipping route.
//
//  The probe result is shown in full — including the raw reply bytes — because
//  when this does not work the operator is standing next to a Pi wondering which
//  half is wrong.

import SwiftUI

enum Transport: String, CaseIterable, Identifiable {
    case bluetooth
    case tcp

    var id: String { rawValue }

    /// What the app ships on. Amendment 4 makes BLE the product link; the TCP path
    /// survives for development only.
    static let productDefault: Transport = .bluetooth

    var label: String {
        switch self {
        case .bluetooth: return "Bluetooth"
        case .tcp: return "Wi-Fi (dev)"
        }
    }
}

struct ConnectView: View {

    @Bindable var client: BridgeClient
    var ble: BLEClient

    @AppStorage("transport") private var transport: Transport = Transport.productDefault
    @AppStorage("bridge.host") private var host = "127.0.0.1"
    @AppStorage("bridge.port") private var port = String(BridgeClient.Endpoint.defaultPort)

    @FocusState private var focusedField: Field?
    private enum Field { case host, port }

    /// Whichever link the chosen transport drives.
    private var state: LinkState {
        transport == .bluetooth ? ble.state : client.state
    }

    private var lastError: String? {
        transport == .bluetooth ? ble.lastError : client.lastError
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Transport", selection: $transport) {
                        ForEach(Transport.allCases) { option in
                            Text(option.label).tag(option)
                        }
                    }
                    .pickerStyle(.segmented)
                } footer: {
                    Text(transport == .bluetooth
                         ? "The bridge serves the kontrolator control service over Bluetooth LE."
                         : "Direct TCP on port 8329. Development path — the product link is Bluetooth.")
                }

                if transport == .bluetooth {
                    bluetoothSection
                } else {
                    tcpSection
                }

                Section("Status") {
                    statusRow
                    if let info = state.info {
                        LabeledContent("Bridge", value: info.implementation.label)
                        LabeledContent("Target") {
                            Label(
                                info.targetConnected ? "Connected" : "Not connected",
                                systemImage: info.targetConnected ? "cable.connector" : "cable.connector.slash"
                            )
                            .foregroundStyle(info.targetConnected ? .green : .orange)
                        }
                        LabeledContent("GET_INFO") {
                            Text(info.hexReply)
                                .font(.system(.caption2, design: .monospaced))
                                .foregroundStyle(.secondary)
                        }
                    }
                    if let lastError, !state.isReady {
                        Text(lastError)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }
                }

                if state.info?.targetConnected == false {
                    Section {
                        Label(
                            "The bridge is up but no target has enumerated it. Input will go nowhere until the USB cable is in a target.",
                            systemImage: "exclamationmark.triangle"
                        )
                        .font(.caption)
                        .foregroundStyle(.orange)
                    }
                }
            }
            .navigationTitle("kontrolator")
            .toolbar {
                ToolbarItem(placement: .keyboard) {
                    Button("Done") { focusedField = nil }
                }
            }
            .onAppear {
                if transport == .bluetooth, !state.isReady { ble.startScanning() }
            }
            .onChange(of: transport) { _, new in
                // Leaving a transport must not leave it holding the target.
                client.disconnect()
                ble.disconnect()
                if new == .bluetooth { ble.startScanning() } else { ble.stopScanning() }
            }
        }
    }

    // MARK: - Bluetooth

    @ViewBuilder
    private var bluetoothSection: some View {
        Section {
            if let problem = ble.availability.problem {
                Label(problem, systemImage: "exclamationmark.triangle")
                    .font(.caption)
                    .foregroundStyle(.orange)
            } else if ble.discovered.isEmpty {
                HStack(spacing: 10) {
                    ProgressView()
                    Text("Looking for bridges…").foregroundStyle(.secondary)
                }
            } else {
                ForEach(ble.discovered) { bridge in
                    // Default button style inside the Form, and an explicit content
                    // shape: with .plain the row rendered correctly but its hit area
                    // did not cover the cell, so taps landed on nothing.
                    Button {
                        ble.connect(to: bridge.id)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(bridge.name)
                                    .foregroundStyle(.primary)
                                Text("\(bridge.rssi) dBm")
                                    .font(.caption2.monospaced())
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            SignalBars(rssi: bridge.rssi)
                        }
                        .contentShape(Rectangle())
                    }
                }
            }
        } header: {
            Text("Bridges")
        } footer: {
            Text("Nearest first. Tap one to connect.")
        }

        Section {
            switch ble.state {
            case .idle, .failed:
                Button("Scan again") { ble.startScanning() }
            case .scanning:
                Button("Stop scanning") { ble.stopScanning() }
            default:
                Button("Disconnect", role: .destructive) { ble.disconnect() }
            }
        }
    }

    // MARK: - TCP

    @ViewBuilder
    private var tcpSection: some View {
        Section {
            LabeledContent("Host") {
                TextField("192.0.2.1", text: $host)
                    .keyboardType(.numbersAndPunctuation)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .multilineTextAlignment(.trailing)
                    .focused($focusedField, equals: .host)
            }
            LabeledContent("Port") {
                TextField("8329", text: $port)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .focused($focusedField, equals: .port)
            }
        } header: {
            Text("Bridge")
        } footer: {
            Text("Port 8329 is the CH9329 frame convention — the pi-gadget daemon on the Pi, or a NanoKVM passthrough.")
        }

        Section {
            switch client.state {
            case .idle, .failed:
                Button("Connect") { connectTCP() }
                    .disabled(parsedPort == nil || host.isEmpty)
            default:
                Button("Disconnect", role: .destructive) { client.disconnect() }
            }
        }
    }

    // MARK: - Status

    @ViewBuilder
    private var statusRow: some View {
        switch state {
        case .idle:
            Label("Not connected", systemImage: "circle")
                .foregroundStyle(.secondary)
        case .scanning:
            Label("Scanning…", systemImage: "dot.radiowaves.left.and.right")
        case .connecting:
            Label("Connecting…", systemImage: "arrow.triangle.2.circlepath")
        case .probing:
            Label("Probing (GET_INFO)…", systemImage: "questionmark.circle")
        case .ready:
            Label("Ready", systemImage: "checkmark.circle.fill")
                .foregroundStyle(.green)
        case .retrying(_, let attempt, _):
            Label("Retrying (attempt \(attempt))…", systemImage: "arrow.clockwise")
                .foregroundStyle(.orange)
        case .failed:
            Label("Failed", systemImage: "xmark.circle.fill")
                .foregroundStyle(.red)
        }
    }

    private var parsedPort: UInt16? { UInt16(port) }

    private func connectTCP() {
        guard let parsedPort else { return }
        focusedField = nil
        client.connect(to: .init(host: host.trimmingCharacters(in: .whitespaces), port: parsedPort))
    }
}

/// Signal strength at a glance — dBm alone means nothing to a thumb.
struct SignalBars: View {
    let rssi: Int

    private var strength: Int {
        switch rssi {
        case (-55)...: return 4
        case (-67)..<(-55): return 3
        case (-80)..<(-67): return 2
        default: return 1
        }
    }

    var body: some View {
        HStack(alignment: .bottom, spacing: 2) {
            ForEach(1...4, id: \.self) { bar in
                RoundedRectangle(cornerRadius: 1)
                    .fill(bar <= strength ? Color.accentColor : Color.secondary.opacity(0.25))
                    .frame(width: 3, height: CGFloat(bar) * 4)
            }
        }
        .accessibilityLabel("Signal \(strength) of 4")
    }
}
