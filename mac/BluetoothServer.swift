import Foundation
import CoreBluetooth
import CryptoKit
import Network

/// Direct BLE L2CAP Connection-Oriented Channel gateway for PairIt on macOS.
/// - Publishes an unencrypted L2CAP PSM (`withEncryption: false`) and a readable GATT characteristic
///   containing `[uint16_le psm, 16-byte SHA-256 cert fingerprint prefix]` so phones need ZERO OS
///   Bluetooth Settings pairing; TLS 1.3 + SHA-256 cert pinning + 256-bit token run end-to-end inside
///   each channel via the local `WiFiServer` listener.
/// - Supports multiple simultaneous/overlapping L2CAP channels on a dedicated RunLoop thread so rapid
///   disconnect/reconnect ("connect again") never collides with a stale half-closed channel.
final class BluetoothServer: NSObject, CBPeripheralManagerDelegate {
    static let serviceUUID = CBUUID(string: "9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B210")
    static let endpointCharacteristicUUID = CBUUID(string: "9C9E1D7A-2A8B-4F2D-9C73-6A51E8C4B211")

    private let queue = DispatchQueue(label: "pairit.bluetooth.server", qos: .userInitiated)
    private let tlsPort: UInt16
    private var peripheral: CBPeripheralManager?
    private var endpointCharacteristic: CBMutableCharacteristic?
    private var psm: CBL2CAPPSM = 0
    private var pinHex = ""
    private var tokenHex = ""
    private var pinPrefixBytes = Data()
    private var running = false
    private var serviceAdded = false
    private var needsFreshPeripheral = false
    private var recycling = false
    private var lastRecycleAt: TimeInterval = 0
    private var openedChannelCount: UInt64 = 0
    private var readHealthCheck: DispatchWorkItem?
    private var activeWakeUUID: CBUUID?
    private var wakeTimers: [DispatchWorkItem] = []
    private var watchdog: DispatchSourceTimer?
    private var bridges: [UUID: BluetoothChannelBridge] = [:]
    private let streamThread = BluetoothStreamRunLoop()
    var onStatus: ((String) -> Void)?
    var onReady: ((Bool) -> Void)?

    /// Deterministic, unforgeable 128-bit BLE Service UUID shared between Mac and one paired phone.
    /// Derived via HMAC-SHA256 keyed by the 256-bit pairing token so nobody else can compute it,
    /// and advertised only briefly while the user clicks Connect on the Mac.
    static func wakeServiceUUID(pin: String, token: String, installation: String) -> CBUUID {
        let key = SymmetricKey(data: Data(token.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().utf8))
        let msg = "pairit-wake-v1|\(pin.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())|\(installation.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())"
        var bytes = Array(HMAC<SHA256>.authenticationCode(for: Data(msg.utf8), using: key).prefix(16))
        bytes[6] = (bytes[6] & 0x0F) | 0x40
        bytes[8] = (bytes[8] & 0x3F) | 0x80
        let uuid = UUID(uuid: (
            bytes[0], bytes[1], bytes[2], bytes[3],
            bytes[4], bytes[5], bytes[6], bytes[7],
            bytes[8], bytes[9], bytes[10], bytes[11],
            bytes[12], bytes[13], bytes[14], bytes[15]
        ))
        return CBUUID(nsuuid: uuid)
    }

    init(tlsPort: UInt16 = 5002) {
        self.tlsPort = tlsPort
        super.init()
    }

    func start(pin: String, token: String = "") {
        queue.async {
            guard !self.running else { return }
            self.running = true
            self.pinHex = pin.lowercased()
            self.tokenHex = token.lowercased()
            self.pinPrefixBytes = Self.hexBytes(String(self.pinHex.prefix(32)))
            self.serviceAdded = false
            self.needsFreshPeripheral = false
            self.recycling = false
            self.psm = 0
            self.cancelWakeLocked()
            self.peripheral = CBPeripheralManager(delegate: self, queue: self.queue)
            self.startWatchdog()
        }
    }

    func stop() {
        queue.sync {
            guard running else { return }
            running = false
            cancelWakeLocked()
            readHealthCheck?.cancel()
            readHealthCheck = nil
            watchdog?.cancel()
            watchdog = nil
            closeAllBridges()
            tearDownPeripheral()
            needsFreshPeripheral = false
            recycling = false
            publishReady(false)
        }
    }

