import Foundation
import Network
import Security
import CryptoKit
import AVFAudio

enum RelayClock {
    static var nanoseconds: Int64 { Int64(AVAudioTime.seconds(forHostTime: mach_absolute_time()) * 1e9) }
}

struct RelayPacket {
    let sequence: UInt32
    let rate: UInt32
    let frames: UInt32
    let capturedAt: Int64
    let pcm: Data
    let receivedAt = RelayClock.nanoseconds
    func localCaptureSeconds(clockOffset: Int64) -> Double {
        // A pinned but faulty peer can still supply extreme timestamps. Convert
        // before adding so playback's age check can reject them without a trap.
        (Double(capturedAt) + Double(clockOffset)) / 1e9
    }
}

/// Hysteresis-guarded Bluetooth <-> Wi-Fi roaming policy for Auto mode (iOS twin of TransportRoamer.java).
final class TransportRoamer {
    static let btWeakRssi = -84
    static let btSevereRssi = -88
    static let btEdgeRssi = -80
    static let btReturnStrongRssi = -72

    static let btSettleSec: Double = 4.0
    static let wifiDwellSec: Double = 20.0
    static let wifiDwellAfterBtFailSec: Double = 30.0
    static let wifiProbeBackoffSec: Double = 10.0
    static let btReturnScanIntervalSec: Double = 12.0
    static let btReturnConfirmIntervalSec: Double = 3.0
    static let recoveryWindowSec: Double = 10.0

    private var onBluetooth = false
    private var sessionStartedAt: Double = 0
    private var wifiDwellUntil: Double = 0
    private var wifiProbeBackoffUntil: Double = 0
    private var lastBtProbeAt: Double = 0
    private(set) var lastRssi: Int?
    private var weakStreak = 0
    private var severeStreak = 0
    private var strongReturnHits = 0
    private var recentRecoveries = 0
    private var firstRecoveryAt: Double = 0
    private var degradedOnDrop = false

    static func validRssi(_ rssi: Int) -> Bool { rssi < 0 && rssi > -115 }

    func onSessionStarted(bluetooth: Bool, now: Double) {
        onBluetooth = bluetooth
        sessionStartedAt = now
        weakStreak = 0; severeStreak = 0; strongReturnHits = 0
        recentRecoveries = 0; firstRecoveryAt = 0
        lastRssi = nil; degradedOnDrop = false; wifiProbeBackoffUntil = 0
        if !bluetooth {
            wifiDwellUntil = max(wifiDwellUntil, now + Self.wifiDwellSec)
            lastBtProbeAt = now
        }
    }

    func recordRecovery(now: Double) {
        if firstRecoveryAt == 0 || now - firstRecoveryAt > Self.recoveryWindowSec {
            firstRecoveryAt = now; recentRecoveries = 1
        } else {
            recentRecoveries += 1
        }
    }

    func observeBluetoothRssi(_ rssi: Int, now: Double) {
        guard onBluetooth, Self.validRssi(rssi) else { return }
        lastRssi = rssi
        guard now - sessionStartedAt >= Self.btSettleSec else { return }
        if rssi <= Self.btSevereRssi {
            severeStreak += 1; weakStreak += 1
        } else if rssi <= Self.btWeakRssi {
            severeStreak = 0; weakStreak += 1
        } else {
            severeStreak = 0; weakStreak = 0
        }
    }

    func shouldSwitchToWifi(now: Double, rttMs: Double, activeStallMs: Double, wifiAvailable: Bool, solo: Bool) -> Bool {
        guard onBluetooth, solo, wifiAvailable else { return false }
        guard now - sessionStartedAt >= Self.btSettleSec, now >= wifiProbeBackoffUntil else { return false }
        let recoveries = activeRecoveries(now: now)
        let rssiWeak = weakStreak >= 3 || severeStreak >= 2
        let edgeDegraded = (lastRssi ?? 0) <= Self.btEdgeRssi && lastRssi != nil
            && (rttMs >= 200 || recoveries >= 1 || activeStallMs >= 900)
        let streamDegraded = recoveries >= 2 || activeStallMs >= 1600
        if rssiWeak || edgeDegraded || streamDegraded {
            degradedOnDrop = true
            return true
        }
        return false
    }

    func preferWifiAfterBluetoothDrop(now: Double) -> Bool {
        guard onBluetooth else { return false }
        return degradedOnDrop || ((lastRssi ?? 0) <= Self.btEdgeRssi && lastRssi != nil) || weakStreak >= 1 || activeRecoveries(now: now) >= 1
    }

