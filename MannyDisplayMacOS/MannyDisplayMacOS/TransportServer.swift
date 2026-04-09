//
//  TransportServer.swift
//  MannyDisplayMacOS
//

import Foundation
import Network
import os

/// Listens on all local interfaces (LAN + loopback) so devices on the same network can connect via this Mac's IP.
/// Only connections in `.ready` receive broadcasts; lifecycle is logged for debugging.
final class TransportServer: @unchecked Sendable {
    private static let logger = Logger(subsystem: "com.SLVRleaf.MannyDisplay", category: "Transport")

    private var listener: NWListener?
    /// Inbound connections that have reached `.ready` and receive `broadcast`.
    private var readyConnections: [NWConnection] = []
    /// Inbound connections not yet `.ready` (still held so state updates fire).
    private var pendingConnections: [NWConnection] = []
    private var readyClientCount = 0
    private var broadcastOrdinal: UInt64 = 0
    private var loggedFirstSendSuccess = false
    private let queue = DispatchQueue(label: "com.SLVRleaf.MannyDisplay.transport")

    /// Concatenation of optional `0x03` resize + optional `0x01` codec config. Sent unicast when a client reaches `.ready`.
    private var joinHandshakeMDSP: Data?
    private var welcomeResizeMDSP: Data?
    private var welcomeCodecMDSP: Data?

    /// Timestamped lines for in-app log (also mirrored to `Logger`).
    var onDebugEvent: (@Sendable (String) -> Void)?
    /// Fires whenever the count of `.ready` clients changes.
    var onClientCountChanged: (@Sendable (Int) -> Void)?

    var isListening: Bool { listener != nil }

    func start(port: UInt16) throws {
        stop()
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw TransportError.invalidPort
        }
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        let listener = try NWListener(using: params, on: nwPort)
        listener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            self.queue.async {
                self.emitListenerState(state)
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        listener.start(queue: queue)
        self.listener = listener
        queue.async { [weak self] in
            self?.logLine("listener start requested on port \(port)")
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self else { return }
            self.listener?.cancel()
            self.listener = nil
            for c in self.readyConnections {
                c.cancel()
            }
            for c in self.pendingConnections {
                c.cancel()
            }
            self.readyConnections.removeAll()
            self.pendingConnections.removeAll()
            self.joinHandshakeMDSP = nil
            self.welcomeResizeMDSP = nil
            self.welcomeCodecMDSP = nil
            self.broadcastOrdinal = 0
            self.loggedFirstSendSuccess = false
            if self.readyClientCount != 0 {
                self.readyClientCount = 0
                self.onClientCountChanged?(0)
            }
            self.logLine("transport stopped (listener cancelled, connections cleared)")
        }
        // Ensure synchronous teardown for callers that immediately recreate
        queue.sync {}
    }

    /// Update the unicast welcome bundle (`0x03` then `0x01`). Either payload may be nil to leave that slot unchanged.
    func setWelcomeHandshake(resize: Data?, codec: Data?) {
        queue.async { [weak self] in
            guard let self else { return }
            if let resize {
                self.welcomeResizeMDSP = resize
            }
            if let codec {
                self.welcomeCodecMDSP = codec
            }
            var bundle = Data()
            if let r = self.welcomeResizeMDSP, !r.isEmpty { bundle.append(r) }
            if let c = self.welcomeCodecMDSP, !c.isEmpty { bundle.append(c) }
            self.joinHandshakeMDSP = bundle.isEmpty ? nil : bundle
            self.logLine(
                "welcome MDSP bundle: resize=\(self.welcomeResizeMDSP?.count ?? 0) B codec=\(self.welcomeCodecMDSP?.count ?? 0) B total=\(bundle.count) B"
            )
        }
    }

    func broadcast(_ data: Data) {
        queue.async { [weak self] in
            guard let self else { return }
            let content = data
            let byteCount = content.count
            let clients = self.readyConnections.count
            self.broadcastOrdinal += 1
            let ord = self.broadcastOrdinal
            let typeStr = Self.mdspTypeLabel(content)
            if ord == 1 || ord % 90 == 0 {
                self.logLine(
                    "broadcast #\(ord): \(byteCount) B type=\(typeStr) → \(clients) ready client(s), pending=\(self.pendingConnections.count)"
                )
            }
            for connection in self.readyConnections {
                connection.send(content: content, completion: .contentProcessed { [weak self] error in
                    guard let self else { return }
                    if let error {
                        self.queue.async {
                            self.logLine(
                                "send failed #\(ord) (\(byteCount) B, type=\(typeStr)): \(error.debugDescription)"
                            )
                        }
                    } else {
                        self.queue.async {
                            if !self.loggedFirstSendSuccess {
                                self.loggedFirstSendSuccess = true
                                self.logLine("send OK #\(ord): \(byteCount) B type=\(typeStr) (first successful write to a client)")
                            }
                        }
                    }
                })
            }
        }
    }

