import Foundation

public protocol MeshTransport: Sendable {
  func connect(sessionBinding: SessionTransportBinding) async throws
  func disconnect(sessionBinding: SessionTransportBinding) async
  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws
  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws
  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws
  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws
  func receivedData(sessionBinding: SessionTransportBinding) async -> AsyncStream<Data>
  func connect() async throws
  func disconnect() async
  func send(_ data: Data) async throws
  func send(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws
  func sendWithoutResponse(_ data: Data) async throws
  func sendWithoutResponse(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws
  var supportsWriteWithoutResponse: Bool { get async }
  var receivedData: AsyncStream<Data> { get async }
  var isConnected: Bool { get async }
}

public extension MeshTransport {
  func connect(sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try await connect()
  }

  func disconnect(sessionBinding: SessionTransportBinding) async {
    await disconnect()
  }

  func send(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try await send(data)
  }

  func send(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws {
    try sessionBinding.checkActive()
    notifyingSubmitted()
    try await send(data, sessionBinding: sessionBinding)
  }

  func send(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws {
    notifyingSubmitted()
    try await send(data)
  }

  func sendWithoutResponse(_ data: Data, sessionBinding: SessionTransportBinding) async throws {
    try sessionBinding.checkActive()
    try await sendWithoutResponse(data)
  }

  func sendWithoutResponse(
    _ data: Data,
    sessionBinding: SessionTransportBinding,
    notifyingSubmitted: @escaping @Sendable () -> Void
  ) async throws {
    try sessionBinding.checkActive()
    notifyingSubmitted()
    try await sendWithoutResponse(data, sessionBinding: sessionBinding)
  }

  func sendWithoutResponse(_ data: Data, notifyingSubmitted: @escaping @Sendable () -> Void) async throws {
    notifyingSubmitted()
    try await sendWithoutResponse(data)
  }

  func receivedData(sessionBinding: SessionTransportBinding) async -> AsyncStream<Data> {
    guard sessionBinding.isActive else { return AsyncStream { $0.finish() } }
    return await receivedData
  }

  func sendWithoutResponse(_ data: Data) async throws {
    try await send(data)
  }

  var supportsWriteWithoutResponse: Bool {
    get async { false }
  }
}