    func onWifiProbeFailed(now: Double) { wifiProbeBackoffUntil = now + Self.wifiProbeBackoffSec }
    func onSwitchingToWifi(now: Double) { wifiDwellUntil = now + Self.wifiDwellSec; strongReturnHits = 0; lastBtProbeAt = now }

    func shouldProbeBluetooth(now: Double, solo: Bool) -> Bool {
        guard !onBluetooth, solo, now >= wifiDwellUntil else { return false }
        let interval = strongReturnHits > 0 ? Self.btReturnConfirmIntervalSec : Self.btReturnScanIntervalSec
        return now - lastBtProbeAt >= interval
    }

    func recordBluetoothProbe(rssi: Int?, now: Double) -> Bool {
        lastBtProbeAt = now
        if let rssi, Self.validRssi(rssi), rssi >= Self.btReturnStrongRssi {
            strongReturnHits += 1
            if strongReturnHits >= 2 { strongReturnHits = 0; return true }
            return false
        }
        strongReturnHits = 0
        return false
    }

    func onBluetoothReturnFailed(now: Double) {
        strongReturnHits = 0
        wifiDwellUntil = now + Self.wifiDwellAfterBtFailSec
        lastBtProbeAt = now
    }

    private func activeRecoveries(now: Double) -> Int {
        guard firstRecoveryAt > 0, now - firstRecoveryAt <= Self.recoveryWindowSec else { return 0 }
        return recentRecoveries
    }
}

