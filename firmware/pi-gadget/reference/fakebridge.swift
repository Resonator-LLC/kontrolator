// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
// PROVES: that a central can discover, subscribe, probe and send frames over the
// kontrolator GATT contract — a reference peripheral for anyone implementing the
// Pi side, and a way to exercise an iOS client with no Pi on the desk.
// DOES NOT: drive any USB HID, enforce the C.3 held-state timeout, or pair. Frames
// are decoded and printed only. It is a protocol mirror, not a bridge.
// NOTE: this peripheral was never successfully discovered from an iPhone; the Pi
// was. Treat it as a contract reference, not as known-good radio behaviour.
// A kontrolator bridge, served from this Mac over BLE.
//
// It implements the GATT contract from docs/ble-protocol.md §GATT + Addendum C/C.1
// so the iOS client's Bluetooth path can be proven — discovery, subscription,
// GET_INFO, frame delivery — without waiting for the Pi. It drives no USB HID:
// frames are decoded and printed, not injected.
//
//   swift fakebridge.swift [--no-target]
//
// --no-target reports target-connected = 0, to exercise the "input is going
// nowhere" warning.

import CoreBluetooth
import Foundation

let serviceUUID = CBUUID(string: "4b564d00-6b76-6d5f-6b6e-74726c723031")
let framesUUID = CBUUID(string: "4b564d01-6b76-6d5f-6b6e-74726c723031")
let statusUUID = CBUUID(string: "4b564d02-6b76-6d5f-6b6e-74726c723031")
let responsesUUID = CBUUID(string: "4b564d03-6b76-6d5f-6b6e-74726c723031")

let targetConnected = !CommandLine.arguments.contains("--no-target")

func hex(_ bytes: [UInt8]) -> String {
    bytes.map { String(format: "%02X", $0) }.joined(separator: " ")
}

/// Mirrors the client's parser: validate header + checksum, resync on garbage.
struct FrameParser {
    private var buffer: [UInt8] = []

    mutating func consume(_ bytes: [UInt8]) -> [(command: UInt8, data: [UInt8], raw: [UInt8])] {
        buffer.append(contentsOf: bytes)
        var frames: [(UInt8, [UInt8], [UInt8])] = []

        while true {
            guard let start = buffer.indices.dropLast().first(where: {
                buffer[$0] == 0x57 && buffer[$0 + 1] == 0xAB
            }) else {
                buffer = buffer.last == 0x57 ? [0x57] : []
                break
            }
            if start > 0 { buffer.removeFirst(start) }
            guard buffer.count >= 5 else { break }
            let total = 5 + Int(buffer[4]) + 1
            guard buffer.count >= total else { break }

            let candidate = Array(buffer.prefix(total))
            let sum = candidate.dropLast().reduce(UInt8(0)) { $0 &+ $1 }
            if candidate[total - 1] == sum {
                frames.append((candidate[3], Array(candidate[5..<(total - 1)]), candidate))
                buffer.removeFirst(total)
            } else {
                print("  ! bad checksum, resyncing: \(hex(candidate))")
                buffer.removeFirst(2)
            }
        }
        return frames
    }
}

final class Bridge: NSObject, CBPeripheralManagerDelegate {

    private var manager: CBPeripheralManager!
    private var responses: CBMutableCharacteristic!
    private var status: CBMutableCharacteristic!
    private var parser = FrameParser()
    private var frameCount = 0

