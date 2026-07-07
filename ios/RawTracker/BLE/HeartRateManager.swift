import Foundation
import CoreBluetooth
import os.log

/// Connects to any standard Bluetooth SIG Heart Rate Profile strap
/// (Polar H10/H9, Garmin HRM-Pro, Wahoo TICKR, ...) — iOS port of
/// Android's `ble/HeartRateManager.kt`.
///
/// Profile details:
///   Heart Rate Service          0x180D
///   Heart Rate Measurement char 0x2A37  (NOTIFY)
///
/// Flags byte of 0x2A37 (bit 0): 0 = HR is uint8, 1 = HR is uint16 LE.
///
/// Auto-reconnects if the strap drops (sweat, range, battery flicker).
/// The CBCentralManager is created lazily on the first scanAndConnect() so
/// the Bluetooth permission dialog doesn't appear at app launch.
final class HeartRateManager: NSObject {

    enum ConnectionState {
        case disconnected
        case scanning
        case connecting(String?)
        case connected(String?)
    }

    /// Called on every heart-rate or connection change (any thread).
    var onStateChange: ((_ bpm: Int?, _ connection: ConnectionState) -> Void)?

    private static let log = Logger(subsystem: "com.example.rawtracker", category: "HeartRate")
    private static let hrServiceUUID = CBUUID(string: "180D")
    private static let hrMeasurementUUID = CBUUID(string: "2A37")
    private static let scanTimeoutS: TimeInterval = 30
    private static let reconnectDelayS: TimeInterval = 2

    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var shouldReconnect = false
    private var scanning = false
    private var scanRequested = false
    private var scanTimeoutWork: DispatchWorkItem?

    private var bpm: Int? {
        didSet { emit() }
    }
    private var connection: ConnectionState = .disconnected {
        didSet { emit() }
    }

    private func emit() {
        onStateChange?(bpm, connection)
    }

    // MARK: - scan

    /// Scan for the first advertising HR strap and connect to it.
    func scanAndConnect() {
        shouldReconnect = true
        if central == nil {
            // Triggers the Bluetooth permission prompt; scanning starts once
            // the central reports .poweredOn in centralManagerDidUpdateState.
            scanRequested = true
            central = CBCentralManager(delegate: self, queue: .main)
            return
        }
        startScan()
    }

    private func startScan() {
        guard let central, central.state == .poweredOn, !scanning else { return }
        scanning = true
        connection = .scanning
        central.scanForPeripherals(withServices: [Self.hrServiceUUID])

        let work = DispatchWorkItem { [weak self] in
            self?.stopScan(timedOut: true)
        }
        scanTimeoutWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.scanTimeoutS, execute: work)
    }

    private func stopScan(timedOut: Bool) {
        guard scanning else { return }
        scanning = false
        scanTimeoutWork?.cancel()
        scanTimeoutWork = nil
        central?.stopScan()
        if timedOut { connection = .disconnected }
    }

    // MARK: - teardown

    func disconnect() {
        shouldReconnect = false
        stopScan(timedOut: false)
        if let peripheral, let central {
            central.cancelPeripheralConnection(peripheral)
        }
        peripheral = nil
        bpm = nil
        connection = .disconnected
    }

    // MARK: - parsing

    /// Heart Rate Measurement parsing (Bluetooth SIG spec) — identical to
    /// the Android implementation.
    private func parseHeartRate(_ value: Data) {
        guard !value.isEmpty else { return }
        let flags = Int(value[0])
        let parsed: Int?
        if flags & 0x01 == 0 {
            parsed = value.count >= 2 ? Int(value[1]) : nil
        } else {
            parsed = value.count >= 3 ? Int(value[1]) | (Int(value[2]) << 8) : nil
        }
        if let parsed, (25...250).contains(parsed) {
            bpm = parsed
        }
    }
}

// MARK: - CBCentralManagerDelegate

extension HeartRateManager: CBCentralManagerDelegate {

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            if scanRequested {
                scanRequested = false
                startScan()
            }
        case .poweredOff, .unauthorized, .unsupported:
            scanning = false
            bpm = nil
            connection = .disconnected
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager,
                        didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any],
                        rssi RSSI: NSNumber) {
        Self.log.info("Found HRM: \(peripheral.name ?? peripheral.identifier.uuidString)")
        stopScan(timedOut: false)
        self.peripheral = peripheral
        peripheral.delegate = self
        connection = .connecting(peripheral.name)
        central.connect(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Self.log.info("Connected, discovering services")
        peripheral.discoverServices([Self.hrServiceUUID])
    }

    func centralManager(_ central: CBCentralManager,
                        didFailToConnect peripheral: CBPeripheral, error: Error?) {
        handleDrop(central: central, peripheral: peripheral)
    }

    func centralManager(_ central: CBCentralManager,
                        didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Self.log.warning("HRM disconnected (\(error?.localizedDescription ?? "clean"))")
        handleDrop(central: central, peripheral: peripheral)
    }

    private func handleDrop(central: CBCentralManager, peripheral: CBPeripheral) {
        bpm = nil
        guard shouldReconnect, self.peripheral != nil else {
            connection = .disconnected
            return
        }
        connection = .connecting(peripheral.name)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.reconnectDelayS) { [weak self] in
            guard let self, self.shouldReconnect, let p = self.peripheral else { return }
            central.connect(p)
        }
    }
}

// MARK: - CBPeripheralDelegate

extension HeartRateManager: CBPeripheralDelegate {

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil,
              let service = peripheral.services?.first(where: { $0.uuid == Self.hrServiceUUID }) else {
            Self.log.error("HR service not found — not a standard strap?")
            disconnect()
            return
        }
        peripheral.discoverCharacteristics([Self.hrMeasurementUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral,
                    didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil,
              let characteristic = service.characteristics?.first(where: { $0.uuid == Self.hrMeasurementUUID }) else {
            Self.log.error("HR characteristic not found")
            disconnect()
            return
        }
        peripheral.setNotifyValue(true, for: characteristic)
    }

    func peripheral(_ peripheral: CBPeripheral,
                    didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        if error == nil, characteristic.uuid == Self.hrMeasurementUUID {
            connection = .connected(peripheral.name)
            Self.log.info("HR notifications enabled")
        }
    }

    func peripheral(_ peripheral: CBPeripheral,
                    didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.uuid == Self.hrMeasurementUUID,
              let value = characteristic.value else { return }
        parseHeartRate(value)
    }
}
