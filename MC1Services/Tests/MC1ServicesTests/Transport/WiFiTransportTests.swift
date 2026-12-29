@testable import MC1TestSupport
#if canImport(Network)
  import Foundation
  @testable import MC1Services
  import Network
  import os
  import Testing

  @Suite("WiFiTransport Tests")
  struct WiFiTransportTests {
    @Test
    func `Connect without configuration throws notConfigured`() async {
      let transport = WiFiTransport()

      await #expect(throws: WiFiTransportError.notConfigured) {
        try await transport.connect()
      }
    }

    @Test
    func `Disconnection handler not called on initial connect failure`() async {
      let transport = WiFiTransport()
      let callTracker = CallTracker()

      await transport.setDisconnectionHandler { _, _ in
        callTracker.markCalled()
      }

      await transport.setConnectionInfo(host: "999.999.999.999", port: 5000)

      await #expect(throws: WiFiTransportError.self) {
        try await transport.connect()
      }

      try? await Task.sleep(for: .milliseconds(20))

      #expect(!callTracker.wasCalled, "Handler should not be called on initial connect failure")
    }

    @Test
    func `connect() is idempotent — second call does not create new TCP connection`() async throws {
      let listener = try NWListener(using: .tcp)
      let acceptCount = OSAllocatedUnfairLock(initialState: 0)
      let acceptedConnections = OSAllocatedUnfairLock<[NWConnection]>(initialState: [])

      listener.newConnectionHandler = { conn in
        acceptCount.withLock { $0 += 1 }
        acceptedConnections.withLock { $0.append(conn) }
        conn.start(queue: .global())
      }

      let listenerReady = AsyncStream<NWListener.State>.makeStream()
      listener.stateUpdateHandler = { state in
        listenerReady.continuation.yield(state)
      }
      listener.start(queue: .global(qos: .userInitiated))

      for await state in listenerReady.stream {
        if state == .ready { break }
        if case .failed = state { Issue.record("Listener failed to start"); return }
      }
      listenerReady.continuation.finish()

      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport()
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)

      // First connect — should establish TCP connection
      try await transport.connect()
      let connected = await transport.isConnected
      #expect(connected, "Transport should be connected after first connect()")

      // Wait for the accept to register
      try await waitUntil(timeout: .seconds(2), "First connection should be accepted") {
        acceptCount.withLock { $0 } >= 1
      }

      // Second connect — should be a no-op
      try await transport.connect()
      let stillConnected = await transport.isConnected
      #expect(stillConnected, "Transport should still be connected after second connect()")

      // Give time for any spurious second accept to arrive.
      // A fixed sleep is correct here: we're waiting for something that should NOT
      // happen, so there's no condition to poll for.
      try await Task.sleep(for: .milliseconds(50))

      let finalCount = acceptCount.withLock { $0 }
      #expect(finalCount == 1, "Expected 1 TCP accept, got \(finalCount) — second connect() should be a no-op")

      // Cleanup
      await transport.disconnect()
      acceptedConnections.withLock { conns in
        for conn in conns {
          conn.cancel()
        }
      }
      listener.cancel()
    }

    @Test(arguments: [false, true])
    func `Peer close finishes the stream and fires the disconnection handler`(reset: Bool) async throws {
      let acceptedConnections = OSAllocatedUnfairLock<[NWConnection]>(initialState: [])
      let listener = try await startLocalListener { conn in
        acceptedConnections.withLock { $0.append(conn) }
      }
      defer {
        acceptedConnections.withLock { conns in
          for conn in conns {
            conn.cancel()
          }
        }
        listener.cancel()
      }

      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport()
      let disconnectionTracker = CallTracker()
      await transport.setDisconnectionHandler { _, _ in
        disconnectionTracker.markCalled()
      }
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)
      try await transport.connect()

      let streamEnded = CallTracker()
      let consumeTask = Task {
        for await _ in await transport.receivedData {}
        streamEnded.markCalled()
      }
      defer { consumeTask.cancel() }

      try await waitUntil(timeout: .seconds(2), "Server should accept the connection") {
        acceptedConnections.withLock { !$0.isEmpty }
      }

      let serverSide = acceptedConnections.withLock { $0.first }
      if reset {
        serverSide?.forceCancel()
      } else {
        serverSide?.send(
          content: nil,
          contentContext: .finalMessage,
          isComplete: true,
          completion: .contentProcessed { _ in }
        )
      }

      try await waitUntil(timeout: .seconds(2), "Peer close should fire the disconnection handler") {
        disconnectionTracker.wasCalled
      }
      try await waitUntil(timeout: .seconds(2), "Peer close should finish the receivedData stream") {
        streamEnded.wasCalled
      }
      #expect(await transport.isConnected == false, "Peer close should mark the transport disconnected")
      #expect(disconnectionTracker.callCount == 1)

      await transport.disconnect()
    }

    @Test
    func `Cancelling connect() does not leave it parked`() async throws {
      let transport = WiFiTransport()
      // TEST-NET-1 (RFC 5737) is unrouted: the SYN is dropped, so without
      // cancellation support connect() would park until the system TCP timeout.
      await transport.setConnectionInfo(host: "192.0.2.1", port: 9)

      let connectTask = Task { try await transport.connect() }
      try? await Task.sleep(for: .milliseconds(30))
      connectTask.cancel()

      let completed = CallTracker()
      Task {
        _ = await connectTask.result
        completed.markCalled()
      }
      try await waitUntil(timeout: .seconds(3), "connect() should return promptly after cancellation") {
        completed.wasCalled
      }

      await #expect(throws: (any Error).self) { try await connectTask.value }
      #expect(await transport.isConnected == false)
    }

    @Test
    func `send with notifyingSubmitted notifies only when active and connected`() async throws {
      let disconnected = WiFiTransport()
      let disconnectedNotified = CallTracker()
      await #expect(throws: WiFiTransportError.notConnected) {
        try await disconnected.send(Data([0x01])) {
          disconnectedNotified.markCalled()
        }
      }
      #expect(!disconnectedNotified.wasCalled)

      let listener = try await startLocalListener { _ in }
      defer { listener.cancel() }
      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport()
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)
      try await transport.connect()
      defer { Task { await transport.disconnect() } }

      let preCancelledNotified = CallTracker()
      let preCancelledTask = Task {
        withUnsafeCurrentTask { $0?.cancel() }
        try await transport.send(Data([0x03])) {
          preCancelledNotified.markCalled()
        }
      }
      await #expect(throws: CancellationError.self) {
        try await preCancelledTask.value
      }
      #expect(!preCancelledNotified.wasCalled)

      let activeNotified = CallTracker()
      try await transport.send(Data([0x04])) {
        activeNotified.markCalled()
      }
      #expect(activeNotified.callCount == 1)
    }

    @Test
    func `Waiting state on an active connection tears down once and rejects zombie ready recovery`() async throws {
      let listener = try await startLocalListener { _ in }
      defer { listener.cancel() }
      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport()
      let disconnectionCount = OSAllocatedUnfairLock(initialState: 0)
      let recordedError = OSAllocatedUnfairLock<Error?>(initialState: nil)
      await transport.setDisconnectionHandler { error, _ in
        disconnectionCount.withLock { $0 += 1 }
        recordedError.withLock { $0 = error }
      }
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)
      try await transport.connect()

      let streamEnded = CallTracker()
      let consumeTask = Task {
        for await _ in await transport.receivedData {}
        streamEnded.markCalled()
      }
      defer { consumeTask.cancel() }

      await transport.applyStateChange(.waiting(.posix(.ENETDOWN)))

      #expect(await transport.isConnected == false)
      try await waitUntil(timeout: .seconds(2), "Waiting state should finish receivedData stream") {
        streamEnded.wasCalled
      }
      #expect(disconnectionCount.withLock { $0 } == 1)
      #expect(recordedError.withLock { $0 != nil })

      await #expect(throws: WiFiTransportError.notConnected) {
        try await transport.send(Data([0x01]))
      }

      await transport.applyStateChange(.ready)
      await transport.applyStateChange(.failed(.posix(.ECONNRESET)))
      await transport.applyStateChange(.cancelled)

      #expect(await transport.isConnected == false)
      #expect(disconnectionCount.withLock { $0 } == 1)

      await transport.disconnect()
    }

    @Test
    func `Late ready state after disconnect does not mark transport connected`() async throws {
      let listener = try await startLocalListener { _ in }
      defer { listener.cancel() }
      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport()
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)
      try await transport.connect()
      await transport.disconnect()

      await transport.applyStateChange(.ready)

      #expect(await transport.isConnected == false)
    }

    @Test
    func `Pre-cancelled connect returns promptly without parking`() async throws {
      let transport = WiFiTransport()
      await transport.setConnectionInfo(host: "192.0.2.1", port: 9)

      let task = Task {
        withUnsafeCurrentTask { $0?.cancel() }
        try await transport.connect()
      }

      let completed = CallTracker()
      Task {
        _ = await task.result
        completed.markCalled()
      }
      try await waitUntil(timeout: .seconds(2), "Pre-cancelled connect should fail immediately") {
        completed.wasCalled
      }

      await #expect(throws: (any Error).self) {
        try await task.value
      }
      #expect(await transport.isConnected == false)
    }

    @Test
    func `Waiting state during establishment survives until ready within connectionTimeout`() async throws {
      let establishing = WiFiTransport(connectionTimeout: .seconds(2), writeTimeout: WiFiTransport.writeTimeout)
      let disconnected = CallTracker()
      await establishing.setDisconnectionHandler { _, _ in disconnected.markCalled() }
      await establishing.setConnectionInfo(host: "192.0.2.1", port: 9)

      let connectTask = Task { try await establishing.connect() }
      try await waitUntil(timeout: .seconds(2), "connect should park awaiting ready") {
        await establishing.isAwaitingConnectionReady
      }
      await establishing.applyStateChange(.waiting(.posix(.ENETDOWN)))
      #expect(await establishing.isAwaitingConnectionReady == true)
      #expect(await establishing.isConnected == false)
      #expect(!disconnected.wasCalled)
      await establishing.applyStateChange(.ready)

      try await connectTask.value
      #expect(await establishing.isConnected == true)
      #expect(!disconnected.wasCalled)
      await establishing.disconnect()
    }

    @Test
    func `Waiting state during establishment fails with connectionTimeout when timeout expires`() async throws {
      let transport = WiFiTransport(connectionTimeout: .milliseconds(120), writeTimeout: WiFiTransport.writeTimeout)
      let disconnected = CallTracker()
      await transport.setDisconnectionHandler { _, _ in disconnected.markCalled() }
      await transport.setConnectionInfo(host: "192.0.2.1", port: 9)

      let connectTask = Task { try await transport.connect() }
      try await waitUntil(timeout: .seconds(2), "connect should park awaiting ready") {
        await transport.isAwaitingConnectionReady
      }
      await transport.applyStateChange(.waiting(.posix(.ENETDOWN)))
      #expect(await transport.isAwaitingConnectionReady == true)
      #expect(!disconnected.wasCalled)

      await #expect(throws: WiFiTransportError.connectionTimeout) {
        try await connectTask.value
      }
      #expect(await transport.isConnected == false)
      #expect(!disconnected.wasCalled)
    }

    @Test
    func `Write timeout tears down connection and finishes receivedData stream`() async throws {
      let acceptedConnections = OSAllocatedUnfairLock<[NWConnection]>(initialState: [])
      let listener = try await startLocalListener { conn in
        acceptedConnections.withLock { $0.append(conn) }
      }
      defer {
        acceptedConnections.withLock { conns in conns.forEach { $0.cancel() } }
        listener.cancel()
      }
      guard let port = listener.port?.rawValue else {
        Issue.record("Listener has no port")
        return
      }

      let transport = WiFiTransport(connectionTimeout: .seconds(2), writeTimeout: .milliseconds(50))
      let disconnectionError = OSAllocatedUnfairLock<Error?>(initialState: nil)
      await transport.setDisconnectionHandler { error, _ in
        disconnectionError.withLock { $0 = error }
      }
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)
      try await transport.connect()

      let streamEnded = CallTracker()
      let consumeTask = Task {
        for await _ in await transport.receivedData {}
        streamEnded.markCalled()
      }
      defer { consumeTask.cancel() }

      let payload = Data(repeating: 0x42, count: 176)
      var timedOut = false
      for _ in 0..<20000 {
        do {
          try await transport.send(payload)
        } catch WiFiTransportError.sendTimeout {
          timedOut = true
          break
        }
      }
      #expect(timedOut, "Expected stalled TCP send to hit writeTimeout")
      #expect(await transport.isConnected == false)
      try await waitUntil(timeout: .seconds(2), "Send timeout should finish receivedData stream") {
        streamEnded.wasCalled
      }
      guard case WiFiTransportError.sendTimeout? = disconnectionError.withLock({ $0 as? WiFiTransportError }) else {
        Issue.record("Expected disconnectionHandler to receive .sendTimeout")
        return
      }
    }

    @Test
    func `WaitingStateDisposition awaits route during establishment and tears down post-ready loss`() async throws {
      #expect(
        WiFiTransport.waitingStateDisposition(isEstablishing: true)
          == .awaitLocalNetworkPermissionOrRouteDuringEstablishment
      )
      #expect(
        WiFiTransport.waitingStateDisposition(isEstablishing: false)
          == .tearDownEstablishedLink
      )

      let listener = try await startLocalListener { _ in }
      defer { listener.cancel() }
      let port = try #require(listener.port?.rawValue)

      let preReady = WiFiTransport(connectionTimeout: .seconds(2), writeTimeout: WiFiTransport.writeTimeout)
      let preReadyDisconnected = CallTracker()
      await preReady.setDisconnectionHandler { _, _ in preReadyDisconnected.markCalled() }
      await preReady.setConnectionInfo(host: "192.0.2.1", port: 9)

      let connectTask = Task { try await preReady.connect() }
      try await waitUntil(timeout: .seconds(2), "pre-ready connect should park awaiting .ready") {
        await preReady.isAwaitingConnectionReady
      }
      await preReady.applyStateChange(.waiting(.posix(.ENETDOWN)))
      #expect(await preReady.isAwaitingConnectionReady)
      #expect(!preReadyDisconnected.wasCalled)
      await preReady.applyStateChange(.ready)
      try await connectTask.value
      #expect(await preReady.isConnected)
      await preReady.disconnect()

      let established = WiFiTransport()
      let postReadyDisconnected = CallTracker()
      await established.setDisconnectionHandler { _, _ in postReadyDisconnected.markCalled() }
      await established.setConnectionInfo(host: "127.0.0.1", port: port)
      try await established.connect()
      await established.applyStateChange(.waiting(.posix(.ENETDOWN)))
      #expect(await established.isConnected == false)
      #expect(postReadyDisconnected.callCount == 1)
      await established.disconnect()
    }

    @Test
    func `Trailing RX frame before peer FIN is preserved and reconnect mints a fresh stream`() async throws {
      let accepted = OSAllocatedUnfairLock<[NWConnection]>(initialState: [])
      let listener = try await startLocalListener { conn in
        accepted.withLock { $0.append(conn) }
      }
      defer {
        accepted.withLock { $0.forEach { $0.cancel() } }
        listener.cancel()
      }
      let port = try #require(listener.port?.rawValue)

      let transport = WiFiTransport()
      await transport.setConnectionInfo(host: "127.0.0.1", port: port)

      let firstPayload = Data([0xAA, 0xBB, 0xCC])
      let firstWire = Data([0x3E, UInt8(firstPayload.count), 0x00]) + firstPayload

      try await transport.connect()
      let firstStream = await transport.receivedData
      let firstCollector = Task<[Data], Never> {
        var frames: [Data] = []
        for await frame in firstStream {
          frames.append(frame)
        }
        return frames
      }

      try await waitUntil(timeout: .seconds(2), "server should accept first connection") {
        accepted.withLock { $0.count == 1 }
      }
      let firstServer = try #require(accepted.withLock { $0.first })
      firstServer.send(
        content: firstWire,
        contentContext: .finalMessage,
        isComplete: true,
        completion: .contentProcessed { _ in }
      )

      let firstFrames = await firstCollector.value
      #expect(firstFrames == [firstPayload])

      await transport.disconnect()
      try await transport.connect()
      let secondStream = await transport.receivedData
      let secondPayload = Data([0x11, 0x22, 0x33, 0x44])
      let secondWire = Data([0x3E, UInt8(secondPayload.count), 0x00]) + secondPayload
      let secondCollector = Task<[Data], Never> {
        var frames: [Data] = []
        for await frame in secondStream {
          frames.append(frame)
        }
        return frames
      }

      try await waitUntil(timeout: .seconds(2), "server should accept second connection") {
        accepted.withLock { $0.count == 2 }
      }
      let secondServer = try #require(accepted.withLock { $0.last })
      secondServer.send(
        content: secondWire,
        contentContext: .finalMessage,
        isComplete: true,
        completion: .contentProcessed { _ in }
      )

      let secondFrames = await secondCollector.value
      #expect(secondFrames == [secondPayload])
      await transport.disconnect()
    }
  }

  /// Starts an `NWListener` on an ephemeral localhost port and waits until it is ready.
  private func startLocalListener(
    onAccept: @escaping @Sendable (NWConnection) -> Void
  ) async throws -> NWListener {
    let listener = try NWListener(using: .tcp)
    listener.newConnectionHandler = { conn in
      onAccept(conn)
      conn.start(queue: .global())
    }

    let listenerReady = AsyncStream<NWListener.State>.makeStream()
    listener.stateUpdateHandler = { state in
      listenerReady.continuation.yield(state)
    }
    listener.start(queue: .global(qos: .userInitiated))

    for await state in listenerReady.stream {
      if state == .ready { break }
      if case let .failed(error) = state {
        listenerReady.continuation.finish()
        throw error
      }
    }
    listenerReady.continuation.finish()
    return listener
  }

  private final class CallTracker: @unchecked Sendable {
    private let count = OSAllocatedUnfairLock(initialState: 0)

    var wasCalled: Bool {
      count.withLock { $0 > 0 }
    }

    var callCount: Int {
      count.withLock { $0 }
    }

    func markCalled() {
      count.withLock { $0 += 1 }
    }
  }
#endif
