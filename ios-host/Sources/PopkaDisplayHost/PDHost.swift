import CoreMedia
import CryptoKit
import Foundation
import Network
import ObjectiveC
import PDLoader
import ReplayKit
import UIKit
import VideoToolbox

public struct PDTouchEvent {
    public let sequence: UInt32
    public let kind: UInt8
    public let phase: UInt8
    public let x: Int16
    public let y: Int16
    public let deltaX: Int16
    public let deltaY: Int16
}

/// Notification for an integration-specific input adapter. This does not synthesize UIKit touches.
public extension Notification.Name {
    static let popkaDisplayTouch = Notification.Name("PopkaDisplayHost.Touch")
}

private struct PDVideoFrame {
    let id: UInt32
    let displayTime: UInt64
    let data: Data
    let keyFrame: Bool
}

private enum PDPairStage { case waitingCommit, waitingReveal, waitingCode, waitingDone }
private struct PDPairState {
    var stage: PDPairStage
    let ephemeral: P256.KeyAgreement.PrivateKey
    let tabletStatic: Data
    var commitment: Data?
    var tabletEphemeral: Data?
    var code = ""
    var confirmKey = Data()
    var wrongEntries = 0
}

public final class PDHost: NSObject {
    public static let shared = PDHost()

    private let queue = DispatchQueue(label: "popkadisplay.host.state")
    private let captureQueue = DispatchQueue(label: "popkadisplay.host.capture", qos: .userInteractive)
    private let touchQueue = DispatchQueue(label: "popkadisplay.host.touch", qos: .userInteractive)
    private let discovery = PDDiscovery()

    private var installed = false
    private var started = false
    private var session = UInt16.random(in: 1...UInt16.max)
    private var ephemeral = P256.KeyAgreement.PrivateKey()
    private var tx: PDAEAD?
    private var rx: PDAEAD?
    private var txCounter: UInt64 = 0
    private var secure = false

    // Dedicated fast touch flow: separate NWConnection, serial crypto queue,
    // independent AEAD keys and packet counters from the video/control transport.
    private var fastTx: PDAEAD?
    private var fastRx: PDAEAD?
    private var fastTxCounter: UInt64 = 0
    private var fastSession: UInt16 = 0
    private var fastLastSequence: UInt32?
    private var fastTransportReady = false
    private var fastReady = false
    private var fastSourceWidth: UInt16 = 0
    private var fastSourceHeight: UInt16 = 0
    private var forcePairing = false
    private var tabletStatic: Data?
    private var tabletEphemeral: Data?
    private var tabletName = "Android tablet"
    private var pair: PDPairState?
    private var helloTimer: DispatchSourceTimer?
    private var pingTimer: DispatchSourceTimer?
    private var pairTimer: DispatchSourceTimer?
    private var captureObserver: NSObjectProtocol?
    private var encoder: PDVideoEncoder?
    private var encoderWidth = 0
    private var encoderHeight = 0
    private var tabletWidth: UInt16 = 0
    private var tabletHeight: UInt16 = 0
    private var nextFrame: UInt32 = 0
    private var frameCache: [UInt32: PDVideoFrame] = [:]
    private var frameOrder: [UInt32] = []
    private var discoveredDevices: [(name: String, endpoint: NWEndpoint)] = []
    private var connectionMenuPresented = false
    private var lastPresentedDeviceNames: String?
    private static let savedReceiverIPKey = "PopkaDisplay.savedReceiverIPv4"

    private override init() { super.init() }

    fileprivate func install() {
        DispatchQueue.main.async {
            guard !self.installed else { return }
            self.installed = true
            self.captureObserver = NotificationCenter.default.addObserver(
                forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main
            ) { [weak self] _ in self?.startIfNeeded() }

            if UIApplication.shared.applicationState == .active { self.startIfNeeded() }
            NSLog("[PopkaDisplayHost] tweak loaded in %@", Bundle.main.bundleIdentifier ?? "guest")
        }
    }

