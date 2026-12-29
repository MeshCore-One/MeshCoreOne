#if canImport(Network)
  import Foundation
  internal import MC1FFIBindings
  import Network
  import os

  public enum WiFiTransportError: Error, Sendable, Equatable {
    case connectionFailed(String)
    case connectionTimeout
    case notConnected
    case sendFailed(String)
    case sendTimeout
    case invalidHost
    case invalidPort
    case notConfigured
  }

  /// TCP transport for connecting to MeshCore devices over WiFi.
  ///
  /// Configure connection info before calling `connect()`:
  /// ```swift
  /// let transport = WiFiTransport()
  /// await transport.setConnectionInfo(host: "192.168.1.50", port: 5000)
  /// try await transport.connect()
  /// ```
  public actor WiFiTransport: MeshTransport {
    public enum WaitingStateDisposition: Equatable, Sendable {
      case awaitLocalNetworkPermissionOrRouteDuringEstablishment
      case tearDownEstablishedLink
    }

    nonisolated static func waitingStateDisposition(isEstablishing: Bool) -> WaitingStateDisposition {
      isEstablishing
        ? .awaitLocalNetworkPermissionOrRouteDuringEstablishment
        : .tearDownEstablishedLink
    }

    private struct ReceiveIngress: @unchecked Sendable {
      var connectionID: ObjectIdentifier?
      var framer = FfiStreamFramer()
      var continuation: AsyncStream<Data>.Continuation
    }

    private let logger = Logger(subsystem: "MeshCore", category: "WiFiTransport")

    private let nwQueue = DispatchQueue(label: "com.meshcore.wifi-transport", qos: .userInitiated)
    private var connection: NWConnection?
    private let receiveIngress: OSAllocatedUnfairLock<ReceiveIngress>
    private var dataStream: AsyncStream<Data>

    private var _isConnected = false
    private var isEstablishing = false
    private var pendingConnectFailure: Error?

    // Connection configuration (set before connect())
    private var configuredHost: String?
    private var configuredPort: UInt16?

    /// Thread-safe continuation state (protects against multiple resumes)
    private var connectContinuation: CheckedContinuation<Void, Error>?

    /// Disconnection notification
    private var disconnectionHandler: (@Sendable (Error?, CFAbsoluteTime) -> Void)?

    // MARK: - Configuration

    public static let connectionTimeout: Duration = .seconds(10)
    public static let writeTimeout: Duration = .seconds(5)
    static let keepaliveIdleSeconds = 15
    static let keepaliveIntervalSeconds = 5
    static let keepaliveProbeCount = 3

    private let configuredConnectionTimeout: Duration
    private let configuredWriteTimeout: Duration

    var isAwaitingConnectionReady: Bool {
      connection != nil && isEstablishing && connectContinuation != nil
    }

    // MARK: - MeshTransport Protocol

    public var receivedData: AsyncStream<Data> {
      dataStream
    }

    public var isConnected: Bool {
      _isConnected
    }

    public init() {
      self.init(connectionTimeout: Self.connectionTimeout, writeTimeout: Self.writeTimeout)
    }

    init(connectionTimeout: Duration, writeTimeout: Duration) {
      configuredConnectionTimeout = connectionTimeout
      configuredWriteTimeout = writeTimeout
      let (stream, continuation) = AsyncStream<Data>.makeStream()
      dataStream = stream
      receiveIngress = OSAllocatedUnfairLock(initialState: ReceiveIngress(continuation: continuation))
    }

    /// Configures the connection target. Must be called before `connect()`.
    public func setConnectionInfo(host: String, port: UInt16) {
      configuredHost = host
      configuredPort = port
    }

    /// Sets a handler to be called when the connection is unexpectedly lost.
    public func setDisconnectionHandler(_ handler: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) {
      disconnectionHandler = handler
    }

    /// Clears the disconnection handler (call before user-initiated disconnect)
    public func clearDisconnectionHandler() {
      disconnectionHandler = nil
    }

    /// Returns the configured connection info, if set.
    public var connectionInfo: (host: String, port: UInt16)? {
      guard let host = configuredHost, let port = configuredPort else { return nil }
      return (host, port)
    }

    public func connect() async throws {
      // Idempotent: skip if already connected. Without this guard,
      // session.start() orphans the TCP connection the caller already established.
      if _isConnected {
        logger.info("Already connected, skipping redundant connect()")
        return
      }

      guard let host = configuredHost, let port = configuredPort else {
        throw WiFiTransportError.notConfigured
      }

      logger.info("Connecting to \(host):\(port)")

      let hostEndpoint = NWEndpoint.Host(host)
      guard let portEndpoint = NWEndpoint.Port(rawValue: port) else {
        throw WiFiTransportError.invalidPort
      }

      let endpoint = NWEndpoint.hostPort(host: hostEndpoint, port: portEndpoint)

      // Disable Nagle's algorithm. The companion protocol is small-frame request-response
      // (each getChannel is one command and one reply), and Nagle interacting with the peer's
      // delayed-ACK injects a fixed per-round-trip stall that serial channel reads pay once per
      // channel. Streamed traffic such as contacts coalesces and hides it; ping-pong reads do not.
      let tcpOptions = NWProtocolTCP.Options()
      tcpOptions.noDelay = true
      tcpOptions.enableKeepalive = true
      tcpOptions.keepaliveIdle = Self.keepaliveIdleSeconds
      tcpOptions.keepaliveInterval = Self.keepaliveIntervalSeconds
      tcpOptions.keepaliveCount = Self.keepaliveProbeCount
      let parameters = NWParameters(tls: nil, tcp: tcpOptions)

      let newConnection = NWConnection(to: endpoint, using: parameters)
      let (freshStream, freshContinuation) = AsyncStream<Data>.makeStream()
      let previousContinuation = receiveIngress.withLock { state -> AsyncStream<Data>.Continuation in
        let previous = state.continuation
        state.connectionID = ObjectIdentifier(newConnection)
        state.framer = FfiStreamFramer()
        state.continuation = freshContinuation
        return previous
      }
      previousContinuation.finish()
      dataStream = freshStream
      connection = newConnection
      isEstablishing = true
      pendingConnectFailure = nil

      let connectionTimeout = configuredConnectionTimeout
      try await withThrowingTaskGroup(of: Void.self) { group in
        group.addTask {
          try await self.performConnection(newConnection)
        }

        group.addTask {
          try await Task.sleep(for: connectionTimeout)
          throw WiFiTransportError.connectionTimeout
        }

        // Wait for first task to complete or throw
        do {
          try await group.next()
          group.cancelAll()
        } catch {
          group.cancelAll()
          self.isEstablishing = false
          self.pendingConnectFailure = nil
          // Resume the parked connection continuation on every failure path,
          // including caller-task cancellation; the group cannot finish
          // tearing down while that child stays suspended.
          self.cancelPendingConnection(throwing: error)
          throw error
        }
      }

      isEstablishing = false
      if let failure = pendingConnectFailure {
        pendingConnectFailure = nil
        throw failure
      }
      guard connection === newConnection else {
        throw WiFiTransportError.notConnected
      }
      _isConnected = true
      scheduleReceive(for: newConnection)
    }

    /// Performs the actual connection wait via continuation.
    private func performConnection(_ newConnection: NWConnection) async throws {
      try Task.checkCancellation()
      guard connection === newConnection else {
        throw WiFiTransportError.connectionFailed("Connection cancelled")
      }

      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        self.connectContinuation = continuation

        newConnection.stateUpdateHandler = { [weak self, weak newConnection] state in
          guard let newConnection else { return }
          Task { [weak self] in
            await self?.handleStateChange(state, from: newConnection)
          }
        }

        newConnection.start(queue: nwQueue)
      }
    }

    private func cancelPendingConnection(throwing error: Error) {
      let cancelledID = connection.map(ObjectIdentifier.init)
      connection?.stateUpdateHandler = nil
      connection?.cancel()
      connection = nil
      _isConnected = false
      finishIngress(ifMatching: cancelledID)

      if let continuation = connectContinuation {
        connectContinuation = nil
        continuation.resume(throwing: error)
      }
    }

    public func disconnect() async {
      logger.info("Disconnecting")
      disconnectionHandler = nil
      connection?.stateUpdateHandler = nil
      connection?.cancel()
      connection = nil
      _isConnected = false
      isEstablishing = false
      pendingConnectFailure = nil
      finishIngress(ifMatching: nil)

      if let continuation = connectContinuation {
        continuation.resume(throwing: WiFiTransportError.connectionFailed("Disconnected"))
        connectContinuation = nil
      }
    }

    private struct SendState: Sendable {
      var continuation: CheckedContinuation<Void, Error>?
      var isCancelled = false
    }

    public func send(
      _ data: Data,
      notifyingSubmitted: (@Sendable () -> Void)?
    ) async throws {
      guard let connection, _isConnected else {
        throw WiFiTransportError.notConnected
      }

      let frame: Data
      do {
        frame = try encodeOutboundFrame(payload: data)
      } catch {
        throw WiFiTransportError.sendFailed(RustErrorBridge.describeError(error))
      }

      let writeTimeout = configuredWriteTimeout
      try await withThrowingTaskGroup(of: Void.self) { group in
        group.addTask {
          // Lock-protected state prevents double-resume and races between
          // onCancel and physical socket submission.
          let state = OSAllocatedUnfairLock(initialState: SendState())

          try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
              let canSubmit = state.withLock { stored -> Bool in
                if Task.isCancelled || stored.isCancelled {
                  stored.isCancelled = true
                  return false
                }
                stored.continuation = continuation
                return true
              }
              guard canSubmit else {
                continuation.resume(throwing: CancellationError())
                return
              }
              notifyingSubmitted?()
              connection.send(content: frame, completion: .contentProcessed { error in
                if let cont = state.withLock({ let cont = $0.continuation; $0.continuation = nil; return cont }) {
                  if let error {
                    cont.resume(throwing: WiFiTransportError.sendFailed(error.localizedDescription))
                  } else {
                    cont.resume()
                  }
                }
              })
            }
          } onCancel: {
            if let cont = state.withLock({
              $0.isCancelled = true
              let cont = $0.continuation
              $0.continuation = nil
              return cont
            }) {
              cont.resume(throwing: CancellationError())
            }
          }
        }

        group.addTask {
          try await Task.sleep(for: writeTimeout)
          throw WiFiTransportError.sendTimeout
        }

        do {
          try await group.next()
          group.cancelAll()
        } catch {
          group.cancelAll()
          if case WiFiTransportError.sendTimeout = error {
            handleReceiveTermination(WiFiTransportError.sendTimeout)
          }
          throw error
        }
      }
    }

    // MARK: - Private

    private func handleStateChange(_ state: NWConnection.State, from source: NWConnection) {
      guard connection === source else { return }
      applyStateChange(state)
    }

    func applyStateChange(_ state: NWConnection.State) {
      guard connection != nil else { return }

      switch state {
      case .ready:
        logger.info("Connection ready")
        if let continuation = connectContinuation {
          connectContinuation = nil
          continuation.resume()
        }

      case let .failed(error):
        logger.error("Connection failed: \(error.localizedDescription)")
        handleFailureState(
          connectError: WiFiTransportError.connectionFailed(error.localizedDescription),
          terminationError: error
        )

      case .cancelled:
        logger.info("Connection cancelled")
        handleFailureState(
          connectError: WiFiTransportError.connectionFailed("Connection cancelled"),
          terminationError: nil
        )

      case let .waiting(error):
        logger.warning("Connection waiting: \(error.localizedDescription)")
        switch Self.waitingStateDisposition(isEstablishing: isEstablishing) {
        case .awaitLocalNetworkPermissionOrRouteDuringEstablishment:
          break
        case .tearDownEstablishedLink:
          handleReceiveTermination(error)
        }

      default:
        break
      }
    }

    private func handleFailureState(connectError: Error, terminationError: Error?) {
      if isEstablishing {
        pendingConnectFailure = connectError
        cancelPendingConnection(throwing: connectError)
      } else {
        handleReceiveTermination(terminationError)
      }
    }

    private nonisolated func scheduleReceive(for source: NWConnection) {
      let sourceID = ObjectIdentifier(source)
      source.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self, weak source] content, _, isComplete, error in
        guard let self, let source else { return }
        let shouldContinue = receiveIngress.withLock { state -> Bool in
          guard state.connectionID == sourceID else { return false }
          if let data = content, !data.isEmpty {
            let frames = state.framer.decodeChunk(chunk: data)
            for frame in frames {
              state.continuation.yield(frame)
            }
          }
          if error != nil || isComplete {
            state.connectionID = nil
            state.framer = FfiStreamFramer()
            state.continuation.finish()
            return false
          }
          return true
        }
        if let error {
          logger.error("Receive error: \(error.localizedDescription)")
          Task { [weak self] in
            await self?.handleReceiveTermination(error, from: source)
          }
          return
        }
        if isComplete {
          logger.info("Connection closed by peer")
          Task { [weak self] in
            await self?.handleReceiveTermination(nil, from: source)
          }
          return
        }
        if shouldContinue {
          scheduleReceive(for: source)
        }
      }
    }

    private func handleReceiveTermination(_ error: Error?, from source: NWConnection? = nil) {
      if let source, connection !== source { return }
      guard _isConnected else { return }
      let terminatingID = connection.map(ObjectIdentifier.init)
      _isConnected = false
      connection?.stateUpdateHandler = nil
      connection?.cancel()
      connection = nil
      finishIngress(ifMatching: terminatingID)
      disconnectionHandler?(error, CFAbsoluteTimeGetCurrent())
    }

    private func finishIngress(ifMatching targetID: ObjectIdentifier?) {
      receiveIngress.withLock { state in
        if let targetID, state.connectionID != targetID { return }
        state.connectionID = nil
        state.framer = FfiStreamFramer()
        state.continuation.finish()
      }
    }
  }
#endif
