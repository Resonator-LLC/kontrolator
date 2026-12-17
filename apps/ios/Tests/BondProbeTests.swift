//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BondProbeTests.swift
//
//  One question, asked from a real iPhone: when a central touches a DISPLAYLESS
//  tentacle's encrypted config characteristics, does iOS pair and bond, or refuse
//  the way macOS did ("Encryption is insufficient", then disconnect)?
//
//  macOS and iOS are different CoreBluetooth implementations, and the product's
//  client is an iPhone, so a macOS result is not evidence about iOS.
//
//  Opt-in — it does nothing unless KONTROLATOR_BOND_PROBE names the tentacle:
//    TEST_RUNNER_KONTROLATOR_BOND_PROBE=kontrolator-4b1c xcodebuild test …
//
//  SIDE EFFECT, deliberately stated: if iOS DOES bond, the phone keeps a pairing
//  with that tentacle afterwards. It appears in Settings › Bluetooth and only the
//  person holding the phone can remove it — an app cannot. That bond is also the
//  answer we are looking for, so it cannot be avoided by testing more carefully.

import CoreBluetooth
import XCTest
@testable import Kontrolator

@MainActor
final class BondProbeTests: XCTestCase {

    func testEncryptedConfigCharacteristicOnADisplaylessTentacle() throws {
        guard let name = ProcessInfo.processInfo.environment["KONTROLATOR_BOND_PROBE"] else {
            throw XCTSkip("set KONTROLATOR_BOND_PROBE=<advertised name> to probe a tentacle")
        }

        let probe = BondProbe(targetName: name)
        probe.start()

        let deadline = Date().addingTimeInterval(45)
        while !probe.isFinished && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }

        let report = probe.report()
        // The transcript IS the deliverable — print it so it survives in the log
        // even when the assertion below is the boring part.
        print("BOND PROBE RESULT for \(name):\n\(report)")

        let attachment = XCTAttachment(string: report)
        attachment.name = "bond-probe"
        attachment.lifetime = .keepAlways
        add(attachment)

        XCTAssertTrue(probe.isFinished, "probe did not reach a verdict inside 45 s:\n\(report)")
    }
}

/// Drives one connection and records every transition verbatim. No interpretation
/// here: the point is to report what iOS did, not what we hoped it would do.
@MainActor
final class BondProbe: NSObject {

    private let targetName: String
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var transcript: [String] = []
    private(set) var isFinished = false

    /// The encrypted config characteristics (Addendum G/G.1).
    private let configRead = CBUUID(string: "4b564d05-6b76-6d5f-6b6e-74726c723031")
    private let configWrite = CBUUID(string: "4b564d06-6b76-6d5f-6b6e-74726c723031")

    init(targetName: String) {
        self.targetName = targetName
        super.init()
    }

    func start() {
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func report() -> String { transcript.joined(separator: "\n") }

    private func log(_ line: String) {
        transcript.append("\(Date().formatted(date: .omitted, time: .standard))  \(line)")
    }

    private func finish(_ verdict: String) {
        log("VERDICT: \(verdict)")
        isFinished = true
        if let peripheral { central.cancelPeripheralConnection(peripheral) }
    }
}

extension BondProbe: @preconcurrency CBCentralManagerDelegate {

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        log("central state: \(central.state.rawValue)")
        guard central.state == .poweredOn else { return }
        central.scanForPeripherals(withServices: [BLEUUID.service], options: nil)
        log("scanning for \(targetName)")
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let advertised = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name ?? "?"
        guard advertised == targetName else { return }
        log("found \(advertised) at \(RSSI) dBm — connecting")
        central.stopScan()
        self.peripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        log("connected — discovering services")
        peripheral.discoverServices([BLEUUID.service])
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        log("DISCONNECTED\(error.map { ": \($0.localizedDescription)" } ?? "")")
        if !isFinished {
            finish("iOS disconnected rather than bonding — same shape as the macOS result")
        }
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        finish("could not connect: \(error?.localizedDescription ?? "unknown")")
    }
}

extension BondProbe: @preconcurrency CBPeripheralDelegate {

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error { return finish("service discovery failed: \(error.localizedDescription)") }
        guard let service = peripheral.services?.first(where: { $0.uuid == BLEUUID.service }) else {
            return finish("control service not present")
        }
        log("service found — discovering config characteristics")
        peripheral.discoverCharacteristics([configRead, configWrite], for: service)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        if let error { return finish("characteristic discovery failed: \(error.localizedDescription)") }
        let found = service.characteristics ?? []
        log("characteristics: \(found.map { "\($0.uuid) props \($0.properties.rawValue)" }.joined(separator: ", "))")

        if let write = found.first(where: { $0.uuid == configWrite }) {
            log("subscribing to 4b564d06 — this is the moment iOS must pair or refuse")
            peripheral.setNotifyValue(true, for: write)
        } else if let read = found.first(where: { $0.uuid == configRead }) {
            log("no 4b564d06; reading 4b564d05 instead")
            peripheral.readValue(for: read)
        } else {
            finish("neither config characteristic is present on this unit")
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            log("subscribe FAILED: \(error.localizedDescription)")
            return finish("iOS refused the encrypted characteristic: \(error.localizedDescription)")
        }
        finish("iOS SUBSCRIBED to the encrypted characteristic — it paired/bonded (check Settings › Bluetooth)")
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            return finish("read refused: \(error.localizedDescription)")
        }
        let bytes = characteristic.value.map { [UInt8]($0).map { String(format: "%02X", $0) }.joined(separator: " ") } ?? "(empty)"
        finish("iOS READ the encrypted characteristic — it paired/bonded. Value: \(bytes)")
    }
}