    private func startIfNeeded() {
        queue.async {
            guard !self.started else { return }
            self.started = true
            self.discovery.onDatagram = { [weak self] data in self?.queue.async { self?.receive(data) } }
            self.discovery.onReady = { [weak self] in self?.queue.async { self?.sendHello() } }
            self.discovery.onFastReady = { [weak self] in
                self?.touchQueue.async {
                    guard let self else { return }
                    self.fastTransportReady = true
                    self.sendFastHelloIfNeeded()
                }
            }
            self.discovery.onFastDatagram = { [weak self] data in
                self?.touchQueue.async { self?.receiveFast(data) }
            }
            self.discovery.onFastFailed = { error in
                NSLog("[PopkaDisplayHost] fast touch transport unavailable: %@", error)
                DispatchQueue.main.async { PDTouchCancelAll() }
            }
            self.discovery.onConnectionFailed = { [weak self] error in
                DispatchQueue.main.async {
                    guard let self else { return }
                    PDTouchCancelAll()
                    self.connectionMenuPresented = false
                    self.lastPresentedDeviceNames = nil
                    self.presentDevicePicker(self.discoveredDevices, notice: "Не удалось подключиться: \(error)")
                }
            }
            self.discovery.onDevicesChanged = { [weak self] devices in
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.discoveredDevices = devices
                    if !devices.isEmpty { self.presentDevicePicker(devices) }
                }
            }
            self.discovery.start()
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
                guard let self, self.discoveredDevices.isEmpty, !self.connectionMenuPresented else { return }
                self.presentDevicePicker([])
            }
            self.startTimers()
            self.startReplayCapture()
            self.sendHello()
        }
    }

    private func startTimers() {
        let hello = DispatchSource.makeTimerSource(queue: queue)
        hello.schedule(deadline: .now() + .seconds(1), repeating: .seconds(1))
        hello.setEventHandler { [weak self] in self?.sendHello() }
        hello.resume()
        helloTimer = hello

        let ping = DispatchSource.makeTimerSource(queue: queue)
        ping.schedule(deadline: .now() + .milliseconds(20), repeating: .milliseconds(20))
        ping.setEventHandler { [weak self] in
            guard let self, self.secure else { return }
            var body = PDWriter(); body.u64(PDWire.uptimeNanoseconds())
            self.sendEncrypted(.ping, body: body.data)
        }
        ping.resume()
        pingTimer = ping
    }

    private func startReplayCapture() {
        DispatchQueue.main.async {
        let recorder = RPScreenRecorder.shared()
        guard recorder.isAvailable else {
            NSLog("[PopkaDisplayHost] ReplayKit screen capture is unavailable in this guest process")
            return
        }
        recorder.startCapture(handler: { [weak self] sampleBuffer, sampleType, error in
            guard let self else { return }
            if let error {
                NSLog("[PopkaDisplayHost] ReplayKit: %@", String(describing: error))
                return
            }
            guard sampleType == .video, CMSampleBufferIsValid(sampleBuffer),
                  let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
            self.captureQueue.async {
                let width = CVPixelBufferGetWidth(pixelBuffer)
                let height = CVPixelBufferGetHeight(pixelBuffer)
                if self.encoder == nil || self.encoderWidth != width || self.encoderHeight != height {
                    self.encoder = nil
                    do {
                        let enc = try PDVideoEncoder(width: width, height: height)
                        enc.onOutput = { [weak self] frameID, displayTime, data, key in
                            self?.queue.async { self?.sendVideoFrame(PDVideoFrame(id: frameID, displayTime: displayTime, data: data, keyFrame: key)) }
                        }
                        enc.onDrop = { id in NSLog("[PopkaDisplayHost] encoder dropped frame %u", id) }
                        self.encoder = enc
                        self.encoderWidth = width
                        self.encoderHeight = height
                    } catch {
                        NSLog("[PopkaDisplayHost] encoder creation failed: %@", String(describing: error))
                        return
                    }
                }
                let id = self.nextFrame
                self.nextFrame &+= 1
                let displayTime = PDWire.uptimeNanoseconds()
                self.encoder?.encode(pixelBuffer, frameID: id, displayTime: displayTime,
                                     pts: CMSampleBufferGetPresentationTimeStamp(sampleBuffer))
            }
        }, completionHandler: { error in
            if let error {
                NSLog("[PopkaDisplayHost] cannot start ReplayKit: %@", String(describing: error))
            } else {
                NSLog("[PopkaDisplayHost] ReplayKit capture started")
            }
        })
        }
    }

    private func sendFastHelloIfNeeded() {
        guard fastTransportReady, !fastReady, fastSession != 0, let fastTx else { return }
        var body = PDWriter(); body.u32(1)
        sendFastEncrypted(.fastHello, body: body.data, using: fastTx)
    }

    private func sendFastEncrypted(_ type: PDMessage, body: Data, using cipher: PDAEAD) {
        fastTxCounter &+= 1
        let header = PDWire.header(type, flags: 0, session: fastSession)
        var counter = PDWriter(); counter.u64(fastTxCounter)
        let aad = header + counter.data
        guard let sealed = try? cipher.seal(counter: fastTxCounter, aad: aad, plaintext: body) else { return }
        discovery.sendFast(aad + sealed)
    }

    /// Runs on touchQueue, never on the video/control queue.
    private func receiveFast(_ packet: Data) {
        guard packet.count >= 32,
              packet.pdU32(0) == PDWire.magic,
              packet.pdU16(6) == fastSession,
              let type = PDMessage(rawValue: packet.pdU8(4)),
              let fastRx else { return }
        let counter = packet.pdU64(8)
        let aad = packet.pdSlice(0..<16)
        guard let body = fastRx.open(counter: counter, aad: aad, sealed: packet.pdSlice(16..<packet.count)) else { return }

        switch type {
        case .fastAck:
            guard body.count >= 4, body.pdU32(0) == 1 else { return }
            if !fastReady {
                fastReady = true
                NSLog("[PopkaDisplayHost] fast touch channel ready (10 contacts)")
            }
        case .fastTouch:
            guard fastReady, body.count >= 16 else { return }
            let sequence = body.pdU32(0)
            if let previous = fastLastSequence {
                let advance = sequence &- previous
                guard advance > 0, advance < 0x8000_0000 else { return }
            }
            fastLastSequence = sequence
            let count = Int(body.pdU8(12))
            guard count > 0, count <= 10, body.count >= 16 + count * 6 else { return }
            let points = body.pdSlice(16..<(16 + count * 6))
            let width = fastSourceWidth, height = fastSourceHeight
            DispatchQueue.main.async {
                let result = points.withUnsafeBytes { raw -> Int32 in
                    guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return 0 }
                    return PDTouchInjectMulti(base, UInt8(count), width, height)
                }
                if result == 0 {
                    NSLog("[PopkaDisplayHost] multi-touch frame was not injected (window/SPI unavailable)")
                }
            }
        default:
            break
        }
    }

    private func sendHello() {
        guard started else { return }
        var body = PDWriter()
        body.u32(PDWire.version)
        body.bytes(PDCrypto.identityPublic)
        body.bytes(ephemeral.publicKey.x963Representation)
        let name = UIDevice.current.name.isEmpty ? "iPhone" : UIDevice.current.name
        let nameBytes = Data(name.utf8.prefix(32))
        body.u8(UInt8(nameBytes.count))
        body.bytes(nameBytes)
        if nameBytes.count < 32 { body.bytes(Data(repeating: 0, count: 32 - nameBytes.count)) }
        let flags: UInt8 = forcePairing ? 1 : 0
        discovery.send(PDWire.packet(.hello, flags: flags, session: session, body: body.data))
        touchQueue.async { self.sendFastHelloIfNeeded() }
    }

    private func rekey() {
        session = UInt16.random(in: 1...UInt16.max)
        ephemeral = P256.KeyAgreement.PrivateKey()
        tx = nil; rx = nil; txCounter = 0; secure = false
        tabletEphemeral = nil
        touchQueue.async {
            self.fastTx = nil; self.fastRx = nil
            self.fastTxCounter = 0; self.fastSession = 0
            self.fastLastSequence = nil
            self.fastReady = false
        }
    }

    private func receive(_ packet: Data) {
        guard packet.count >= 8, packet.pdU32(0) == PDWire.magic,
              let type = PDMessage(rawValue: packet.pdU8(4)),
              packet.pdU16(6) == session else { return }

        if type == .mode {
            guard packet.count >= 165 else { return }
            let width = packet.pdU16(8), height = packet.pdU16(10)
            tabletWidth = width
            tabletHeight = height
            let nameBytes = packet.pdSlice(20..<34).prefix { $0 != 0 }
            tabletName = String(decoding: nameBytes, as: UTF8.self)
            let status = packet.pdU8(34)
            let tabletKey = packet.pdSlice(35..<100)
            let tabletE = packet.pdSlice(100..<165)
            guard tabletKey.count == 65, tabletE.count == 65 else { return }
            tabletStatic = tabletKey
            if secure, tabletEphemeral == tabletE {
                // Screen rotation can update MODE dimensions without changing session keys.
                touchQueue.async {
                    self.fastSourceWidth = width
                    self.fastSourceHeight = height
                }
                return
            }
            if status == 0, PDPairedStore.shared.contains(tabletKey), !forcePairing {
                guard let keys = PDCrypto.sessionKeys(hostStatic: PDCrypto.identity, hostEphemeral: ephemeral,
                                                      tabletStatic: tabletKey, tabletEphemeral: tabletE, session: session) else {
                    NSLog("[PopkaDisplayHost] invalid P-256 Mode key")
                    return
                }
                tx = PDAEAD(key: keys.pdSlice(0..<32), direction: 1)
                rx = PDAEAD(key: keys.pdSlice(32..<64), direction: 2)
                txCounter = 0
                tabletEphemeral = tabletE
                secure = true

                // Match Android Keys.hkdf: independent directional subkeys and
                // counters keep touch traffic out of the video AEAD replay window.
                var sessionBytes = PDWriter(); sessionBytes.u16(session)
                let touchSalt = PDCrypto.sha256(Data("PopkaDisplay p256 touch channel v1".utf8) + sessionBytes.data)
                let touchKeys = PDCrypto.hkdf(ikm: keys, salt: touchSalt, info: "touch keys", count: 64)
                touchQueue.async {
                    self.fastTx = PDAEAD(key: touchKeys.pdSlice(0..<32), direction: 3)
                    self.fastRx = PDAEAD(key: touchKeys.pdSlice(32..<64), direction: 4)
                    self.fastTxCounter = 0
                    self.fastSession = self.session
                    self.fastLastSequence = nil
                    self.fastSourceWidth = width
                    self.fastSourceHeight = height
                    self.fastReady = false
                    self.sendFastHelloIfNeeded()
                }
                NSLog("[PopkaDisplayHost] secure session %04x with %@ (%ux%u)", session, tabletName, width, height)
                encoder?.requestKeyFrame()
                return
            }
            if status == 0, !PDPairedStore.shared.contains(tabletKey), !forcePairing {
                forcePairing = true
                rekey()
                sendHello()
                return
            }
            if !secure { beginPairing(tabletKey) }
            return
        }

        if type == .pairCommit {
            guard packet.count >= 40, var state = pair, state.stage == .waitingCommit else { return }
            state.commitment = packet.pdSlice(8..<40)
            state.stage = .waitingReveal
            pair = state
            sendPairStep()
            return
        }

        if type == .pairReveal {
            guard packet.count >= 73, var state = pair, state.stage == .waitingReveal else { return }
            let revealed = packet.pdSlice(8..<73)
            let expected = PDCrypto.sha256(Data("PopkaDisplay p256 commit v1".utf8) + revealed)
            guard expected == state.commitment,
                  let material = PDCrypto.pairingMaterial(hostStatic: PDCrypto.identity,
                                                          hostEphemeral: state.ephemeral,
                                                          tabletStatic: state.tabletStatic,
                                                          tabletEphemeral: revealed) else {
                abortPairing("Tablet key did not match its commitment")
                return
            }
            state.tabletEphemeral = revealed
            state.code = material.code
            state.confirmKey = material.confirmKey
            state.stage = .waitingCode
            pair = state
            presentPairCodePrompt()
            return
        }

        if type == .pairDone {
            guard packet.count >= 41, let state = pair, state.stage == .waitingDone else { return }
            let ok = packet.pdU8(8) == 1
            let mac = packet.pdSlice(9..<41)
            if ok, mac == PDCrypto.hmac(key: state.confirmKey, text: "pi ok") {
                PDPairedStore.shared.add(state.tabletStatic, name: tabletName)
                pair = nil
                pairTimer?.cancel(); pairTimer = nil
                forcePairing = false
                NSLog("[PopkaDisplayHost] paired with %@", tabletName)
                rekey()
                sendHello()
            } else {
                abortPairing("Android receiver rejected pairing confirmation")
            }
            return
        }

        guard secure, packet.count >= 32 else { return }
        let counter = packet.pdU64(8)
        let aad = packet.pdSlice(0..<16)
        guard let plain = rx?.open(counter: counter, aad: aad, sealed: packet.pdSlice(16..<packet.count)) else { return }
        handleSecure(type, flags: packet.pdU8(5), body: plain)
    }

    private func beginPairing(_ tabletKey: Data) {
        guard pair == nil else { return }
        let state = PDPairState(stage: .waitingCommit, ephemeral: P256.KeyAgreement.PrivateKey(),
                                tabletStatic: tabletKey)
        pair = state
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now(), repeating: .milliseconds(300))
        timer.setEventHandler { [weak self] in self?.sendPairStep() }
        timer.resume()
        pairTimer = timer
        NSLog("[PopkaDisplayHost] pairing requested; enter the code shown on the Android tablet")
    }

    private func sendPairStep() {
        guard let state = pair else { return }
        switch state.stage {
        case .waitingCommit:
            discovery.send(PDWire.packet(.pairStart, session: session))
        case .waitingReveal:
            discovery.send(PDWire.packet(.pairKey, session: session, body: state.ephemeral.publicKey.x963Representation))
        case .waitingCode:
            break
        case .waitingDone:
            let macOK = PDCrypto.hmac(key: state.confirmKey, text: "mac ok")
            discovery.send(PDWire.packet(.pairConfirm, session: session, body: macOK))
        }
    }

    private func presentDevicePicker(_ devices: [(name: String, endpoint: NWEndpoint)], notice: String? = nil) {
        guard !connectionMenuPresented else { return }
        let names = devices.map(\.name).joined(separator: "|")
        let identity = devices.isEmpty ? "__no_devices__" : names
        guard identity != lastPresentedDeviceNames else { return }
        lastPresentedDeviceNames = identity
        guard let controller = Self.topViewController(),
              !(controller is UIAlertController) else {
            lastPresentedDeviceNames = nil
            NSLog("[PopkaDisplayHost] cannot show receiver picker; no active guest view controller")
            return
        }

        connectionMenuPresented = true
        let savedIP = UserDefaults.standard.string(forKey: Self.savedReceiverIPKey)
        let message: String
        if let notice {
            message = "\(notice)\n\nВыберите найденный планшет или введите его текущий IPv4-адрес вручную."
        } else if devices.isEmpty {
            message = "Автопоиск не нашёл планшет. Можно ввести его текущий IP-адрес вручную, например 172.20.10.2."
        } else {
            message = "Найдено планшетов: \(devices.count). Выберите устройство или подключитесь по IP."
        }
        let alert = UIAlertController(
            title: "PopkaDisplay — выбор планшета",
            message: message,
            preferredStyle: .actionSheet
        )
        for device in devices {
            alert.addAction(UIAlertAction(title: device.name, style: .default) { [weak self] _ in
                guard let self else { return }
                self.connectionMenuPresented = false
                self.queue.async { self.discovery.connect(to: device.endpoint) }
            })
        }
        if let savedIP, Self.isValidIPv4(savedIP) {
            alert.addAction(UIAlertAction(title: "Подключиться к сохранённому IP: \(savedIP)", style: .default) { [weak self] _ in
                self?.connectionMenuPresented = false
                self?.connectToReceiver(savedIP)
            })
        }
        alert.addAction(UIAlertAction(title: "Ввести IP-адрес вручную…", style: .default) { [weak self] _ in
            self?.connectionMenuPresented = false
            self?.promptManualReceiverIP()
        })
        alert.addAction(UIAlertAction(title: "Повторить поиск", style: .default) { [weak self] _ in
            guard let self else { return }
            self.connectionMenuPresented = false
            self.lastPresentedDeviceNames = nil
            self.discoveredDevices = []
            self.queue.async { self.discovery.refresh() }
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
                guard let self, self.discoveredDevices.isEmpty, !self.connectionMenuPresented else { return }
                self.presentDevicePicker(self.discoveredDevices)
            }
        })
        alert.addAction(UIAlertAction(title: "Позже", style: .cancel) { [weak self] _ in
            self?.connectionMenuPresented = false
        })
        if let popover = alert.popoverPresentationController {
            popover.sourceView = controller.view
            popover.sourceRect = CGRect(x: controller.view.bounds.midX, y: controller.view.bounds.midY, width: 1, height: 1)
        }
        controller.present(alert, animated: true)
    }

    private func promptManualReceiverIP(prefill: String? = nil) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
            guard let self, let controller = Self.topViewController(),
                  !(controller is UIAlertController) else {
                NSLog("[PopkaDisplayHost] cannot show manual IP prompt; no active guest view controller")
                return
            }
            let alert = UIAlertController(
                title: "Подключение к планшету",
                message: "Введите текущий IPv4-адрес Android-планшета. Например: 172.20.10.2",
                preferredStyle: .alert
            )
            alert.addTextField { field in
                field.keyboardType = .numbersAndPunctuation
                field.autocorrectionType = .no
                field.autocapitalizationType = .none
                field.placeholder = "172.20.10.2"
                field.text = prefill ?? UserDefaults.standard.string(forKey: Self.savedReceiverIPKey)
            }
            alert.addAction(UIAlertAction(title: "Подключить", style: .default) { [weak self, weak alert] _ in
                let value = alert?.textFields?.first?.text ?? ""
                let ip = value.trimmingCharacters(in: .whitespacesAndNewlines)
                guard Self.isValidIPv4(ip) else {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                        self?.promptManualReceiverIP(prefill: value)
                    }
                    return
                }
                self?.connectToReceiver(ip)
            })
            alert.addAction(UIAlertAction(title: "Отмена", style: .cancel))
            controller.present(alert, animated: true)
        }
    }

    private func connectToReceiver(_ address: String) {
        let ip = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.isValidIPv4(ip) else {
            promptManualReceiverIP(prefill: address)
            return
        }
        UserDefaults.standard.set(ip, forKey: Self.savedReceiverIPKey)
        NSLog("[PopkaDisplayHost] connecting to Android receiver at %@:%u", ip, PDWire.port)
        queue.async { self.discovery.connect(toIPv4Address: ip) }
    }

    private static func isValidIPv4(_ address: String) -> Bool {
        let parts = address.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        return parts.allSatisfy { part in
            guard !part.isEmpty, part.allSatisfy({ $0.isNumber }),
                  let value = Int(part) else { return false }
            return (0...255).contains(value)
        }
    }

    private func presentPairCodePrompt() {
        DispatchQueue.main.async {
            guard let controller = Self.topViewController() else {
                NSLog("[PopkaDisplayHost] cannot show pairing prompt; no active guest view controller")
                return
            }
            let alert = UIAlertController(
                title: "Pair PopkaDisplay",
                message: "Enter the 6-digit code displayed on the Android tablet.",
                preferredStyle: .alert
            )
            alert.addTextField { field in
                field.keyboardType = .numberPad
                field.placeholder = "000000"
                field.textContentType = .oneTimeCode
                field.maxLength(6)
            }
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { [weak self] _ in
                self?.queue.async { self?.abortPairing("Pairing cancelled by user") }
            })
            alert.addAction(UIAlertAction(title: "Pair", style: .default) { [weak self, weak alert] _ in
                let value = alert?.textFields?.first?.text ?? ""
                self?.queue.async { self?.submitPairCode(value) }
            })
            controller.present(alert, animated: true)
        }
    }

    private func submitPairCode(_ text: String) {
        guard var state = pair, state.stage == .waitingCode else { return }
        let digits = String(text.filter { $0.isNumber }.prefix(6))
        guard digits == state.code else {
            state.wrongEntries += 1
            pair = state
            if state.wrongEntries >= 3 {
                abortPairing("The pairing code did not match three times")
            } else {
                DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(250)) { [weak self] in self?.presentPairCodePrompt() }
            }
            return
        }
        state.stage = .waitingDone
        pair = state
        sendPairStep()
    }

    private func abortPairing(_ reason: String) {
        discovery.send(PDWire.packet(.pairAbort, session: session))
        pair = nil
        pairTimer?.cancel(); pairTimer = nil
        NSLog("[PopkaDisplayHost] pairing stopped: %@", reason)
        forcePairing = false
    }

    private func sendEncrypted(_ type: PDMessage, flags: UInt8 = 0, body: Data) {
        guard secure, let tx else { return }
        txCounter &+= 1
        let header = PDWire.header(type, flags: flags, session: session)
        var counter = PDWriter(); counter.u64(txCounter)
        let aad = header + counter.data
        guard let sealed = try? tx.seal(counter: txCounter, aad: aad, plaintext: body) else { return }
        discovery.send(aad + sealed)
    }

    private func handleSecure(_ type: PDMessage, flags: UInt8, body: Data) {
        switch type {
        case .recover:
            encoder?.requestKeyFrame()
            NSLog("[PopkaDisplayHost] receiver requested recovery (keyframe=%d)", flags & 1)
        case .nack:
            guard body.count >= 8 else { return }
            let frameID = body.pdU32(0)
            let count = Int(body.pdU16(4))
            guard let frame = frameCache[frameID] else { return }
            if count == 0 {
                let total = (frame.data.count + PDWire.payload - 1) / PDWire.payload
                for index in 0..<total { sendVideoChunk(frame, index: index, retransmit: true) }
            } else {
                for i in 0..<min(count, (body.count - 8) / 4) {
                    let first = Int(body.pdU16(8 + i * 4))
                    let length = Int(body.pdU16(10 + i * 4))
                    let total = (frame.data.count + PDWire.payload - 1) / PDWire.payload
                    let end = length == 0 ? total : min(total, first + length)
                    if first >= 0, first < total, end > first {
                        for index in first..<end { sendVideoChunk(frame, index: index, retransmit: true) }
                    }
                }
            }
        case .touch:
            guard body.count >= 24 else { return }
            let event = PDTouchEvent(
                sequence: body.pdU32(0),
                kind: body.pdU8(4),
                phase: body.pdU8(5),
                x: Int16(bitPattern: body.pdU16(6)),
                y: Int16(bitPattern: body.pdU16(8)),
                deltaX: Int16(bitPattern: body.pdU16(10)),
                deltaY: Int16(bitPattern: body.pdU16(12))
            )
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: .popkaDisplayTouch, object: event)
                let ok = PDTouchInject(event.kind, event.phase, event.x, event.y,
                                       event.deltaX, event.deltaY,
                                       self.tabletWidth, self.tabletHeight)
                if ok == 0 {
                    NSLog("[PopkaDisplayHost] touch %u/%u was not injected (window/API unavailable)",
                          event.kind, event.phase)
                }
            }
        case .report:
            // Report is accepted for diagnostics. LTR acknowledgement is not part of this first iOS port.
            break
        case .pong:
            break
        default:
            break
        }
    }

    private func sendVideoFrame(_ frame: PDVideoFrame) {
        guard secure, !frame.data.isEmpty, frame.data.count <= (16 << 20) else { return }
        frameCache[frame.id] = frame
        frameOrder.append(frame.id)
        while frameOrder.count > 64 {
            let old = frameOrder.removeFirst()
            frameCache.removeValue(forKey: old)
        }
        let count = (frame.data.count + PDWire.payload - 1) / PDWire.payload
        guard count > 0, count <= Int(UInt16.max) else { return }
        for index in 0..<count { sendVideoChunk(frame, index: index, retransmit: false) }
    }

    private func sendVideoChunk(_ frame: PDVideoFrame, index: Int, retransmit: Bool) {
        let total = (frame.data.count + PDWire.payload - 1) / PDWire.payload
        guard index >= 0, index < total else { return }
        let start = index * PDWire.payload
        let end = min(frame.data.count, start + PDWire.payload)
        var body = PDWriter()
        body.u32(frame.id)
        body.u16(UInt16(index))
        body.u16(UInt16(total))
        body.u32(UInt32(frame.data.count))
        body.u64(frame.displayTime)
        body.bytes(frame.data.subdata(in: start..<end))
        let flags: UInt8 = (frame.keyFrame ? 1 : 0) | (retransmit ? 4 : 0)
        sendEncrypted(.video, flags: flags, body: body.data)
    }

    private static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let root = scenes.first(where: { $0.activationState == .foregroundActive })?.windows.first(where: \.isKeyWindow)?.rootViewController
        var top = root
        while let presented = top?.presentedViewController { top = presented }
        if let navigation = top as? UINavigationController { return navigation.visibleViewController }
        if let tabs = top as? UITabBarController { return tabs.selectedViewController }
        return top
    }
}

private extension UITextField {
    func maxLength(_ length: Int) {
        addTarget(self, action: #selector(limitLength), for: .editingChanged)
        objc_setAssociatedObject(self, &PDMaxLengthKey.value, length, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
    }

    @objc func limitLength() {
        let limit = (objc_getAssociatedObject(self, &PDMaxLengthKey.value) as? Int) ?? 6
        if let text, text.count > limit { self.text = String(text.prefix(limit)) }
    }
}

private enum PDMaxLengthKey { static var value: UInt8 = 0 }

@_cdecl("PDHostStartImpl")
public func PDHostStartImpl() {
    PDLoaderForceLink()
    PDHost.shared.install()
}