/// All mutable transport and playback scheduling state runs on the supplied queue.
/// The TLS peer is the paired computer; there is no Internet audio service.
final class RelayTransport {
    private let queue: DispatchQueue
    private let mac: PairedMac
    private let hostOverride: String?
    private let port: NWEndpoint.Port
    private var connection: NWConnection?
    private var browser: NWBrowser?
    private var pathMonitor: NWPathMonitor?
    private var discovered: NWEndpoint?
    private var opusDecoder: OpusDecoder48k?
    private var bluetoothClient: BluetoothRelayClient?
    private(set) var usingBluetooth = false
    private let roamer = TransportRoamer()
    private var nextModeOverride: String?
    private var silentTransportSwitch = false
    private var roamProbeActive = false
    private var lastAudioPacketAt: Int64 = 0
    private var computerPlayerPaused = false
    private var presentationListeners = 1
    var onTransportChanged: ((Bool) -> Void)?
    private var timer: DispatchSourceTimer?
    private var healthTimer: DispatchSourceTimer?
    private var lastTrafficAt = RelayClock.nanoseconds
    var onUnavailable: (() -> Void)?
    var onGroupFull: (() -> Void)?
    private func watchConnection() {
        healthTimer?.cancel()
        lastTrafficAt = RelayClock.nanoseconds
        let health = DispatchSource.makeTimerSource(queue: queue)
        health.schedule(deadline: .now() + .milliseconds(500), repeating: .milliseconds(500))
        health.setEventHandler { [weak self] in
            guard let self, self.running else { return }
            if self.intent != "RESUME" || self.controlStatus & 192 == 192 { self.lastTrafficAt = RelayClock.nanoseconds; return }
            if RelayClock.nanoseconds - self.lastTrafficAt >= 15_000_000_000 {
                self.lastTrafficAt = RelayClock.nanoseconds
                self.reconnect()
            }
        }
        healthTimer = health; health.resume()
    }
    private var bytes = Data()
    private var running = false
    private var retry = 0, pingCount = 0
    private var retryTicket = 0
    private var lastReceived = RelayClock.nanoseconds
    private var bestRTT = Int64.max, previousBestRTT = Int64.max, clockWindow: Int64 = 0, windowSamples = 0
    private(set) var clockOffset: Int64 = 0
    private(set) var clockSamples = 0
    private(set) var connections = 0
    private var compensation: Int?
    private var alignmentReport = "STATS ALIGN1 320 -1\n"
    var onPresentationTarget: ((Int, Int, Int) -> Void)?
    func setOutputTiming(minimum: Int, output: Int?) {
        guard (1...320).contains(minimum), output == nil || (0...1000).contains(output!) else { return }
        let report = "STATS ALIGN1 \(minimum) \(output ?? -1)\n"
        guard report != alignmentReport else { return }
        alignmentReport = report; send(report)
    }
    private var intent = "RESUME", intentToken: UInt32 = 1, sentToken: UInt32 = 0
    private var controlStatus: UInt32 = 0
    private var acknowledgedConnection = 0
    /// Called only after authenticated audio has actually started, on the transport queue.
    func claimConnectionFeedback() -> Bool {
        guard connections > 0, acknowledgedConnection != connections else { return false }
        acknowledgedConnection = connections; return true
    }
    private var capabilitiesKnown = false
    private var requestedComputerOutput: Bool?
    private var outputRequestPing: Int64?
    var pendingComputerOutput: Bool? { requestedComputerOutput }
    private var offeredToken: UInt32 = 0
    var onComputerVolume: ((ComputerVolume) -> Void)?
    var onDesktopPlayback: ((Bool) -> Void)?
    /// The computer ended this phone's session (bit 64, only after STATS CONTROLS2).
    var onDesktopDisconnect: (() -> Void)?
    /// A computer volume key or slider asks for this phone's own media volume, 0...1000.
    var onPhoneVolumeRequest: ((Int) -> Void)?
    private var desktopStatus: UInt32 = 0
    private var consumedDesktopRequest: UInt32 = 0
    enum DesktopRequest: Equatable { case pause, resume, disconnect }
    /// Each request is consumed once per intent token, like the Android receiver.
    func claimDesktopCommand(_ status: UInt32) -> DesktopRequest? {
        guard intent != "RELEASE", status >> 8 == intentToken, status & 2 != 0 else { return nil }
        let key = status & 0xFFFFFF52
        guard key != consumedDesktopRequest else { return nil }
        desktopStatus = status
        consumedDesktopRequest = key
        return status & 64 != 0 ? .disconnect : status & 16 != 0 ? .resume : .pause
    }
    func claimDesktopRequest(_ status: UInt32) -> Bool? {
        switch claimDesktopCommand(status) { case .resume: return true; case .pause: return false; default: return nil }
    }
    /// Every authenticated control status (bit 2: the computer may control its media player).
    var onControlStatus: ((UInt32) -> Void)?
    /// Earphone next/previous. Updated Macs skip tracks; Windows/Linux ignore STATS lines.
    func sendMediaKey(next: Bool) { sendMediaCommand(next ? "NEXT" : "PREVIOUS") }
    /// NEXT, PREVIOUS or PLAY (start the computer's paused player while this phone listens).
    func sendMediaCommand(_ name: String) {
        guard ["NEXT", "PREVIOUS", "PLAY"].contains(name), connection?.state == .ready, capabilitiesKnown else { return }
        send("STATS MEDIA1 " + name + "\n")
    }
    /// Computer player state after STATS PLAYER1: true while the computer produces sound.
    var onPlayerState: ((Bool) -> Void)?
    private var phoneVolume: Int?, sentPhoneVolume: Int?
    /// Reports this phone's media volume (0...1000) so the computer's controls stay in step.
    func setPhoneVolume(_ level: Int) {
        phoneVolume = max(0, min(1000, level)); sendPhoneVolume()
    }
    private func sendPhoneVolume() {
        guard let level = phoneVolume, level != sentPhoneVolume, connection?.state == .ready else { return }
        sentPhoneVolume = level; send("STATS PVOL1 \(level)\n")
    }
    /// Updated Macs offer a resume (bit 16) after real silence then new sound, for a phone
    /// interruption or a user pause. OUTPUT parks never accept offers.
    func claimResumeOffer(_ status: UInt32) -> Bool {
        guard intent == "PHONE" || intent == "PAUSE", status >> 8 == intentToken, status & 20 == 20, offeredToken != intentToken else { return false }
        offeredToken = intentToken; return true
    }
    var onHandoff: ((UInt32) -> Void)?
    var onOutput: ((_ supported: Bool, _ computer: Bool) -> Void)?
    var onPacket: ((RelayPacket, Int64) -> Void)?
    var onState: ((String) -> Void)?
    var onReset: (() -> Void)?
    var diagnostics: () -> String = { "" }
    var roundTripMs: Double { bestRTT == .max ? 0 : Double(bestRTT) / 1e6 }

