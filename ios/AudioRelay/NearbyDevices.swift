import Foundation
import Combine
import CoreBluetooth
import CryptoKit
#if canImport(UIKit)
import UIKit
#endif

/// Discovery is display metadata only. Pairing still requires a private QR code and pinned TLS.
final class NearbyDevices: NSObject, ObservableObject, NetServiceBrowserDelegate, NetServiceDelegate, CBCentralManagerDelegate {
    private static let bleStaleSeconds: TimeInterval = 12

    static var localName: String {
        #if canImport(UIKit)
        let raw = UIDevice.current.name
        #else
        let raw = "iPhone"
        #endif
        var clean = String(raw.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) && $0.properties.generalCategory != .format }.map(String.init).joined().prefix(64)).trimmingCharacters(in: .whitespacesAndNewlines)
        while clean.utf8.count > 256 { clean.removeLast() }
        return clean.isEmpty ? "iPhone" : clean
    }
    static var encodedName: String { Data(localName.utf8).base64EncodedString() }
    struct Device: Identifiable {
        let id: String
        let name: String
        let platform: String
        let pin: String?
        let host: String?
        var invitationPort: Int = 0
        var viaWifi: Bool = true
        var viaBluetooth: Bool = false
    }
    private struct BleHit {
        let mac: PairedMac
        var lastSeen: Date
    }
    @Published private(set) var computers: [Device] = []
    @Published private(set) var phones: [Device] = []
    @Published private(set) var bluetoothNotice = ""
    private var browsers: [NetServiceBrowser] = []
    private var services: [String: NetService] = [:]
    private var found: [String: Device] = [:]
    private var bleFound: [String: BleHit] = [:]
    private var central: CBCentralManager?
    private var blePruneTimer: Timer?
    private var advertisement: NetService?
    private var sessionName = ""
    private let presenceID = UUID().uuidString
    private var running = false
    private var mode = "auto"
    private var savedMacs: [PairedMac] = []
    private var blePaused = false
    var invitationPort = 0
    /// Comma-separated daily tags, one per saved computer (TXT "c"). See `tag`.
    var computerTags = "" {
        didSet { if computerTags != oldValue, let advertisement { advertisement.setTXTRecord(txtRecord()) } }
    }
    /// One daily-rotating tag per saved computer: SHA-256("token:installation:day"), first 6 bytes
    /// as hex. Only a computer holding that pairing token can recognise (and offer to connect) this phone.
    static func tag(token: String, installation: String, day: Int) -> String {
        SHA256.hash(data: Data("\(token):\(installation):\(day)".utf8)).prefix(6).map { String(format: "%02x", $0) }.joined()
    }
    static func tags(tokens: [String], installation: String, now: Date = Date()) -> String {
        let day = Int(now.timeIntervalSince1970 / 86400)
        return tokens.prefix(8).map { tag(token: $0, installation: installation, day: day) }.joined(separator: ",")
    }
    private func txtRecord() -> Data {
        var fields = ["invite": Data((invitationPort > 0 ? "1" : "0").utf8), "id": Data(presenceID.utf8), "role": Data("phone".utf8), "v": Data("1".utf8), "platform": Data("ios".utf8), "name": Data(Self.localName.utf8)]
        if !computerTags.isEmpty { fields["c"] = Data(computerTags.utf8) }
        return NetService.data(fromTXTRecord: fields)
    }

    func start(mode: String = UserDefaults.standard.string(forKey: "transportMode") ?? "auto", savedMacs: [PairedMac] = []) {
        let normalized = ["auto", "auto_wifi", "bluetooth", "wifi"].contains(mode) ? mode : "auto"
        self.savedMacs = savedMacs
        if running && self.mode == normalized && !blePaused {
            publish()
            return
        }
        stop()
        self.mode = normalized
        self.savedMacs = savedMacs
        self.running = true
        self.blePaused = false
        var types = ["_pairit-phone._tcp."]
        if normalized != "bluetooth" {
            types.insert("_audiorelay._tcp.", at: 0)
        }
        for type in types {
            let browser = NetServiceBrowser(); browser.delegate = self
            browsers.append(browser); browser.searchForServices(ofType: type, inDomain: "local.")
        }
        if normalized != "wifi" {
            startBleDiscovery()
        }
    }

    func updateSavedMacs(_ macs: [PairedMac]) {
        savedMacs = macs
        let validPins = Set(macs.map(\.pin))
        bleFound = bleFound.filter { validPins.contains($0.key) }
        if running { publish() }
    }

    func pauseBluetoothDiscovery() {
        blePaused = true
        stopBleDiscovery(clearFound: false)
    }

    func resumeBluetoothDiscovery() {
        guard running, blePaused else { return }
        blePaused = false
        if mode != "wifi" { startBleDiscovery() }
    }

    private func startBleDiscovery() {
        #if os(iOS) && !targetEnvironment(simulator)
        guard running, !blePaused, central == nil else { return }
        bluetoothNotice = ""
        central = CBCentralManager(delegate: self, queue: .main, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        blePruneTimer?.invalidate()
        blePruneTimer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: true) { [weak self] _ in
            self?.pruneBle()
        }
        #endif
    }

    private func stopBleDiscovery(clearFound: Bool) {
        blePruneTimer?.invalidate(); blePruneTimer = nil
        central?.stopScan()
        central?.delegate = nil
        central = nil
        if clearFound {
            bleFound.removeAll()
            bluetoothNotice = ""
        }
    }

    private func pruneBle() {
        guard running else { return }
        let cutoff = Date().addingTimeInterval(-Self.bleStaleSeconds)
        let before = bleFound.count
        bleFound = bleFound.filter { $0.value.lastSeen >= cutoff }
        if bleFound.count != before { publish() }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard running, !blePaused, central === self.central else { return }
        switch central.state {
        case .poweredOn:
            bluetoothNotice = ""
            central.scanForPeripherals(
                withServices: [BluetoothRelayClient.serviceUUID],
                options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
            )
        case .poweredOff:
            bleFound.removeAll(); bluetoothNotice = "Turn on Bluetooth to find your Mac"; publish()
        case .unauthorized:
            bleFound.removeAll(); bluetoothNotice = "Allow Bluetooth in Settings to find your Mac"; publish()
        case .unsupported:
            bleFound.removeAll(); bluetoothNotice = "Bluetooth unavailable on this device"; publish()
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard running, !blePaused, central === self.central else { return }
        let rawName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? ""
        let advName = rawName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard let matched = matchSavedMac(advName: advName) else { return }
        let now = Date()
        let isNew = bleFound[matched.pin] == nil
        bleFound[matched.pin] = BleHit(mac: matched, lastSeen: now)
        if isNew { publish() }
    }

    private func matchSavedMac(advName: String) -> PairedMac? {
        func isMac(_ mac: PairedMac) -> Bool {
            let p = (mac.platform ?? "").lowercased()
            return p.isEmpty || p == "macos" || p == "mac"
        }
        // Service-filtered advertisements can omit or truncate the local name.
        // Only show a unique saved match. The connection still verifies its pin.
        let prefix: String
        if advName.isEmpty || advName == "pairit" {
            prefix = ""
        } else {
            guard advName.hasPrefix("pairit-"), advName.count <= 15 else { return nil }
            prefix = String(advName.dropFirst(7))
        }
        let matches = savedMacs.filter { isMac($0) && $0.pin.hasPrefix(prefix) }
        return matches.count == 1 ? matches.first : nil
    }

    func showTogether(_ active: Bool) {
        guard active else { advertisement?.stop(); advertisement = nil; return }
        guard advertisement == nil else { return }
        sessionName = UUID().uuidString
        let service = NetService(domain: "local.", type: "_pairit-phone._tcp.", name: sessionName, port: Int32(invitationPort > 0 ? invitationPort : 9))
        service.setTXTRecord(txtRecord())
        advertisement = service; service.publish()
    }
    func stop() {
        showTogether(false)
        stopBleDiscovery(clearFound: true)
        browsers.forEach { $0.stop() }; browsers.removeAll()
        services.values.forEach { $0.stop() }; services.removeAll(); found.removeAll()
        computers = []; phones = []; running = false; blePaused = false
    }
    private func key(_ service: NetService) -> String { service.type + service.name }
    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        guard running, browsers.contains(where: { $0 === browser }), service.name != sessionName, services.count < 64 else { return }
        services[key(service)]?.stop()
        services[key(service)] = service; service.delegate = self; service.resolve(withTimeout: 5)
    }
    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        guard running, browsers.contains(where: { $0 === browser }) else { return }
        let id = key(service); services.removeValue(forKey: id)?.stop(); found.removeValue(forKey: id); publish()
    }
    func netServiceDidResolveAddress(_ sender: NetService) {
        guard running, services[key(sender)] === sender else { return }
        guard let data = sender.txtRecordData(), data.count <= 2048 else { discard(sender); return }
        guard NetService.dictionary(fromTXTRecord: data)["id"] != Data(presenceID.utf8) else { discard(sender); return }
        if var device = Self.decode(type: sender.type, id: key(sender), data: data, host: sender.hostName) {
            guard device.pin == nil || sender.port == 5002 else { discard(sender); return }
            if device.pin == nil, NetService.dictionary(fromTXTRecord: data)["invite"] == Data("1".utf8), sender.port > 0, sender.port <= 65535 { device.invitationPort = sender.port }
            found[key(sender)] = device; publish()
        } else { discard(sender) }
    }
    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) { discard(sender) }
    private func discard(_ service: NetService) {
        let id = key(service)
        guard services[id] === service else { return }
        services.removeValue(forKey: id)?.stop(); found.removeValue(forKey: id); publish()
    }
    static func decode(type: String, id: String, data: Data, host: String? = nil) -> Device? {
        guard data.count <= 2048 else { return nil }
        let record = NetService.dictionary(fromTXTRecord: data)
        func value(_ field: String) -> String { record[field].flatMap { String(data: $0, encoding: .utf8) } ?? "" }
        let platform = value("platform"), role = value("role")
        guard value("v") == "1" else { return nil }
        let phone = type == "_pairit-phone._tcp." && role == "phone" && ["android", "ios"].contains(platform)
        let computer = type == "_audiorelay._tcp." && role == "computer" && ["macos", "windows", "linux"].contains(platform)
        guard phone || computer else { return nil }
        let pin = value("pin")
        guard !computer || (pin.utf8.count == 64 && pin.range(of: "^[a-f0-9]{64}$", options: .regularExpression) != nil) else { return nil }
        let name = String(value("name").unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }.prefix(60).map(String.init).joined())
        return Device(id: id, name: name.isEmpty ? (phone ? "Phone" : "Computer") : name, platform: platform, pin: computer ? pin : nil, host: host, viaWifi: true, viaBluetooth: false)
    }
    private func publish() {
        var merged: [String: Device] = [:]
        if mode != "bluetooth" {
            for device in found.values where device.pin != nil {
                var copy = device
                copy.viaWifi = true
                merged[device.pin!] = copy
            }
        }
        if mode != "wifi" {
            let cutoff = Date().addingTimeInterval(-Self.bleStaleSeconds)
            for (pin, hit) in bleFound where hit.lastSeen >= cutoff {
                if var existing = merged[pin] {
                    existing.viaBluetooth = true
                    merged[pin] = existing
                } else {
                    merged[pin] = Device(
                        id: "ble-" + pin,
                        name: hit.mac.displayName,
                        platform: hit.mac.platform ?? "macos",
                        pin: pin,
                        host: PairedMac.validHost(hit.mac.host) ? hit.mac.host : nil,
                        viaWifi: false,
                        viaBluetooth: true
                    )
                }
            }
        }
        computers = merged.values.sorted { $0.name < $1.name }
        phones = found.values.filter { $0.pin == nil }.sorted { $0.name < $1.name }
    }
}
