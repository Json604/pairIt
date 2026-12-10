import Foundation
import CoreBluetooth
import Network

/// BLE L2CAP Connection-Oriented Channel client for iOS 17+ matching `mac/BluetoothServer.swift`.
/// Discovers the paired Mac by its 16-byte SHA-256 certificate pin prefix, opens `CBL2CAPChannel`
/// without requiring OS Bluetooth Settings pairing, and exposes an ephemeral `127.0.0.1` port so
/// `NWConnection` runs pinned TLS 1.3 identically to Wi-Fi.
final class BluetoothRelayClient: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, StreamDelegate {
    static let serviceUUID = CBUUID(string: "9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B210")
    static let endpointCharacteristicUUID = CBUUID(string: "9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B211")

    private let cbQueue = DispatchQueue(label: "pairit.ios.bluetooth.central", qos: .userInitiated)
    private let expectedPinPrefix: Data
    private let expectedAdvName: String
    private var central: CBCentralManager?
    private var connectedPeripheral: CBPeripheral?
    private var channel: CBL2CAPChannel?
    private var input: InputStream?
    private var output: OutputStream?
    private var listener: NWListener?
    private var localConnection: NWConnection?
    private var outgoing = Data()
    private var readingLocal = false
    private var closed = false
    private var completion: ((UInt16?) -> Void)?
    private var timeoutTimer: DispatchSourceTimer?
    private let streamRunLoop = BluetoothClientRunLoop.shared
    var onRSSI: ((Int) -> Void)?

    init(expectedPin: String) {
        let lower = expectedPin.lowercased()
        self.expectedPinPrefix = Self.hexBytes(String(lower.prefix(32)))
        self.expectedAdvName = "pairit-" + String(lower.prefix(8))
        super.init()
    }

