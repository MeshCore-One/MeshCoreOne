import Foundation

public protocol MeshTransport: Sendable {
  func connect(sessionBinding: SessionTransportBinding?) async throws
  func disconnect(sessionBinding: SessionTransportBinding?) async
  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws
  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws
  func receivedData(sessionBinding: SessionTransportBinding?) async -> AsyncStream<Data>
  var supportsWriteWithoutResponse: Bool { get async }
  var isConnected: Bool { get async }
}

public extension MeshTransport {
  func connect() async throws {
    try await connect(sessionBinding: nil)
  }

  func disconnect() async {
    await disconnect(sessionBinding: nil)
  }

  func send(_ data: Data) async throws {
    try await send(data, sessionBinding: nil, notifyingSubmitted: nil)
  }

  func send(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws {
    try await send(data, sessionBinding: nil, notifyingSubmitted: notifyingSubmitted)
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try await send(data, sessionBinding: sessionBinding, notifyingSubmitted: nil)
  }

  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try await send(data, sessionBinding: sessionBinding, notifyingSubmitted: notifyingSubmitted)
  }

  func sendWithoutResponse(_ data: Data) async throws {
    try await sendWithoutResponse(data, sessionBinding: nil, notifyingSubmitted: nil)
  }

  func sendWithoutResponse(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws {
    try await sendWithoutResponse(data, sessionBinding: nil, notifyingSubmitted: notifyingSubmitted)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try await sendWithoutResponse(data, sessionBinding: sessionBinding, notifyingSubmitted: nil)
  }

  var receivedData: AsyncStream<Data> {
    get async { await receivedData(sessionBinding: nil) }
  }

  var supportsWriteWithoutResponse: Bool {
    get async { false }
  }
}

public protocol iOSMeshTransport: MeshTransport {
  func makeSessionTransport(deviceID: UUID, binding: SessionTransportBinding) async -> SessionBoundTransport
  func cancelPendingEstablishment(sessionBinding: SessionTransportBinding) async
  func cancelUnsubmittedWrites(sessionBinding: SessionTransportBinding) async
  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) async
  var lifecycleOrigin: BLELifecycleOrigin? { get async }
  func refreshDataStream(sessionBinding: SessionTransportBinding?) async
}

public extension iOSMeshTransport {
  func refreshDataStream() async {
    await refreshDataStream(sessionBinding: nil)
  }
}

extension iOSBLETransport: iOSMeshTransport {}

public protocol WiFiMeshTransport: MeshTransport, AnyObject {
  var connectionInfo: (host: String, port: UInt16)? { get async }
  func setConnectionInfo(host: String, port: UInt16) async
  func setDisconnectionHandler(_ handler: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) async
}

extension WiFiTransport: WiFiMeshTransport {}

public struct SessionBoundTransport: MeshTransport {
  private let transport: any MeshTransport
  public let binding: SessionTransportBinding

  public init(transport: any MeshTransport, binding: SessionTransportBinding) {
    self.transport = transport
    self.binding = binding
  }

  public func connect(sessionBinding: SessionTransportBinding?) async throws {
    try binding.beginOperation()
    defer { binding.endOperation() }
    try await transport.connect(sessionBinding: binding)
    try binding.checkActive()
  }

  public func disconnect(sessionBinding: SessionTransportBinding?) async {
    await transport.disconnect(sessionBinding: binding)
  }

  public func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try binding.beginOperation()
    defer { binding.endOperation() }
    try await transport.send(data, sessionBinding: binding, notifyingSubmitted: notifyingSubmitted)
  }

  public func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding?,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) async throws {
    try binding.beginOperation()
    defer { binding.endOperation() }
    try await transport.sendWithoutResponse(data, sessionBinding: binding, notifyingSubmitted: notifyingSubmitted)
  }

  public func receivedData(sessionBinding: SessionTransportBinding?) async -> AsyncStream<Data> {
    guard binding.isActive else { return AsyncStream { $0.finish() } }
    return await transport.receivedData(sessionBinding: binding)
  }

  public var isConnected: Bool {
    get async {
      guard binding.isActive else { return false }
      return await transport.isConnected
    }
  }

  public var supportsWriteWithoutResponse: Bool {
    get async { await transport.supportsWriteWithoutResponse }
  }
}