    /// Broadcasts a short-lived targeted BLE wake beacon so a closed/screen-off paired phone
    /// wakes in the background and connects back immediately.
    func wakePhone(installation: String, completion: ((Bool) -> Void)? = nil) {
        queue.async { [weak self] in
            guard let self, self.running, !self.recycling,
                  let p = self.peripheral, p.state == .poweredOn,
                  self.psm != 0, self.serviceAdded,
                  !self.pinHex.isEmpty, !self.tokenHex.isEmpty, !installation.isEmpty else {
                DispatchQueue.main.async { completion?(false) }
                return
            }
            let wakeUUID = Self.wakeServiceUUID(pin: self.pinHex, token: self.tokenHex, installation: installation)
            self.cancelWakeLocked()
            self.activeWakeUUID = wakeUUID
            log("BT wake beacon start uuid=\(wakeUUID.uuidString)")
            self.advertise(on: p, uuid: wakeUUID)

            // Two 6.0 s wake bursts separated by a 2.5 s normal-UUID window (total 14.5 s).
            // Each burst comfortably spans Android's SCAN_MODE_LOW_POWER (~5.12 s) hardware scan window.
            let schedule: [(TimeInterval, CBUUID?)] = [
                (6.0, nil),
                (8.5, wakeUUID),
                (14.5, nil)
            ]
            for (delay, nextUUID) in schedule {
                let item = DispatchWorkItem { [weak self] in
                    guard let self, self.running, !self.recycling,
                          let current = self.peripheral, current.state == .poweredOn,
                          self.serviceAdded else { return }
                    self.activeWakeUUID = nextUUID
                    self.advertise(on: current, uuid: nextUUID ?? Self.serviceUUID)
                    if delay >= 14.5 {
                        self.wakeTimers.removeAll()
                        log("BT wake beacon finished")
                    }
                }
                self.wakeTimers.append(item)
                self.queue.asyncAfter(deadline: .now() + delay, execute: item)
            }
            DispatchQueue.main.async { completion?(true) }
        }
    }

    func stopWake() {
        queue.async {
            guard self.activeWakeUUID != nil || !self.wakeTimers.isEmpty else { return }
            self.cancelWakeLocked()
            if self.running, !self.recycling, let p = self.peripheral, p.state == .poweredOn, self.serviceAdded {
                self.advertise(on: p)
            }
        }
    }

    private func cancelWakeLocked() {
        for item in wakeTimers { item.cancel() }
        wakeTimers.removeAll()
        activeWakeUUID = nil
    }

    func ensureAdvertising() {
        queue.async {
            guard self.running, !self.recycling, let p = self.peripheral, p.state == .poweredOn else { return }
            if self.psm == 0 {
                p.publishL2CAPChannel(withEncryption: false)
            } else if self.serviceAdded && !p.isAdvertising {
                self.advertise(on: p)
            }
        }
    }

    func handleSystemWake() {
        queue.async {
            guard self.running else { return }
            if self.bridges.isEmpty {
                self.recyclePeripheral(reason: "system wake")
            } else if let p = self.peripheral, p.state == .poweredOn, self.serviceAdded, !p.isAdvertising {
                self.advertise(on: p)
            }
        }
    }

    private func closeAllBridges() {
        for bridge in Array(bridges.values) {
            bridge.close()
        }
        bridges.removeAll()
    }

    private func tearDownPeripheral() {
        if let peripheral {
            peripheral.delegate = nil
            if psm != 0 && peripheral.state == .poweredOn {
                peripheral.unpublishL2CAPChannel(psm)
            }
            if peripheral.isAdvertising {
                peripheral.stopAdvertising()
            }
            if peripheral.state == .poweredOn {
                peripheral.removeAllServices()
            }
        }
        peripheral = nil
        endpointCharacteristic = nil
        serviceAdded = false
        psm = 0
    }

    /// Rebuilds CBPeripheralManager on a fresh XPC session with bluetoothd.
    /// macOS bluetoothd can leave a reused session's L2CAP PSM detached ("Could not find a session,
    /// endpoint or pipe") after Bluetooth Off->On, wake, or controller resets while still reporting
    /// publishL2CAPChannel success. Destroying the old CBPeripheralManager closes its XPC session so
    /// the replacement registers a brand-new L2CAP session and endpoint.
    private func recyclePeripheral(reason: String) {
        guard running, !recycling else { return }
        recycling = true
        needsFreshPeripheral = false
        lastRecycleAt = ProcessInfo.processInfo.systemUptime
        readHealthCheck?.cancel()
        readHealthCheck = nil
        log("BT recycling peripheral manager (\(reason))")
        closeAllBridges()
        tearDownPeripheral()
        queue.asyncAfter(deadline: .now() + 0.30) { [weak self] in
            guard let self, self.running else { return }
            self.recycling = false
            self.peripheral = CBPeripheralManager(delegate: self, queue: self.queue)
        }
    }