    private static func mdspTypeLabel(_ data: Data) -> String {
        guard data.count >= 6,
              data[0] == 0x4D, data[1] == 0x44, data[2] == 0x53, data[3] == 0x50
        else {
            return "non-MDSP"
        }
        return String(format: "0x%02x", data[5])
    }

    private func emitListenerState(_ state: NWListener.State) {
        switch state {
        case .setup:
            logLine("listener state: setup")
        case .waiting(let error):
            logLine("listener state: waiting — \(error.debugDescription)")
        case .ready:
            if let l = self.listener, let nwPort = l.port {
                logLine("listener state: ready (accepting connections) port=\(nwPort.rawValue)")
            } else {
                logLine("listener state: ready (accepting connections)")
            }
        case .failed(let error):
            logLine("listener state: failed — \(error.debugDescription)")
        case .cancelled:
            logLine("listener state: cancelled")
        @unknown default:
            logLine("listener state: unknown — \(String(describing: state))")
        }
    }

    private func accept(_ connection: NWConnection) {
        let endpointStr = Self.describeEndpoint(connection.endpoint)
        logLine("inbound connection offered — endpoint: \(endpointStr)")

        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            self.queue.async {
                self.handleConnectionState(connection, state: state, endpointStr: endpointStr)
            }
        }
        pendingConnections.append(connection)
        logLine("pending inbound count=\(pendingConnections.count) (after offer)")
        connection.start(queue: queue)
    }

    private func handleConnectionState(_ connection: NWConnection, state: NWConnection.State, endpointStr: String) {
        switch state {
        case .setup:
            logLine("client [\(endpointStr)] state: setup")
        case .waiting(let error):
            logLine("client [\(endpointStr)] state: waiting — \(error.debugDescription)")
        case .preparing:
            logLine("client [\(endpointStr)] state: preparing")
        case .ready:
            let pathNote = connection.currentPath?.debugDescription ?? "(no path)"
            logLine("client [\(endpointStr)] state: ready (connected) path=\(pathNote)")
            if let idx = pendingConnections.firstIndex(where: { $0 === connection }) {
                pendingConnections.remove(at: idx)
            }
            if !readyConnections.contains(where: { $0 === connection }) {
                readyConnections.append(connection)
                readyClientCount += 1
                onClientCountChanged?(readyClientCount)
                logLine("ready clients=\(readyClientCount) pending=\(pendingConnections.count)")
                if let hand = joinHandshakeMDSP, !hand.isEmpty {
                    connection.send(content: hand, completion: .contentProcessed { [weak self] error in
                        guard let self else { return }
                        if let error {
                            self.queue.async {
                                self.logLine(
                                    "join-handshake send failed → [\(endpointStr)] (\(hand.count) B): \(error.debugDescription)"
                                )
                            }
                        } else {
                            self.queue.async {
                                self.logLine("join-handshake send OK → [\(endpointStr)] (\(hand.count) B)")
                            }
                        }
                    })
                } else {
                    logLine("join-handshake: no MDSP packet stored yet (client will not get 0x01 on connect)")
                }
            }
        case .failed(let error):
            logLine("client [\(endpointStr)] state: failed — \(error.debugDescription)")
            removeConnection(connection)
        case .cancelled:
            logLine("client [\(endpointStr)] state: cancelled")
            removeConnection(connection)
        @unknown default:
            logLine("client [\(endpointStr)] state: unknown — \(String(describing: state))")
        }
    }

    private func removeConnection(_ connection: NWConnection) {
        pendingConnections.removeAll { $0 === connection }
        if let idx = readyConnections.firstIndex(where: { $0 === connection }) {
            readyConnections.remove(at: idx)
            if readyClientCount > 0 {
                readyClientCount -= 1
                onClientCountChanged?(readyClientCount)
            }
            logLine("connection removed; ready=\(readyClientCount) pending=\(pendingConnections.count)")
        } else {
            logLine("connection removed from pending only; ready=\(readyClientCount) pending=\(pendingConnections.count)")
        }
    }

    private func logLine(_ message: String) {
        let stamp = Self.timestamp()
        let line = "[\(stamp)] \(message)"
        Self.logger.notice("\(line, privacy: .public)")
        onDebugEvent?(line)
    }

    private static func timestamp() -> String {
        String(format: "%.3f", Date().timeIntervalSince1970)
    }

    private static func describeEndpoint(_ endpoint: NWEndpoint) -> String {
        if case let .hostPort(host, port) = endpoint {
            return "\(host):\(port)"
        }
        if case let .url(url) = endpoint {
            return url.absoluteString
        }
        if case let .unix(path) = endpoint {
            return "unix:\(path)"
        }
        return String(describing: endpoint)
    }

    enum TransportError: Error {
        case invalidPort
    }
}
