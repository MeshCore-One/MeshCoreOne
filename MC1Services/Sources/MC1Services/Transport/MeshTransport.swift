import Foundation

public protocol MeshTransport: Sendable {
  func connect() async throws
  func disconnect() async
  func send(_ data: Data, notifyingSubmitted: (@Sendable () -> Void)?) async throws
  var receivedData: AsyncStream<Data> { get async }
  var isConnected: Bool { get async }
}

public extension MeshTransport {
  func send(_ data: Data) async throws {
    try await send(data, notifyingSubmitted: nil)
  }
}

public protocol iOSMeshTransport: MeshTransport {
  func setDeviceID(_ id: UUID) async
  func cancelPendingEstablishment() async
  func cancelUnsubmittedWrites() async
  func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) async
  var lifecycleOrigin: BLELifecycleOrigin? { get async }
  func refreshDataStream() async
}

extension BLEStateMachine: iOSMeshTransport {}

public protocol WiFiMeshTransport: MeshTransport, AnyObject {
  var connectionInfo: (host: String, port: UInt16)? { get async }
  func setConnectionInfo(host: String, port: UInt16) async
  func setDisconnectionHandler(_ handler: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) async
}

extension WiFiTransport: WiFiMeshTransport {}