    private func startWatchdog() {
        watchdog?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 4, repeating: 5)
        timer.setEventHandler { [weak self] in
            guard let self, self.running, !self.recycling else { return }
            if self.peripheral == nil {
                self.peripheral = CBPeripheralManager(delegate: self, queue: self.queue)
                return
            }
            guard let p = self.peripheral, p.state == .poweredOn else { return }
            if self.needsFreshPeripheral {
                self.recyclePeripheral(reason: "watchdog pending reset")
                return
            }
            if self.psm == 0 {
                p.publishL2CAPChannel(withEncryption: false)
            } else if self.serviceAdded && !p.isAdvertising {
                self.advertise(on: p)
            }
        }
        watchdog = timer
        timer.resume()
    }

    private func advertise(on p: CBPeripheralManager, uuid: CBUUID? = nil) {
        let shortPin = String(pinHex.prefix(8))
        let advName = shortPin.isEmpty ? "PairIt" : "PairIt-\(shortPin)"
        let targetUUID = uuid ?? activeWakeUUID ?? Self.serviceUUID
        if p.isAdvertising {
            p.stopAdvertising()
        }
        p.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [targetUUID],
            CBAdvertisementDataLocalNameKey: advName
        ])
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard running, peripheral === self.peripheral else { return }
        switch peripheral.state {
        case .poweredOn:
            if needsFreshPeripheral {
                recyclePeripheral(reason: "Bluetooth powered back on")
                return
            }
            psm = 0
            serviceAdded = false
            peripheral.removeAllServices()
            peripheral.publishL2CAPChannel(withEncryption: false)
        case .poweredOff:
            needsFreshPeripheral = true
            psm = 0
            serviceAdded = false
            cancelWakeLocked()
            readHealthCheck?.cancel()
            readHealthCheck = nil
            closeAllBridges()
            publishReady(false)
            publishStatus("Bluetooth off")
        case .resetting:
            needsFreshPeripheral = true
            psm = 0
            serviceAdded = false
            cancelWakeLocked()
            readHealthCheck?.cancel()
            readHealthCheck = nil
            closeAllBridges()
            publishReady(false)
            publishStatus("Bluetooth resetting")
        case .unauthorized:
            publishReady(false)
            publishStatus("Allow Bluetooth in System Settings")
        default:
            break
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didPublishL2CAPChannel PSM: CBL2CAPPSM, error: Error?) {
        guard running, peripheral === self.peripheral else { return }
        if let error {
            log("BT publish L2CAP failed: \(error.localizedDescription)")
            publishStatus("Bluetooth unavailable")
            return
        }
        psm = PSM
        let characteristic = CBMutableCharacteristic(
            type: Self.endpointCharacteristicUUID,
            properties: [.read],
            value: nil,
            permissions: [.readable]
        )
        endpointCharacteristic = characteristic
        let service = CBMutableService(type: Self.serviceUUID, primary: true)
        service.characteristics = [characteristic]
        peripheral.add(service)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didUnpublishL2CAPChannel PSM: CBL2CAPPSM, error: Error?) {
        guard running, peripheral === self.peripheral else { return }
        log("BT L2CAP PSM=\(PSM) unpublished\(error.map { " (\($0.localizedDescription))" } ?? "")")
        if psm == PSM {
            psm = 0
        }
        if peripheral.state == .poweredOn && !recycling {
            recyclePeripheral(reason: "L2CAP unpublished")
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard running, peripheral === self.peripheral else { return }
        if let error {
            log("BT add service failed: \(error.localizedDescription)")
            return
        }
        serviceAdded = true
        advertise(on: peripheral)
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        guard running, peripheral === self.peripheral else { return }
        if let error {
            log("BT start advertising failed: \(error.localizedDescription)")
            return
        }
        if activeWakeUUID == nil {
            log("BT ready L2CAP PSM=\(psm)")
        }
        publishReady(true)
        publishStatus("Wi-Fi & Bluetooth ready")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard running, peripheral === self.peripheral, request.characteristic.uuid == Self.endpointCharacteristicUUID, psm != 0 else {
            peripheral.respond(to: request, withResult: .requestNotSupported)
            return
        }
        var payload = Data(capacity: 2 + pinPrefixBytes.count)
        var lePsm = psm.littleEndian
        withUnsafeBytes(of: &lePsm) { payload.append(contentsOf: $0) }
        payload.append(pinPrefixBytes)
        if request.offset > payload.count {
            peripheral.respond(to: request, withResult: .invalidOffset)
            return
        }
        request.value = payload.subdata(in: request.offset..<payload.count)
        peripheral.respond(to: request, withResult: .success)

        // Self-healing watchdog: a client that reads the PSM opens L2CAP within ~100-400 ms.
        // If bluetoothd silently rejects the L2CAP indication internally, didOpen never fires;
        // recycle CBPeripheralManager after 1.1 s so the phone's automatic retry gets a live PSM.
        let opensBefore = openedChannelCount
        readHealthCheck?.cancel()
        let check = DispatchWorkItem { [weak self] in
            guard let self, self.running, !self.recycling,
                  let p = self.peripheral, p.state == .poweredOn,
                  self.openedChannelCount == opensBefore else { return }
            let now = ProcessInfo.processInfo.systemUptime
            guard now - self.lastRecycleAt >= 3.5 else { return }
            self.recyclePeripheral(reason: "L2CAP read without channel open")
        }
        readHealthCheck = check
        queue.asyncAfter(deadline: .now() + 1.1, execute: check)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard running, peripheral === self.peripheral, error == nil, let channel else {
            channel?.inputStream.close()
            channel?.outputStream.close()
            return
        }
        openedChannelCount &+= 1
        readHealthCheck?.cancel()
        readHealthCheck = nil
        if activeWakeUUID != nil || !wakeTimers.isEmpty {
            cancelWakeLocked()
            if serviceAdded { advertise(on: peripheral, uuid: Self.serviceUUID) }
        }
        // Evict excess half-open unauthenticated bridges if more than 6 accumulate, never blocking a new attempt.
        if bridges.count >= 6, let oldest = bridges.values.min(by: { $0.createdAt < $1.createdAt }) {
            oldest.close()
        }
        let id = UUID()
        let bridge = BluetoothChannelBridge(id: id, channel: channel, tlsPort: tlsPort, streamThread: streamThread) { [weak self] closedID in
            self?.queue.async {
                self?.bridges.removeValue(forKey: closedID)
                // Re-assert connectable advertising immediately after a channel closes.
                if let self, self.running, !self.recycling, let p = self.peripheral, p.state == .poweredOn, self.serviceAdded, !p.isAdvertising {
                    self.advertise(on: p)
                }
            }
        }
        bridges[id] = bridge
        bridge.start()
        // Keep connectable advertising active for multi-phone or fast reconnects.
        if !peripheral.isAdvertising && serviceAdded {
            advertise(on: peripheral)
        }
    }

    private func publishStatus(_ value: String) {
        DispatchQueue.main.async { [weak self] in self?.onStatus?(value) }
    }

    private func publishReady(_ value: Bool) {
        DispatchQueue.main.async { [weak self] in self?.onReady?(value) }
    }

    private static func hexBytes(_ hex: String) -> Data {
        var data = Data(capacity: hex.count / 2)
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
            if next > index, let byte = UInt8(hex[index..<next], radix: 16) {
                data.append(byte)
            }
            index = next
        }
        return data
    }
}

