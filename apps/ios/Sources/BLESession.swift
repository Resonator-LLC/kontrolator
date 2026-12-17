//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  BLESession.swift
//
//  CoreBluetooth behind a protocol. CBCentralManager cannot be meaningfully faked,
//  so the radio lives behind `BLESession` and BLEClient's state machine is tested
//  against a mock — the simulator has no BLE at all, and "we shipped it untested
//  because the hardware was not on the desk" is not an option.
//
//  GATT contract: docs/ble-protocol.md §GATT + Addendum C.
//    service   4b564d00-…  advertised, scan-filtered on
//    frames    4b564d01-…  write-without-response, phone → bridge
//    status    4b564d02-…  read/notify, the status bitfield
//    responses 4b564d03-…  notify, GET_INFO replies byte-identical to TCP
//
//  The session reports `didConnect` only once the notify subscriptions are live,
//  so a probe can never be written before there is anywhere for the answer to land.

import CoreBluetooth
import Foundation
import OSLog

public enum BLEUUID {
    public static let service = CBUUID(string: "4b564d00-6b76-6d5f-6b6e-74726c723031")
    public static let frames = CBUUID(string: "4b564d01-6b76-6d5f-6b6e-74726c723031")
    public static let status = CBUUID(string: "4b564d02-6b76-6d5f-6b6e-74726c723031")
    public static let responses = CBUUID(string: "4b564d03-6b76-6d5f-6b6e-74726c723031")
}

/// A bridge seen while scanning.
public struct DiscoveredBridge: Identifiable, Equatable, Sendable {
    public let id: UUID
    public let name: String
    /// dBm; closer to zero is nearer. Refreshed on every advertisement.
    public var rssi: Int

    public init(id: UUID, name: String, rssi: Int) {
        self.id = id
        self.name = name
        self.rssi = rssi
    }
}

/// Why the radio is unusable, in words the operator can act on.
public enum BLEAvailability: Equatable, Sendable {
    case unknown
    case ready
    case poweredOff
    case unauthorized
    case unsupported

    public var problem: String? {
        switch self {
        case .unknown, .ready: return nil
        case .poweredOff: return "Bluetooth is off. Turn it on in Control Centre."
        case .unauthorized: return "kontrolator is not allowed to use Bluetooth. Enable it in Settings."
        case .unsupported: return "This device has no Bluetooth LE."
        }
    }
}

@MainActor
public protocol BLESessionDelegate: AnyObject {
    func session(_ session: any BLESession, availabilityChanged availability: BLEAvailability)
    func session(_ session: any BLESession, didDiscover bridge: DiscoveredBridge)
    /// Connected, service and characteristics discovered, notifications subscribed.
    func sessionDidConnect(_ session: any BLESession)
    func session(_ session: any BLESession, didFailWith reason: String)
    func session(_ session: any BLESession, didDisconnectWith reason: String?)
    /// Bytes from the responses characteristic (GET_INFO replies).
    func session(_ session: any BLESession, didReceiveResponse bytes: [UInt8])
    /// The status bitfield (docs/ble-protocol.md §Status characteristic).
    func session(_ session: any BLESession, didReceiveStatus byte: UInt8)
    /// Write-without-response has drained; more can be queued.
    func sessionIsReadyToSend(_ session: any BLESession)
}

@MainActor
public protocol BLESession: AnyObject {
    var delegate: (any BLESessionDelegate)? { get set }
    var availability: BLEAvailability { get }
    /// Largest single write-without-response payload (ATT_MTU − 3).
    var maximumWriteLength: Int { get }
    var canSendWithoutResponse: Bool { get }

    func startScan()
    func stopScan()
    func connect(to id: UUID)
    func disconnect()
    /// One write-without-response to the frames characteristic.
    func write(_ data: Data)
}

// MARK: - The real radio

@MainActor
public final class CoreBluetoothSession: NSObject, BLESession {

    public weak var delegate: (any BLESessionDelegate)?
    public private(set) var availability: BLEAvailability = .unknown

    private static let log = Logger(subsystem: "net.rahar.kontrolator", category: "ble-session")

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var framesCharacteristic: CBCharacteristic?
    /// Notifications we are still waiting to come up before declaring connected.
    private var pendingSubscriptions: Set<CBUUID> = []

    public var maximumWriteLength: Int {
        peripheral?.maximumWriteValueLength(for: .withoutResponse) ?? 20
    }

    public var canSendWithoutResponse: Bool {
        peripheral?.canSendWriteWithoutResponse ?? false
    }

    public override init() {
        super.init()
        // No CBCentralManagerOptionShowPowerAlertKey: a surprise system alert over
        // the Control screen is exactly what we spent milestone 4 avoiding.
        central = CBCentralManager(delegate: self, queue: .main, options: [:])
    }

