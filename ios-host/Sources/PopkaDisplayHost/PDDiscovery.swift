import Foundation
import Network

/// Discovers the existing Android receiver (_popkatablet._udp) and owns one UDP path to it.
final class PDDiscovery {
    private let queue = DispatchQueue(label: "popkadisplay.discovery")
    private let fastQueue = DispatchQueue(label: "popkadisplay.discovery.touch", qos: .userInteractive)
    private var browser: NWBrowser?
    private var connection: NWConnection?
    private var fastConnection: NWConnection?
    private var lastEndpoint: NWEndpoint?

    var onDatagram: ((Data) -> Void)?
    var onReady: (() -> Void)?
    var onDevicesChanged: (([(name: String, endpoint: NWEndpoint)]) -> Void)?
    var onConnectionFailed: ((String) -> Void)?
    var onFastDatagram: ((Data) -> Void)?
    var onFastReady: (() -> Void)?
    var onFastFailed: ((String) -> Void)?

    func start() {
        guard browser == nil else { return }
        let browser = NWBrowser(
            for: .bonjour(type: "_popkatablet._udp", domain: "local."),
            using: .udp
        )
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            let devices = results.compactMap { result -> (name: String, endpoint: NWEndpoint)? in
                guard case let .service(name, _, _, _) = result.endpoint else { return nil }
                return (name: name, endpoint: result.endpoint)
            }.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
            self.onDevicesChanged?(devices)
        }
        browser.stateUpdateHandler = { state in
            if case .failed(let error) = state {
                NSLog("[PopkaDisplayHost] Bonjour browser failed: %@", String(describing: error))
            }
        }
        self.browser = browser
        browser.start(queue: queue)
    }

    func send(_ data: Data) {
        queue.async { [weak self] in
            guard let self, let connection = self.connection else { return }
            connection.send(content: data, completion: .contentProcessed { [weak self, weak connection] error in
                guard let self else { return }
                guard let error else { return }
                let description = String(describing: error)
                NSLog("[PopkaDisplayHost] UDP send: %@", description)
                self.queue.async {
                    guard let connection, self.connection === connection else { return }
                    connection.cancel()
                    self.connection = nil
                    self.lastEndpoint = nil
                    self.onConnectionFailed?(description)
                }
            })
        }
    }

    func connect(to endpoint: NWEndpoint) {
        guard lastEndpoint != endpoint else { return }
        lastEndpoint = endpoint
        connection?.cancel()
        fastConnection?.cancel()
        fastConnection = nil

        let connection = NWConnection(to: endpoint, using: .udp)
        self.connection = connection
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection, self.connection === connection else { return }
            switch state {
            case .ready:
                self.onReady?()
                self.receive(on: connection)
            case .failed(let error):
                let description = String(describing: error)
                NSLog("[PopkaDisplayHost] receiver connection failed: %@", description)
                self.connection = nil
                self.fastConnection?.cancel()
                self.fastConnection = nil
                self.lastEndpoint = nil
                self.onConnectionFailed?(description)
            default:
                break
            }
        }
        connection.start(queue: queue)

        // A second connected UDP flow gets its own local socket and receive queue.
        // Android learns this socket's source port from FAST_HELLO and sends touch
        // snapshots here, independently of the high-volume video receive flow.
        let fast = NWConnection(to: endpoint, using: .udp)
        self.fastConnection = fast
        fast.stateUpdateHandler = { [weak self, weak fast] state in
            guard let self, let fast, self.fastConnection === fast else { return }
            switch state {
            case .ready:
                self.onFastReady?()
                self.receiveFast(on: fast)
            case .failed(let error):
                let description = String(describing: error)
                NSLog("[PopkaDisplayHost] fast UDP channel failed: %@", description)
                self.fastConnection = nil
                self.onFastFailed?(description)
            default:
                break
            }
        }
        fast.start(queue: fastQueue)
    }

    func sendFast(_ data: Data) {
        fastQueue.async { [weak self] in
            guard let self, let connection = self.fastConnection else { return }
            connection.send(content: data, completion: .contentProcessed { [weak self] error in
                guard let error else { return }
                let description = String(describing: error)
                NSLog("[PopkaDisplayHost] fast UDP send: %@", description)
                self?.onFastFailed?(description)
            })
        }
    }

    private func receive(on connection: NWConnection) {
        connection.receiveMessage { [weak self, weak connection] data, _, _, error in
            guard let self, let connection, self.connection === connection else { return }
            if let data, !data.isEmpty { self.onDatagram?(data) }
            if let error {
                NSLog("[PopkaDisplayHost] UDP receive: %@", String(describing: error))
                return
            }
            self.receive(on: connection)
        }
    }

    private func receiveFast(on connection: NWConnection) {
        connection.receiveMessage { [weak self, weak connection] data, _, _, error in
            guard let self, let connection, self.fastConnection === connection else { return }
            if let data, !data.isEmpty { self.onFastDatagram?(data) }
            if let error {
                NSLog("[PopkaDisplayHost] fast UDP receive: %@", String(describing: error))
                self.fastConnection = nil
                self.onFastFailed?(String(describing: error))
                return
            }
            self.receiveFast(on: connection)
        }
    }

    /// Connect directly to a receiver when Bonjour cannot discover it.
    func connect(toIPv4Address address: String) {
        guard let port = NWEndpoint.Port(rawValue: 47200) else { return }
        connect(to: .hostPort(host: NWEndpoint.Host(address), port: port))
    }

    /// Restart Bonjour browsing after the user asks to search again.
    func refresh() {
        queue.async {
            self.browser?.cancel()
            self.browser = nil
            self.start()
        }
    }

    func stop() {
        queue.async {
            self.browser?.cancel()
            self.browser = nil
            self.connection?.cancel()
            self.connection = nil
            self.fastConnection?.cancel()
            self.fastConnection = nil
            self.lastEndpoint = nil
        }
    }
}