private final class BluetoothStreamRunLoop {
    private let ready = DispatchSemaphore(value: 0)
    private(set) var runLoop: RunLoop!
    private var thread: Thread!

    init() {
        let worker = Thread { [weak self] in
            let current = RunLoop.current
            self?.runLoop = current
            // Keep a dummy port so the RunLoop never exits while idle between Bluetooth sessions.
            current.add(NSMachPort(), forMode: .common)
            self?.ready.signal()
            while !Thread.current.isCancelled {
                autoreleasepool {
                    _ = current.run(mode: .default, before: .distantFuture)
                }
            }
        }
        worker.name = "pairit.bluetooth.streams"
        worker.qualityOfService = .userInteractive
        thread = worker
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

private final class BluetoothChannelBridge: NSObject, StreamDelegate {
    let id: UUID
    let createdAt = ProcessInfo.processInfo.systemUptime
    private var channel: CBL2CAPChannel?
    private var input: InputStream?
    private var output: OutputStream?
    private var gateway: NWConnection?
    private let gatewayQueue = DispatchQueue(label: "pairit.bluetooth.gateway", qos: .userInitiated)
    private let tlsPort: UInt16
    private let streamThread: BluetoothStreamRunLoop
    private let onClosed: (UUID) -> Void
    private var outgoing = Data()
    private var readingGateway = false
    private var closed = false
    private var pendingGatewayBytes = 0

    init(id: UUID, channel: CBL2CAPChannel, tlsPort: UInt16, streamThread: BluetoothStreamRunLoop, onClosed: @escaping (UUID) -> Void) {
        self.id = id
        self.channel = channel
        self.input = channel.inputStream
        self.output = channel.outputStream
        self.tlsPort = tlsPort
        self.streamThread = streamThread
        self.onClosed = onClosed
        super.init()
    }

    func start() {
        streamThread.perform { [self] in
            guard !closed, let input, let output else { return }
            input.delegate = self
            output.delegate = self
            input.schedule(in: streamThread.runLoop, forMode: .common)
            output.schedule(in: streamThread.runLoop, forMode: .common)
            input.open()
            output.open()
            openGateway()
        }
    }

    private func openGateway() {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcp)
        guard let port = NWEndpoint.Port(rawValue: tlsPort) else { close(); return }
        let conn = NWConnection(host: "127.0.0.1", port: port, using: params)
        gateway = conn
        conn.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            self.streamThread.perform {
                guard !self.closed else { return }
                switch state {
                case .ready:
                    self.pumpGatewayToRadio()
                    self.readAvailableInput()
                case .failed, .cancelled:
                    self.closeOnStreamThread()
                default:
                    break
                }
            }
        }
        conn.start(queue: gatewayQueue)
    }