    init(mac: PairedMac, queue: DispatchQueue, hostOverride: String? = nil, port: UInt16 = 5002) {
        self.mac = mac; self.queue = queue; self.hostOverride = hostOverride
        self.port = NWEndpoint.Port(rawValue: port) ?? 5002
    }
    func start() {
        if running && connection != nil { return }
        running = true
        browser?.cancel(); pathMonitor?.cancel()
        let monitor = NWPathMonitor()
        var receivedInitialPath = false
        monitor.pathUpdateHandler = { [weak self, weak monitor] path in
            guard let self, let monitor, self.pathMonitor === monitor, self.running, ["RESUME", "PHONE"].contains(self.intent),
                  UserDefaults.standard.object(forKey: "trustedAutoReconnect") as? Bool != false else { return }
            // NWPathMonitor first reports the existing path immediately. Treat it
            // as a baseline, not a network change that cancels the initial TLS attempt.
            guard receivedInitialPath else { receivedInitialPath = true; return }
            if path.status == .satisfied, self.connection?.state != .ready {
                self.retryTicket += 1
                let old = self.connection; self.connection = nil; old?.cancel()
                self.connect()
            }
        }
        pathMonitor = monitor; monitor.start(queue: queue)
        watchConnection()
        let browser = NWBrowser(for: .bonjour(type: "_audiorelay._tcp", domain: nil), using: .tcp)
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            guard let self, let browser, self.browser === browser, self.running else { return }
            self.discovered = results.first(where: { result in
                if case .service(let name, _, _, _) = result.endpoint {
                    let expected = "AudioRelay-" + self.mac.pin.prefix(8)
                    // Bonjour adds a numeric suffix after a name collision. The full
                    // certificate pin still authenticates the resolved endpoint.
                    return name == expected || name.range(of: "^" + NSRegularExpression.escapedPattern(for: expected) + " [(][2-9][0-9]?[)]$", options: .regularExpression) != nil
                }
                return false
            })?.endpoint
        }
        if hostOverride == nil {
            self.discovered = PairingConfirmation.cachedEndpoint(forPin: mac.pin)
            self.browser = browser; browser.start(queue: queue)
        }
        connect()
    }
    private var stopCompletion: (() -> Void)?
    func stop(completion: (() -> Void)? = nil) {
        stopCompletion = completion
        requestedComputerOutput = nil; outputRequestPing = nil
        guard connection != nil else { suspend(); return }
        setIntent("RELEASE")
        // Keep this transport alive for its correlated release ACK. A lost
        // connection restores the desktop output when its last live listener leaves.
        let ticket = intentToken
        queue.asyncAfter(deadline: .now() + 2) { [self] in
            if intent == "RELEASE", intentToken == ticket { suspend() }
        }
    }
    func suspend() {
        running = false; retryTicket += 1
        healthTimer?.cancel(); healthTimer = nil
        timer?.cancel(); timer = nil; browser?.cancel(); browser = nil
        pathMonitor?.cancel(); pathMonitor = nil
        bluetoothClient?.close(); bluetoothClient = nil; usingBluetooth = false
        opusDecoder = nil
        let old = connection; connection = nil; old?.cancel(); bytes = Data()
        let completed = stopCompletion; stopCompletion = nil; completed?()
    }
    func park(_ reason: String) { setIntent(reason) }
    func resume() {
        watchConnection()
        setIntent("RESUME")
        // Playback may have been rebuilt while this control socket remained
        // connected. Reapply the current destination even when its bits did not change.
        if capabilitiesKnown, connection?.state == .ready {
            onOutput?(controlStatus & 128 != 0, controlStatus & 192 == 192)
        }
        if connection == nil { start() }
    }
    func requestOutput(computer: Bool) {
        requestedComputerOutput = computer; outputRequestPing = nil
        sendOutputRequest()
    }
    func requestOutputIfConnected(computer: Bool) -> Bool {
        guard capabilitiesKnown, connection?.state == .ready, controlStatus & 128 != 0 else { return false }
        requestOutput(computer: computer)
        return true
    }
    private func sendOutputRequest() {
        guard capabilitiesKnown, connection?.state == .ready, outputRequestPing == nil, let computer = requestedComputerOutput else { return }
        guard controlStatus & 128 != 0 else {
            // Legacy companions already stream to phones. An unfulfilled
            // Computer choice must continue suppressing local playback.
            if !computer { requestedComputerOutput = nil }
            return
        }
        let ping = RelayClock.nanoseconds; outputRequestPing = ping
        send("OUTPUT " + (computer ? "COMPUTER" : "PHONE") + "\n")
        send("PING \(ping)\n")
    }
    private func setIntent(_ next: String) {
        guard next != intent || desktopStatus != 0 else { return }
        desktopStatus = 0
        intent = next; intentToken += 1
        sendIntent()
    }
    private func sendIntent() {
        guard capabilitiesKnown, sentToken != intentToken else { return }
        sentToken = intentToken
        if controlStatus & 1 == 0 { send(intent == "RELEASE" ? "ACTIVE 0\n" : "ACTIVE 1\n") }
        else {
            let command = ["RESUME", "RELEASE"].contains(intent) ? "\(intent) \(intentToken)" : "PARK \(intentToken) \(intent)"
            send(command + "\n")
        }
        send("PING \(RelayClock.nanoseconds)\n")
    }
    private func acceptControl(_ status: UInt32, echoedPing: UInt64) {
        let outputChanged = !capabilitiesKnown || (status & 192) != (controlStatus & 192)
        var outputAcknowledged = false
        if let requested = requestedComputerOutput, let ping = outputRequestPing,
           echoedPing == UInt64(ping), status & 128 != 0, (status & 64 != 0) == requested {
            requestedComputerOutput = nil; outputRequestPing = nil; outputAcknowledged = true
        }
        controlStatus = status; capabilitiesKnown = true; sendIntent(); sendOutputRequest()
        onControlStatus?(status)
        if outputChanged || outputAcknowledged { onOutput?(status & 128 != 0, status & 192 == 192) }
        if status >> 8 == intentToken {
            onHandoff?(status)
            if intent == "RELEASE", status & 32 != 0 { suspend() }
        }
    }
    func setCompensation(_ value: Int?) {
        guard value != compensation else { return }; compensation = value
        if let value { send("SYNC \(max(0, min(2000, value)))\n") }
    }
    private func connect() {
        guard running else { return }
        onState?(connections == 0 ? "Connecting to your computer" : "Reconnecting to your computer")
        clockSamples = 0; bestRTT = .max; previousBestRTT = .max; clockWindow = 0; windowSamples = 0; pingCount = 0; bytes = Data()
        opusDecoder?.reset()
        bluetoothClient?.close(); bluetoothClient = nil; usingBluetooth = false
        onPresentationTarget?(0, 0, 0)
        capabilitiesKnown = false; controlStatus = 0; intentToken = 1; sentToken = 0; offeredToken = 0; consumedDesktopRequest = 0; desktopStatus = 0
        sentPhoneVolume = nil
        outputRequestPing = nil // Retry an unacknowledged user choice on the new socket.
        let mode = nextModeOverride ?? (UserDefaults.standard.string(forKey: "transportMode") ?? "auto")
        let forcedOverride = nextModeOverride
        nextModeOverride = nil
        #if os(iOS) && !targetEnvironment(simulator)
        let platform = mac.platform ?? ""
        let macPlatform = platform.isEmpty || platform == "macos" || platform == "mac"
        if hostOverride == nil && (mode == "bluetooth" || mode == "auto") && macPlatform {
            let bt = BluetoothRelayClient(expectedPin: mac.pin)
            bluetoothClient = bt
            let ticket = retryTicket
            bt.onRSSI = { [weak self] rssi in
                self?.queue.async { [weak self] in
                    guard let self, self.usingBluetooth else { return }
                    self.roamer.observeBluetoothRssi(rssi, now: ProcessInfo.processInfo.systemUptime)
                }
            }
            bt.openLoopbackPort(timeoutSeconds: mode == "bluetooth" ? 8.0 : 6.0) { [weak self] localPort in
                guard let self else { return }
                self.queue.async {
                    guard self.running, self.retryTicket == ticket else { bt.close(); return }
                    if let localPort, let nwPort = NWEndpoint.Port(rawValue: localPort) {
                        self.usingBluetooth = true
                        self.openTlsConnection(to: .hostPort(host: "127.0.0.1", port: nwPort))
                    } else {
                        self.bluetoothClient = nil
                        if forcedOverride == "bluetooth" && (UserDefaults.standard.string(forKey: "transportMode") ?? "auto") == "auto" {
                            // Wi-Fi -> BT return failed; bounce straight back to Wi-Fi silently.
                            self.roamer.onBluetoothReturnFailed(now: ProcessInfo.processInfo.systemUptime)
                            self.nextModeOverride = "wifi"
                            self.silentTransportSwitch = true
                            self.connect()
                        } else if mode == "bluetooth" {
                            self.reconnect()
                        } else {
                            let fallback = self.discovered ?? PairingConfirmation.cachedEndpoint(forPin: self.mac.pin) ?? .hostPort(host: .init(self.mac.host), port: self.port)
                            self.openTlsConnection(to: fallback)
                        }
                    }
                }
            }
            return
        }
        #endif
        let endpoint = hostOverride.map { NWEndpoint.hostPort(host: .init($0), port: port) }
            ?? discovered ?? PairingConfirmation.cachedEndpoint(forPin: mac.pin) ?? .hostPort(host: .init(mac.host), port: port)
        openTlsConnection(to: endpoint)
    }

    private func openTlsConnection(to endpoint: NWEndpoint) {
        guard running else { return }
        var identityRejected = false
        let parameters = RelaySecurity.parameters(pin: mac.pin, queue: queue) { identityRejected = true }
        let current = NWConnection(to: endpoint, using: parameters); connection = current
        current.stateUpdateHandler = { [weak self, weak current] state in
            guard let self, let current, self.connection === current, self.running else { return }
            switch state {
            case .ready:
                let wasSilent = self.silentTransportSwitch
                self.silentTransportSwitch = false
                self.retry = 0; self.connections += 1; self.lastReceived = RelayClock.nanoseconds
                if wasSilent { self.acknowledgedConnection = self.connections }
                self.lastAudioPacketAt = 0; self.computerPlayerPaused = false; self.presentationListeners = 1
                self.roamer.onSessionStarted(bluetooth: self.usingBluetooth, now: ProcessInfo.processInfo.systemUptime)
                self.onTransportChanged?(self.usingBluetooth)
                // Pause active Bonjour multicast browsing once connected so AWDL scans do not stall audio.
                self.browser?.cancel(); self.browser = nil
                self.send(self.mac.token + "\nHELLO " + RelayInstallation.identifier + "\nNAME1 " + NearbyDevices.encodedName + "\nSTATS CONTROLS1\nSTATS VOLUME1\nSTATS VOLUME2\nSTATS CONTROLS2\nSTATS PLAYER1\nSTATS OPUS1\n")
                self.send(self.alignmentReport); self.sendPhoneVolume()
                if let value = self.compensation { self.send("SYNC \(value)\n") }
                self.onState?("Getting audio ready"); self.startTimer(); self.receive(current)
            case .failed:
                if identityRejected { self.suspend(); self.onUnavailable?() }
                else { self.reconnect() }
            case .waiting: self.onState?("Waiting for your computer and local network")
            default: break
            }
        }
        current.start(queue: queue)
        let ticket = retryTicket
        queue.asyncAfter(deadline: .now() + 8) { [weak self, weak current] in
            guard let self, let current, self.running, self.retryTicket == ticket, self.connection === current else { return }
            if current.state != .ready { self.reconnect() }
        }
    }
    private func reconnect() {
        guard running, connection != nil || bluetoothClient != nil else { return }
        if !["RESUME", "PHONE", "PAUSE"].contains(intent) || UserDefaults.standard.object(forKey: "trustedAutoReconnect") as? Bool == false {
            suspend(); onUnavailable?(); return
        }
        let nowUptime = ProcessInfo.processInfo.systemUptime
        let mode = UserDefaults.standard.string(forKey: "transportMode") ?? "auto"
        let wasBluetooth = usingBluetooth
        if !silentTransportSwitch && wasBluetooth && mode == "auto" && hostOverride == nil
            && roamer.preferWifiAfterBluetoothDrop(now: nowUptime) {
            roamer.onSwitchingToWifi(now: nowUptime)
            nextModeOverride = "wifi"
            silentTransportSwitch = true
        }
        let silent = silentTransportSwitch
        bluetoothClient?.close(); bluetoothClient = nil; usingBluetooth = false
        let old = connection; connection = nil; old?.cancel(); timer?.cancel(); timer = nil
        bytes = Data()
        if !silent {
            onReset?(); onState?("Reconnecting to your computer")
            retry += 1
        }
        retryTicket += 1; let ticket = retryTicket
        let delay = silent ? 0.05 : min(4, 0.5 * Double(retry))
        queue.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, self.running, self.retryTicket == ticket else { return }; self.connect()
        }
    }
    private func startTimer() {
        timer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now(), repeating: .milliseconds(250))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            let now = RelayClock.nanoseconds
            if now - self.lastReceived > 14_000_000_000 { self.reconnect(); return }
            self.pingCount += 1
            if self.pingCount < 10 || self.pingCount % 4 == 0 {
                self.send("PING \(now)\n")
                if self.pingCount % 4 == 0 { self.send("STATS iPhone " + self.diagnostics().replacingOccurrences(of: "\n", with: " ") + "\n") }
            }
            if self.pingCount % 8 == 0 {
                self.evaluateAutoRoam()
            }
        }
        self.timer = timer; timer.resume()
    }
    private func evaluateAutoRoam() {
        #if os(iOS) && !targetEnvironment(simulator)
        guard running, connection?.state == .ready, intent == "RESUME", controlStatus & 192 != 192, hostOverride == nil else { return }
        let mode = UserDefaults.standard.string(forKey: "transportMode") ?? "auto"
        let platform = (mac.platform ?? "").lowercased()
        let macPlatform = platform.isEmpty || platform == "macos" || platform == "mac"
        guard mode == "auto", macPlatform, !roamProbeActive else { return }
        let solo = presentationListeners < 2
        let nowUptime = ProcessInfo.processInfo.systemUptime
        if usingBluetooth {
            bluetoothClient?.readRSSI()
            let rttMs = bestRTT == .max ? 0 : Double(bestRTT) / 1_000_000.0
            let stallMs: Double = (!computerPlayerPaused && lastAudioPacketAt > 0)
                ? max(0, Double(RelayClock.nanoseconds - lastAudioPacketAt) / 1_000_000.0) : 0
            if roamer.shouldSwitchToWifi(now: nowUptime, rttMs: rttMs, activeStallMs: stallMs, wifiAvailable: true, solo: solo) {
                roamProbeActive = true
                let currentConn = connection
                let targetMac = mac
                Task.detached { [weak self] in
                    let reachable = await PairingConfirmation.probeWifiAvailable(targetMac, hostOverride: nil, timeoutSeconds: 1.4)
                    self?.queue.async { [weak self] in
                        guard let self else { return }
                        self.roamProbeActive = false
                        let t = ProcessInfo.processInfo.systemUptime
                        guard self.running, self.connection === currentConn, self.usingBluetooth,
                              (UserDefaults.standard.string(forKey: "transportMode") ?? "auto") == "auto" else { return }
                        if reachable {
                            self.roamer.onSwitchingToWifi(now: t)
                            self.nextModeOverride = "wifi"
                            self.silentTransportSwitch = true
                            self.reconnect()
                        } else {
                            self.roamer.onWifiProbeFailed(now: t)
                        }
                    }
                }
            }
        } else if roamer.shouldProbeBluetooth(now: nowUptime, solo: solo) {
            roamProbeActive = true
            let currentConn = connection
            BluetoothRelayClient.probeSignal(expectedPin: mac.pin, timeoutSeconds: 1.2) { [weak self] rssi in
                self?.queue.async { [weak self] in
                    guard let self else { return }
                    self.roamProbeActive = false
                    let t = ProcessInfo.processInfo.systemUptime
                    let ready = self.roamer.recordBluetoothProbe(rssi: rssi, now: t)
                    if ready, self.running, self.connection === currentConn, !self.usingBluetooth,
                       (UserDefaults.standard.string(forKey: "transportMode") ?? "auto") == "auto" {
                        self.nextModeOverride = "bluetooth"
                        self.silentTransportSwitch = true
                        self.reconnect()
                    }
                }
            }
        }
        #endif
    }
    private func send(_ text: String) {
        guard let current = connection else { return }
        current.send(content: Data(text.utf8), completion: .contentProcessed({ [weak self, weak current] error in
            guard let self, let current, self.connection === current else { return }
            if error != nil { self.reconnect() }
        }))
    }
    private func receive(_ current: NWConnection) {
        current.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self, weak current] data, _, finished, error in
            guard let self, let current, self.connection === current, self.running else { return }
            if let data, !data.isEmpty {
                self.lastReceived = RelayClock.nanoseconds; self.bytes.append(data)
                guard self.parse() else { self.reconnect(); return }
            }
            if finished || error != nil { self.reconnect(); return }
            self.receive(current)
        }
    }
    private func parse() -> Bool {
        guard bytes.count <= 262144 else { return false }
        while bytes.count >= 24 {
            let magic: UInt32 = integer(at: 0)
            if magic == 0x34435342 {
                let target: UInt32 = integer(at: 4)
                let listeners: UInt32 = integer(at: 8), capable: UInt32 = integer(at: 12)
                guard target <= 2000, listeners <= 4, capable <= listeners else { return false }
                presentationListeners = Int(listeners)
                bytes.consumePrefix(24); onPresentationTarget?(Int(target), Int(listeners), Int(capable)); continue
            }
            if magic == 0x31455342 {
                let code: UInt32 = integer(at: 4)
                guard code == 1 else { return false }
                suspend(); onGroupFull?(); return true
            }
            if magic == 0x33435342 {
                let value: UInt32 = integer(at: 4)
                guard let volume = ComputerVolume(wireValue: value) else { return false }
                onComputerVolume?(volume); bytes.consumePrefix(24); continue
            }
            if magic == 0x32435342 {
                let command: UInt32 = integer(at: 4)
                let request = claimDesktopCommand(command)
                bytes.consumePrefix(24)
                switch request {
                case .disconnect: onDesktopDisconnect?()
                case .resume: onDesktopPlayback?(true)
                case .pause: onDesktopPlayback?(false)
                case nil: break
                }
                continue
            }
            if magic == 0x36435342 {
                // Sent only after STATS PLAYER1: bit 0 means the computer is producing sound.
                let state: UInt32 = integer(at: 4)
                guard state <= 1 else { return false }
                computerPlayerPaused = (state == 0)
                bytes.consumePrefix(24); onPlayerState?(state == 1); continue
            }
            if magic == 0x35435342 {
                // Sent only after STATS VOLUME2: set this phone's own media volume.
                let level: UInt32 = integer(at: 4)
                guard level <= 1000 else { return false }
                bytes.consumePrefix(24); onPhoneVolumeRequest?(Int(level)); continue
            }
            if magic == 0x31435342 {
                let status: UInt32 = integer(at: 4)
                let sent: UInt64 = integer(at: 8), server: UInt64 = integer(at: 16)
                let now = RelayClock.nanoseconds, roundTrip = now - Int64(clamping: sent)
                if roundTrip >= 0 && roundTrip <= 1_000_000_000 {
                    if now - clockWindow > 30_000_000_000 {
                        if bestRTT != .max { previousBestRTT = bestRTT }
                        bestRTT = .max; windowSamples = 0; clockWindow = now
                    }
                    windowSamples += 1
                    let acceptAfterRollover = previousBestRTT == .max
                        || roundTrip <= previousBestRTT + 12_000_000
                        || windowSamples >= 5
                    if roundTrip < bestRTT && acceptAfterRollover {
                        bestRTT = roundTrip; clockOffset = Int64(clamping: sent) + roundTrip / 2 - Int64(clamping: server)
                    }
                    clockSamples += 1
                }
                lastTrafficAt = RelayClock.nanoseconds
                bytes.consumePrefix(24); acceptControl(status, echoedPing: sent); continue
            }
            if magic == 0x32415342 {
                let sequence: UInt32 = integer(at: 4), rate: UInt32 = integer(at: 8)
                let expectedFrames: UInt16 = integer(at: 12), payloadBytes: UInt16 = integer(at: 14)
                let captured: UInt64 = integer(at: 16)
                guard rate == 48000, (120...2880).contains(Int(expectedFrames)),
                      (1...1500).contains(Int(payloadBytes)), captured <= UInt64(Int64.max) else { return false }
                let length = 24 + Int(payloadBytes)
                guard bytes.count >= length else { return true }
                let opusPayload = Data(bytes.dropFirst(24).prefix(Int(payloadBytes)))
                bytes.consumePrefix(length)
                if opusDecoder == nil { opusDecoder = OpusDecoder48k() }
                if let pcm = opusDecoder?.decode(opusPayload, expectedFrames: Int(expectedFrames)), !pcm.isEmpty {
                    let decodedFrames = UInt32(pcm.count / 4)
                    if clockSamples >= 3, intent == "RESUME", capabilitiesKnown, requestedComputerOutput != true, controlStatus & 192 != 192,
                       controlStatus & 1 == 0 || (controlStatus >> 8 == intentToken && controlStatus & 4 == 0) {
                        lastTrafficAt = RelayClock.nanoseconds; lastAudioPacketAt = lastTrafficAt
                        onPacket?(RelayPacket(sequence: sequence, rate: rate, frames: decodedFrames, capturedAt: Int64(captured), pcm: pcm), clockOffset)
                    }
                }
                continue
            }
            guard magic == 0x31415342 else { return false }
            let sequence: UInt32 = integer(at: 4), rate: UInt32 = integer(at: 8), frames: UInt32 = integer(at: 12)
            let captured: UInt64 = integer(at: 16)
            if frames == 0 && captured == 0 && rate == 48000 { lastTrafficAt = RelayClock.nanoseconds; bytes.consumePrefix(24); continue }
            guard (rate == 48000 || rate == 44100), frames > 0, frames <= 8192, captured <= UInt64(Int64.max) else { return false }
            let length = 24 + Int(frames) * 4
            guard bytes.count >= length else { return true }
            let pcm = Data(bytes.dropFirst(24).prefix(Int(frames) * 4)); bytes.consumePrefix(length)
            if clockSamples >= 3, intent == "RESUME", capabilitiesKnown, requestedComputerOutput != true, controlStatus & 192 != 192,
               controlStatus & 1 == 0 || (controlStatus >> 8 == intentToken && controlStatus & 4 == 0) {
                lastTrafficAt = RelayClock.nanoseconds; lastAudioPacketAt = lastTrafficAt
                onPacket?(RelayPacket(sequence: sequence, rate: rate, frames: frames, capturedAt: Int64(captured), pcm: pcm), clockOffset)
            }
        }
        return true
    }
    private func integer<T: FixedWidthInteger>(at offset: Int) -> T {
        bytes.withUnsafeBytes { T(littleEndian: $0.loadUnaligned(fromByteOffset: offset, as: T.self)) }
    }
}