    public func startScan() {
        guard central.state == .poweredOn else { return }
        // Filter on the service so we never enumerate the neighbourhood's earbuds.
        central.scanForPeripherals(
            withServices: [BLEUUID.service],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
    }

    public func stopScan() {
        guard central.state == .poweredOn else { return }
        central.stopScan()
    }

    public func connect(to id: UUID) {
        Self.log.notice("session.connect: retrieving \(id.uuidString, privacy: .public)")
        guard let found = central.retrievePeripherals(withIdentifiers: [id]).first else {
            delegate?.session(self, didFailWith: "That bridge is no longer in range")
            return
        }
        stopScan()
        peripheral = found
        found.delegate = self
        central.connect(found, options: nil)
    }

    public func disconnect() {
        guard let peripheral else { return }
        central.cancelPeripheralConnection(peripheral)
        self.peripheral = nil
        framesCharacteristic = nil
        pendingSubscriptions.removeAll()
    }

    public func write(_ data: Data) {
        guard let peripheral, let characteristic = framesCharacteristic else { return }
        peripheral.writeValue(data, for: characteristic, type: .withoutResponse)
    }
}

// The central is created with `queue: .main`, so every callback below already
// arrives on the main actor; @preconcurrency states that to the compiler rather
// than hopping and losing ordering.
extension CoreBluetoothSession: @preconcurrency CBCentralManagerDelegate {

    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        availability = switch central.state {
        case .poweredOn: .ready
        case .poweredOff: .poweredOff
        case .unauthorized: .unauthorized
        case .unsupported: .unsupported
        default: .unknown
        }
        delegate?.session(self, availabilityChanged: availability)
    }

    public func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? peripheral.name
            ?? "kontrolator"
        delegate?.session(self, didDiscover: DiscoveredBridge(
            id: peripheral.identifier,
            name: name,
            rssi: RSSI.intValue
        ))
    }

    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Self.log.notice("didConnect → discovering services")
        peripheral.discoverServices([BLEUUID.service])
    }

    public func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        delegate?.session(self, didFailWith: error?.localizedDescription ?? "Could not connect to the bridge")
    }

    public func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        self.peripheral = nil
        framesCharacteristic = nil
        pendingSubscriptions.removeAll()
        delegate?.session(self, didDisconnectWith: error?.localizedDescription)
    }
}

extension CoreBluetoothSession: @preconcurrency CBPeripheralDelegate {

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error {
            return delegate?.session(self, didFailWith: error.localizedDescription) ?? ()
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == BLEUUID.service }) else {
            return delegate?.session(self, didFailWith: "That device does not serve the kontrolator control service") ?? ()
        }
        peripheral.discoverCharacteristics(
            [BLEUUID.frames, BLEUUID.status, BLEUUID.responses],
            for: service
        )
    }

    public func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        if let error {
            return delegate?.session(self, didFailWith: error.localizedDescription) ?? ()
        }
        let characteristics = service.characteristics ?? []

        guard let frames = characteristics.first(where: { $0.uuid == BLEUUID.frames }) else {
            return delegate?.session(self, didFailWith: "The bridge has no frames characteristic") ?? ()
        }
        framesCharacteristic = frames

        guard let responses = characteristics.first(where: { $0.uuid == BLEUUID.responses }) else {
            // Without responses there is no way to answer GET_INFO, and a link we
            // cannot prove is a link we will not use.
            return delegate?.session(self, didFailWith: "The bridge has no responses characteristic — it predates Addendum C") ?? ()
        }

        // Subscribe BEFORE anyone can probe: didConnect is withheld until these land.
        pendingSubscriptions = [BLEUUID.responses]
        peripheral.setNotifyValue(true, for: responses)

        if let status = characteristics.first(where: { $0.uuid == BLEUUID.status }) {
            pendingSubscriptions.insert(BLEUUID.status)
            peripheral.setNotifyValue(true, for: status)
        }
    }

    public func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            return delegate?.session(self, didFailWith: error.localizedDescription) ?? ()
        }
        pendingSubscriptions.remove(characteristic.uuid)
        if pendingSubscriptions.isEmpty {
            delegate?.sessionDidConnect(self)
        }
    }

    public func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard error == nil, let value = characteristic.value else { return }
        switch characteristic.uuid {
        case BLEUUID.responses:
            delegate?.session(self, didReceiveResponse: [UInt8](value))
        case BLEUUID.status:
            if let byte = value.first {
                delegate?.session(self, didReceiveStatus: byte)
            }
        default:
            break
        }
    }

    public func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        delegate?.sessionIsReadyToSend(self)
    }
}