    func readRSSI() {
        cbQueue.async { [weak self] in
            guard let self, !self.closed, let peripheral = self.connectedPeripheral, peripheral.state == .connected else { return }
            peripheral.readRSSI()
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        guard !closed, error == nil else { return }
        let value = RSSI.intValue
        if value < 0 && value > -115 {
            onRSSI?(value)
        }
    }

    /// Brief one-shot BLE advertisement RSSI probe for Auto mode Wi-Fi -> Bluetooth roaming.
    static func probeSignal(expectedPin: String, timeoutSeconds: Double = 1.2, completion: @escaping (Int?) -> Void) {
        let probe = BluetoothSignalProbe(expectedPin: expectedPin)
        probe.start(timeoutSeconds: timeoutSeconds, completion: completion)
    }

    func openLoopbackPort(timeoutSeconds: Double = 3.5, completion: @escaping (UInt16?) -> Void) {
        cbQueue.async { [self] in
            guard !closed, central == nil else { completion(nil); return }
            self.completion = completion
            let timer = DispatchSource.makeTimerSource(queue: cbQueue)
            timer.schedule(deadline: .now() + timeoutSeconds)
            timer.setEventHandler { [weak self] in self?.failAndClose() }
            timeoutTimer = timer
            timer.resume()
            central = CBCentralManager(delegate: self, queue: cbQueue, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard !closed, central === self.central else { return }
        switch central.state {
        case .poweredOn:
            central.scanForPeripherals(withServices: [Self.serviceUUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        case .poweredOff, .unauthorized, .unsupported:
            failAndClose()
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard !closed, connectedPeripheral == nil else { return }
        if let advName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)?.lowercased(),
           advName.hasPrefix("pairit-"), advName.count >= 15, advName != expectedAdvName {
            return
        }
        central.stopScan()
        connectedPeripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard !closed, peripheral === connectedPeripheral else { return }
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        failAndClose()
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        close()
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard !closed, error == nil,
              let service = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            failAndClose(); return
        }
        peripheral.discoverCharacteristics([Self.endpointCharacteristicUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard !closed, error == nil,
              let ch = service.characteristics?.first(where: { $0.uuid == Self.endpointCharacteristicUUID }) else {
            failAndClose(); return
        }
        peripheral.readValue(for: ch)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard !closed, error == nil, let value = characteristic.value, value.count >= 2 + expectedPinPrefix.count else {
            failAndClose(); return
        }
        let pinSlice = value.subdata(in: 2..<(2 + expectedPinPrefix.count))
        guard pinSlice == expectedPinPrefix else {
            failAndClose(); return
        }
        let psm = value.withUnsafeBytes { UInt16(littleEndian: $0.loadUnaligned(fromByteOffset: 0, as: UInt16.self)) }
        guard psm > 0 else { failAndClose(); return }
        peripheral.openL2CAPChannel(CBL2CAPPSM(psm))
    }

    func peripheral(_ peripheral: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard !closed, error == nil, let channel else { failAndClose(); return }
        self.channel = channel
        startLocalBridge(for: channel)
    }

    private func startLocalBridge(for l2cap: CBL2CAPChannel) {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcp)
        params.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else { failAndClose(); return }
        listener = nwListener
        nwListener.newConnectionHandler = { [weak self] conn in
            guard let self else { conn.cancel(); return }
            self.cbQueue.async {
                guard !self.closed, self.localConnection == nil else { conn.cancel(); return }
                self.localConnection = conn
                self.listener?.cancel()
                self.listener = nil
                self.attachStreams(l2cap: l2cap, connection: conn)
            }
        }
        nwListener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            if case .ready = state, let port = nwListener.port?.rawValue {
                self.timeoutTimer?.cancel(); self.timeoutTimer = nil
                let cb = self.completion; self.completion = nil
                cb?(port)
            } else if case .failed = state {
                self.failAndClose()
            }
        }
        nwListener.start(queue: cbQueue)
    }

    private func attachStreams(l2cap: CBL2CAPChannel, connection: NWConnection) {
        streamRunLoop.perform { [self] in
            guard !closed else { connection.cancel(); return }
            let inStream = l2cap.inputStream!
            let outStream = l2cap.outputStream!
            input = inStream
            output = outStream
            inStream.delegate = self
            outStream.delegate = self
            inStream.schedule(in: streamRunLoop.runLoop, forMode: .common)
            outStream.schedule(in: streamRunLoop.runLoop, forMode: .common)
            inStream.open()
            outStream.open()
            connection.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                self.streamRunLoop.perform {
                    if case .ready = state {
                        self.pumpLocalToRadio()
                        self.readFromRadio()
                    } else if case .failed = state {
                        self.close()
                    } else if case .cancelled = state {
                        self.close()
                    }
                }
            }
            connection.start(queue: cbQueue)
        }
    }

    func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        autoreleasepool {
            guard !closed else { return }
            if eventCode.contains(.errorOccurred) || eventCode.contains(.endEncountered) {
                close(); return
            }
            if aStream === input && eventCode.contains(.hasBytesAvailable) {
                readFromRadio()
            }
            if aStream === output && eventCode.contains(.hasSpaceAvailable) {
                flushToRadio()
            }
        }
    }

    private func readFromRadio() {
        guard !closed, let input, let conn = localConnection, conn.state == .ready else { return }
        var buf = [UInt8](repeating: 0, count: 8192)
        while input.hasBytesAvailable {
            let n = input.read(&buf, maxLength: buf.count)
            if n > 0 {
                let chunk = Data(bytes: buf, count: n)
                conn.send(content: chunk, isComplete: false, completion: .contentProcessed { [weak self] err in
                    if err != nil { self?.close() }
                })
            } else if n < 0 {
                close(); return
            } else { break }
        }
    }

    private func pumpLocalToRadio() {
        guard !closed, !readingLocal, outgoing.count < 65_536, let conn = localConnection else { return }
        readingLocal = true
        conn.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, complete, err in
            guard let self else { return }
            self.streamRunLoop.perform {
                guard !self.closed else { return }
                self.readingLocal = false
                if err != nil { self.close(); return }
                if let data, !data.isEmpty {
                    self.outgoing.append(data)
                    self.flushToRadio()
                }
                if complete {
                    if self.outgoing.isEmpty { self.close() }
                    return
                }
                self.pumpLocalToRadio()
            }
        }
    }

    private func flushToRadio() {
        guard !closed, let output else { return }
        while output.hasSpaceAvailable && !outgoing.isEmpty {
            let written = outgoing.withUnsafeBytes { raw -> Int in
                guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                return output.write(base, maxLength: outgoing.count)
            }
            if written > 0 { outgoing.consumePrefix(written) }
            else if written < 0 { close(); return }
            else { break }
        }
        if !readingLocal && outgoing.count < 32_768 && localConnection?.state == .ready {
            pumpLocalToRadio()
        }
    }

    private func failAndClose() {
        let cb = completion
        completion = nil
        close()
        cb?(nil)
    }

    func close() {
        cbQueue.async {
            guard !self.closed else { return }
            self.closed = true
            self.timeoutTimer?.cancel(); self.timeoutTimer = nil
            let cb = self.completion; self.completion = nil; cb?(nil)
            self.listener?.cancel(); self.listener = nil
            self.localConnection?.cancel(); self.localConnection = nil
            if let central = self.central {
                central.stopScan()
                if let p = self.connectedPeripheral {
                    central.cancelPeripheralConnection(p)
                }
            }
            self.connectedPeripheral = nil
            self.central = nil
            self.streamRunLoop.perform {
                if let inStream = self.input {
                    inStream.delegate = nil
                    inStream.remove(from: self.streamRunLoop.runLoop, forMode: .common)
                    inStream.close()
                }
                if let outStream = self.output {
                    outStream.delegate = nil
                    outStream.remove(from: self.streamRunLoop.runLoop, forMode: .common)
                    outStream.close()
                }
                self.input = nil
                self.output = nil
                self.channel = nil
                self.outgoing = Data()
            }
        }
    }

    private static func hexBytes(_ hex: String) -> Data {
        var data = Data(capacity: hex.count / 2)
        var idx = hex.startIndex
        while idx < hex.endIndex {
            let next = hex.index(idx, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
            if next > idx, let b = UInt8(hex[idx..<next], radix: 16) { data.append(b) }
            idx = next
        }
        return data
    }
}

private final class BluetoothSignalProbe: NSObject, CBCentralManagerDelegate {
    private let queue = DispatchQueue(label: "pairit.ios.bluetooth.probe", qos: .utility)
    private let expectedAdvName: String
    private var central: CBCentralManager?
    private var timer: DispatchSourceTimer?
    private var completion: ((Int?) -> Void)?
    private var bestRssi: Int?
    private var retainedSelf: BluetoothSignalProbe?

    init(expectedPin: String) {
        self.expectedAdvName = "pairit-" + String(expectedPin.lowercased().prefix(8))
        super.init()
    }

    func start(timeoutSeconds: Double, completion: @escaping (Int?) -> Void) {
        queue.async { [self] in
            self.retainedSelf = self
            self.completion = completion
            let t = DispatchSource.makeTimerSource(queue: queue)
            t.schedule(deadline: .now() + max(0.4, min(2.0, timeoutSeconds)))
            t.setEventHandler { [weak self] in self?.finish() }
            self.timer = t
            t.resume()
            self.central = CBCentralManager(delegate: self, queue: queue, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central === self.central else { return }
        switch central.state {
        case .poweredOn:
            central.scanForPeripherals(withServices: [BluetoothRelayClient.serviceUUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        case .poweredOff, .unauthorized, .unsupported:
            finish()
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard central === self.central else { return }
        let value = RSSI.intValue
        guard value < 0 && value > -115 else { return }
        guard let advName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              advName == expectedAdvName else { return }
        if bestRssi == nil || value > bestRssi! {
            bestRssi = value
        }
        finish()
    }

    private func finish() {
        guard let cb = completion else { return }
        completion = nil
        timer?.setEventHandler {}
        timer?.cancel()
        timer = nil
        central?.stopScan()
        central?.delegate = nil
        central = nil
        let result = bestRssi
        retainedSelf = nil
        cb(result)
    }
}

private final class BluetoothClientRunLoop {
    static let shared = BluetoothClientRunLoop()
    private let ready = DispatchSemaphore(value: 0)
    private(set) var runLoop: RunLoop!

    private init() {
        let worker = Thread { [weak self] in
            let current = RunLoop.current
            self?.runLoop = current
            current.add(NSMachPort(), forMode: .common)
            self?.ready.signal()
            while !Thread.current.isCancelled {
                autoreleasepool { _ = current.run(mode: .default, before: .distantFuture) }
            }
        }
        worker.name = "pairit.ios.bluetooth.streams"
        worker.qualityOfService = .userInteractive
        worker.start()
        ready.wait()
    }

    func perform(_ block: @escaping () -> Void) {
        guard let rl = runLoop else { return }
        CFRunLoopPerformBlock(rl.getCFRunLoop(), CFRunLoopMode.commonModes.rawValue) {
            autoreleasepool { block() }
        }
        CFRunLoopWakeUp(rl.getCFRunLoop())
    }
}