    override init() {
        super.init()
        manager = CBPeripheralManager(delegate: self, queue: nil)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard peripheral.state == .poweredOn else {
            print("radio: state \(peripheral.state.rawValue) — cannot advertise")
            return
        }

        let frames = CBMutableCharacteristic(
            type: framesUUID,
            properties: [.writeWithoutResponse, .write],
            value: nil,
            permissions: [.writeable]
        )
        responses = CBMutableCharacteristic(
            type: responsesUUID,
            properties: [.notify],
            value: nil,
            permissions: [.readable]
        )
        status = CBMutableCharacteristic(
            type: statusUUID,
            properties: [.read, .notify],
            value: nil,
            permissions: [.readable]
        )

        let service = CBMutableService(type: serviceUUID, primary: true)
        service.characteristics = [frames, responses, status]
        manager.add(service)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            print("failed to add service: \(error.localizedDescription)")
            return
        }
        // The service UUID must be IN the advertisement: the client scan-filters on it.
        manager.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [serviceUUID],
            CBAdvertisementDataLocalNameKey: "kontrolator-mac",
        ])
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let error {
            print("advertising failed: \(error.localizedDescription)")
        } else {
            print("advertising as 'kontrolator-mac', target-connected = \(targetConnected ? 1 : 0)")
            print("waiting for a central…")
        }
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didSubscribeTo characteristic: CBCharacteristic
    ) {
        let which = characteristic.uuid == responsesUUID ? "responses" : "status"
        print("central subscribed to \(which) (max write \(central.maximumUpdateValueLength))")
        if characteristic.uuid == statusUUID {
            // Bit 0 = target link up.
            let byte: UInt8 = targetConnected ? 0x01 : 0x00
            manager.updateValue(Data([byte]), for: status, onSubscribedCentrals: nil)
        }
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        print("central unsubscribed — a real bridge MUST release all here (Addendum C.1 item 9)")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        if request.characteristic.uuid == statusUUID {
            request.value = Data([targetConnected ? 0x01 : 0x00])
            manager.respond(to: request, withResult: .success)
        } else {
            manager.respond(to: request, withResult: .readNotPermitted)
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests {
            guard let value = request.value else { continue }
            print("write \(value.count)B: \(hex([UInt8](value)))")
            for frame in parser.consume([UInt8](value)) {
                frameCount += 1
                describe(frame)
            }
        }
        if let first = requests.first, first.characteristic.properties.contains(.write) {
            manager.respond(to: first, withResult: .success)
        }
    }

    private func describe(_ frame: (command: UInt8, data: [UInt8], raw: [UInt8])) {
        switch frame.command {
        case 0x01:
            print("  #\(frameCount) GET_INFO → answering on responses")
            answerGetInfo()
        case 0x02:
            let mods = frame.data[0]
            let keys = frame.data[2...].filter { $0 != 0 }
            print("  #\(frameCount) KEYBOARD mods 0x\(String(format: "%02X", mods)) keys \(keys.map { String(format: "0x%02X", $0) })")
        case 0x04:
            let x = Int(frame.data[2]) | Int(frame.data[3]) << 8
            let y = Int(frame.data[4]) | Int(frame.data[5]) << 8
            print("  #\(frameCount) MOUSE_ABS x=\(x) y=\(y)")
        case 0x05:
            let dx = Int8(bitPattern: frame.data[2])
            let dy = Int8(bitPattern: frame.data[3])
            let wheel = Int8(bitPattern: frame.data[4])
            print("  #\(frameCount) MOUSE_REL buttons 0x\(String(format: "%02X", frame.data[1])) dx=\(dx) dy=\(dy) wheel=\(wheel)")
        case 0x0F:
            print("  #\(frameCount) RESET — release all")
        default:
            print("  #\(frameCount) unknown cmd 0x\(String(format: "%02X", frame.command))")
        }
    }

    private func answerGetInfo() {
        // Byte-identical to what gadgetd answers over TCP: version 0x30, LEN 8.
        var reply: [UInt8] = [0x57, 0xAB, 0x00, 0x81, 0x08, 0x30, targetConnected ? 1 : 0,
                              0, 0, 0, 0, 0, 0]
        reply.append(reply.reduce(UInt8(0)) { $0 &+ $1 })
        let sent = manager.updateValue(Data(reply), for: responses, onSubscribedCentrals: nil)
        print("  → \(hex(reply)) \(sent ? "" : "(queued)")")
    }
}

// Unbuffered: this thing is watched through a log file, and a buffered log that
// only flushes at exit is useless for watching a live connection.
setvbuf(stdout, nil, _IONBF, 0)

let bridge = Bridge()
RunLoop.main.run()
