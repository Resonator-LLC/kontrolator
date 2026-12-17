// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
// PROVES: whether anything within range is advertising the kontrolator control
// service, from a Mac, without needing the phone in hand.
// DOES NOT: connect, read, or verify the GATT table behind the advertisement — a
// hit here means "something advertises the UUID", nothing more.
// NOTE: a Mac cannot discover its own advertisement, so this cannot witness a
// peripheral running on the same machine.
// Is any kontrolator bridge advertising the control service?
// Answers from this Mac, so we do not need the phone in hand to know.
//   swift scan.swift [seconds]

import CoreBluetooth
import Foundation

let serviceUUID = CBUUID(string: "4b564d00-6b76-6d5f-6b6e-74726c723031")
let duration = CommandLine.arguments.count > 1 ? Double(CommandLine.arguments[1]) ?? 15 : 15

final class Scanner: NSObject, CBCentralManagerDelegate {
    private var central: CBCentralManager!
    private(set) var seen: [UUID: String] = [:]

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            print("radio: on — scanning for the kontrolator control service…")
            central.scanForPeripherals(withServices: [serviceUUID])
        case .poweredOff:
            print("radio: OFF")
        case .unauthorized:
            print("radio: UNAUTHORIZED — grant this terminal Bluetooth access in System Settings › Privacy & Security › Bluetooth")
        case .unsupported:
            print("radio: unsupported")
        default:
            print("radio: state \(central.state.rawValue)")
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? peripheral.name ?? "(no local name)"
        if seen[peripheral.identifier] == nil {
            print("FOUND  \(name)  rssi \(RSSI) dBm  id \(peripheral.identifier)")
        }
        seen[peripheral.identifier] = name
    }
}

let scanner = Scanner()
RunLoop.main.run(until: Date().addingTimeInterval(duration))

if scanner.seen.isEmpty {
    print("RESULT: no bridge advertising \(serviceUUID.uuidString)")
    exit(1)
} else {
    print("RESULT: \(scanner.seen.count) bridge(s) advertising")
    exit(0)
}