    func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        autoreleasepool {
            guard !closed else { return }
            if eventCode.contains(.errorOccurred) || eventCode.contains(.endEncountered) {
                closeOnStreamThread()
                return
            }
            if aStream === input && eventCode.contains(.hasBytesAvailable) {
                readAvailableInput()
            }
            if aStream === output && eventCode.contains(.hasSpaceAvailable) {
                flushOutgoing()
            }
        }
    }

    private func readAvailableInput() {
        guard !closed, let input, let gateway, gateway.state == .ready else { return }
        var buffer = [UInt8](repeating: 0, count: 8192)
        while input.hasBytesAvailable && pendingGatewayBytes < 131_072 {
            let count = input.read(&buffer, maxLength: buffer.count)
            if count > 0 {
                let chunk = Data(bytes: buffer, count: count)
                pendingGatewayBytes += count
                // CRITICAL: isComplete MUST be false on a bidirectional TCP stream.
                gateway.send(content: chunk, isComplete: false, completion: .contentProcessed { [weak self] error in
                    guard let self else { return }
                    self.streamThread.perform {
                        guard !self.closed else { return }
                        self.pendingGatewayBytes = max(0, self.pendingGatewayBytes - count)
                        if error != nil {
                            self.closeOnStreamThread()
                        } else if self.input?.hasBytesAvailable == true {
                            self.readAvailableInput()
                        }
                    }
                })
            } else if count < 0 {
                closeOnStreamThread()
                return
            } else {
                break
            }
        }
    }

    private func pumpGatewayToRadio() {
        guard !closed, !readingGateway, outgoing.count < 65_536, let gateway else { return }
        readingGateway = true
        gateway.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, complete, error in
            guard let self else { return }
            self.streamThread.perform {
                guard !self.closed else { return }
                self.readingGateway = false
                if error != nil {
                    self.closeOnStreamThread()
                    return
                }
                if let data, !data.isEmpty {
                    self.outgoing.append(data)
                    self.flushOutgoing()
                }
                if complete {
                    if self.outgoing.isEmpty {
                        self.closeOnStreamThread()
                    }
                    return
                }
                self.pumpGatewayToRadio()
            }
        }
    }

    private func flushOutgoing() {
        guard !closed, let output else { return }
        while output.hasSpaceAvailable && !outgoing.isEmpty {
            let written: Int = outgoing.withUnsafeBytes { raw in
                guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                return output.write(base, maxLength: outgoing.count)
            }
            if written > 0 {
                outgoing.consumePrefix(written)
            } else if written < 0 {
                closeOnStreamThread()
                return
            } else {
                break
            }
        }
        if !readingGateway && outgoing.count < 32_768 && gateway?.state == .ready {
            pumpGatewayToRadio()
        }
    }

    func close() {
        streamThread.perform { [self] in
            closeOnStreamThread()
        }
    }

    private func closeOnStreamThread() {
        guard !closed else { return }
        closed = true
        if let input {
            input.delegate = nil
            input.remove(from: streamThread.runLoop, forMode: .common)
            input.close()
        }
        if let output {
            output.delegate = nil
            output.remove(from: streamThread.runLoop, forMode: .common)
            output.close()
        }
        input = nil
        output = nil
        channel = nil
        outgoing = Data()
        gateway?.cancel()
        gateway = nil
        onClosed(id)
    }
}
