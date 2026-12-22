import Foundation
import Network

/// Bounded display-only query. It never authenticates a receiver or starts capture.
final class ComputerOccupancy {
    struct Status { let count: Int; var names = "" }
    static func check(pin: String, host: String?, platform: String = "") async -> Status {
        await withCheckedContinuation { continuation in
            let probe = ComputerOccupancy()
            probe.start(pin: pin, host: host, platform: platform) { continuation.resume(returning: $0) }
        }
    }
    private let queue = DispatchQueue(label: "pairit.occupancy")
    private var connection: NWConnection?
    private var bluetoothClient: BluetoothRelayClient?
    private var timer: DispatchSourceTimer?
    private var reply = Data()
    private var completion: ((Status) -> Void)?
    private func start(pin: String, host: String?, platform: String, completion: @escaping (Status) -> Void) {
        queue.async { [self] in
            self.completion = completion
            let mode = UserDefaults.standard.string(forKey: "transportMode") ?? "auto"
            let lowerPlatform = platform.lowercased()
            let macPlatform = lowerPlatform.isEmpty || lowerPlatform == "macos" || lowerPlatform == "mac"
            let timer = DispatchSource.makeTimerSource(queue: queue)
            timer.schedule(deadline: .now() + (mode == "bluetooth" ? 7 : 6))
            timer.setEventHandler { [self] in finish(Status(count: -1)) }; self.timer = timer; timer.resume()
            #if os(iOS) && !targetEnvironment(simulator)
            if mode == "auto_wifi" && macPlatform {
                if let host, PairedMac.validHost(host) {
                    openTls(endpoint: .hostPort(host: .init(host), port: 5002), pin: pin, fallbackHost: nil, fallbackBle: true)
                    return
                }
                openBleOccupancy(pin: pin, fallbackHost: nil, timeoutSeconds: 4.0)
                return
            }
            if (mode == "auto" || mode == "bluetooth") && macPlatform {
                openBleOccupancy(pin: pin, fallbackHost: mode == "auto" ? host : nil, timeoutSeconds: mode == "bluetooth" ? 5.0 : 3.5)
                return
            }
            #endif
            guard let host, PairedMac.validHost(host) else { finish(Status(count: -1)); return }
            openTls(endpoint: .hostPort(host: .init(host), port: 5002), pin: pin, fallbackHost: nil, fallbackBle: false)
        }
    }
    #if os(iOS) && !targetEnvironment(simulator)
    private func openBleOccupancy(pin: String, fallbackHost: String?, timeoutSeconds: Double) {
        let bt = BluetoothRelayClient(expectedPin: pin)
        bluetoothClient = bt
        bt.openLoopbackPort(timeoutSeconds: timeoutSeconds) { [weak self] localPort in
            guard let self else { return }
            self.queue.async {
                guard self.completion != nil else { bt.close(); return }
                if let localPort, let nwPort = NWEndpoint.Port(rawValue: localPort) {
                    self.openTls(endpoint: .hostPort(host: "127.0.0.1", port: nwPort), pin: pin, fallbackHost: fallbackHost, fallbackBle: false)
                } else {
                    self.bluetoothClient = nil
                    if let fallbackHost, PairedMac.validHost(fallbackHost) {
                        self.openTls(endpoint: .hostPort(host: .init(fallbackHost), port: 5002), pin: pin, fallbackHost: nil, fallbackBle: false)
                    } else {
                        self.finish(Status(count: -1))
                    }
                }
            }
        }
    }
    #endif
    private func openTls(endpoint: NWEndpoint, pin: String, fallbackHost: String?, fallbackBle: Bool) {
        var rejected = false
        let current = NWConnection(to: endpoint, using: RelaySecurity.parameters(pin: pin, queue: queue) { rejected = true })
        connection = current
        current.stateUpdateHandler = { [weak self, weak current] state in
            guard let self, let current, self.connection === current else { return }
            switch state {
            case .ready: current.send(content: Data("STATUS1\n".utf8), completion: .contentProcessed { [weak self] error in
                if error == nil { self?.receive(pin: pin, fallbackHost: fallbackHost, fallbackBle: fallbackBle) } else { self?.handleFailure(pin: pin, fallbackHost: fallbackHost, fallbackBle: fallbackBle) }
            })
            case .failed, .cancelled:
                if rejected { self.finish(Status(count: -1)); return }
                self.handleFailure(pin: pin, fallbackHost: fallbackHost, fallbackBle: fallbackBle)
            default: break
            }
        }
        current.start(queue: queue)
        // Reserve part of the overall probe timeout for a BLE fallback.
        if fallbackBle {
            queue.asyncAfter(deadline: .now() + 2) { [weak self, weak current] in
                guard let self, let current, self.connection === current, current.state != .ready else { return }
                if rejected { self.finish(Status(count: -1)); return }
                self.handleFailure(pin: pin, fallbackHost: nil, fallbackBle: true)
            }
        }
    }
    private func handleFailure(pin: String, fallbackHost: String?, fallbackBle: Bool) {
        #if os(iOS) && !targetEnvironment(simulator)
        if fallbackBle {
            connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil
            reply.removeAll()
            openBleOccupancy(pin: pin, fallbackHost: nil, timeoutSeconds: 3.5)
            return
        }
        #endif
        if let fallbackHost, PairedMac.validHost(fallbackHost) {
            bluetoothClient?.close(); bluetoothClient = nil
            connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil
            reply.removeAll()
            openTls(endpoint: .hostPort(host: .init(fallbackHost), port: 5002), pin: pin, fallbackHost: nil, fallbackBle: false)
        } else {
            finish(Status(count: -1))
        }
    }
    private func receive(pin: String, fallbackHost: String?, fallbackBle: Bool) {
        connection?.receive(minimumIncompleteLength: 1, maximumLength: 1536) { [weak self] data, _, ended, error in
            guard let self else { return }
            if let data { self.reply.append(data) }
            guard self.reply.count <= 1536 else { self.finish(Status(count: -1)); return }
            if self.reply.contains(10) {
                let value = String(data: self.reply, encoding: .ascii) ?? ""
                let parts = value.trimmingCharacters(in: .newlines).split(separator: " ", maxSplits: 3, omittingEmptySubsequences: false)
                guard parts.count >= 3, parts[0] == "OK", parts[1] == "STATUS1", let count = Int(parts[2]), (0...4).contains(count) else { self.finish(Status(count: -1)); return }
                var status = Status(count: count)
                if parts.count == 4, let data = Data(base64Encoded: String(parts[3])), let name = String(data: data, encoding: .utf8), name.count <= 262,
                   !name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) || $0.properties.generalCategory == .format }) { status.names = name }
                self.finish(status); return
            }
            if ended || error != nil { self.handleFailure(pin: pin, fallbackHost: fallbackHost, fallbackBle: fallbackBle) } else { self.receive(pin: pin, fallbackHost: fallbackHost, fallbackBle: fallbackBle) }
        }
    }
    private func finish(_ count: Status) {
        guard let completed = completion else { return }; completion = nil
        timer?.setEventHandler {}; timer?.cancel(); timer = nil
        connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil
        bluetoothClient?.close(); bluetoothClient = nil
        completed(count)
    }
}
