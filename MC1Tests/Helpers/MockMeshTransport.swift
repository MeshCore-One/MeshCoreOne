import Foundation
@testable import MC1Services

/// Records pairing dispatch and source lifecycle events; session bytes are injected explicitly.
public actor MockMeshTransport: iOSMeshTransport {
  public struct ConnectInvocation: Sendable, Equatable {
    public let deviceID: UUID?
    public let timestamp: Date
  }

  public private(set) var connectInvocations: [ConnectInvocation] = []
  public private(set) var disconnectInvocations = 0
  public private(set) var sentData: [Data] = []
  private var currentDeviceID: UUID?
  private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?
  private var lifecycleGeneration: UInt64 = 0
  private var lifecycleEventTime = CFAbsoluteTimeGetCurrent()
  private var recovering = false
  private var dataStream: AsyncStream<Data>
  /// Keeps the physical stream open until the test injects a reply or renews it.
  private var dataContinuation: AsyncStream<Data>.Continuation
  private var connected = false
  private var connectError: Error?

  public init() {
    var continuation: AsyncStream<Data>.Continuation!
    dataStream = AsyncStream { continuation = $0 }
    dataContinuation = continuation
  }

  // MARK: - MeshTransport

  public var isConnected: Bool {
    connected
  }

  public func disconnect() async {
    disconnectInvocations += 1
    connected = false
    recovering = false
  }

  // Connect completes in one actor turn, so this fixture has no pending setup to cancel.
  public func cancelPendingEstablishment() {}
  public func cancelUnsubmittedWrites() {}

  public func connect() async throws {
    connectInvocations.append(ConnectInvocation(deviceID: currentDeviceID, timestamp: Date()))
    if let connectError { throw connectError }
    lifecycleGeneration += 1
    lifecycleEventTime = CFAbsoluteTimeGetCurrent()
    recovering = false
    connected = true
  }

  public func send(
    _ data: Data,
    notifyingSubmitted: (@Sendable () -> Void)?
  ) throws {
    notifyingSubmitted?()
    sentData.append(data)
  }

  public var receivedData: AsyncStream<Data> {
    dataStream
  }

  public func refreshDataStream() {
    dataContinuation.finish()
    (dataStream, dataContinuation) = AsyncStream.makeStream(of: Data.self)
  }

  public var lifecycleOrigin: BLELifecycleOrigin? {
    guard let currentDeviceID, connected || recovering else { return nil }
    return BLELifecycleOrigin(deviceID: currentDeviceID, generation: lifecycleGeneration, eventTime: lifecycleEventTime)
  }

  public var hasLifecycleHandler: Bool {
    lifecycleHandler != nil
  }

  public func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) {
    lifecycleHandler = handler
  }

  // MARK: - iOSMeshTransport

  public func setDeviceID(_ id: UUID) {
    currentDeviceID = id
  }

  public func primePhysicalLink(deviceID: UUID, generation: UInt64 = 1, recovering: Bool = false) {
    currentDeviceID = deviceID
    lifecycleGeneration = generation
    lifecycleEventTime = CFAbsoluteTimeGetCurrent()
    self.recovering = recovering
    connected = !recovering
  }

  public func simulateReceive(_ data: Data) {
    dataContinuation.yield(data)
  }

  // MARK: - Test Helpers

  /// Makes every recorded connection attempt fail before establishing a BLE link.
  public func setConnectError(_ error: Error?) {
    connectError = error
  }

  /// Emits a reconnected lifecycle event as if iOS auto-reconnect completed
  /// for `deviceID`, including synchronous renewed-stream capture.
  public func simulateReconnection(deviceID: UUID) {
    currentDeviceID = deviceID
    connected = true
    recovering = false
    refreshDataStream()
    let origin = BLELifecycleOrigin(deviceID: deviceID, generation: lifecycleGeneration, eventTime: lifecycleEventTime)
    lifecycleHandler?(.reconnected(origin))
  }

  public func simulateAutoReconnecting(deviceID: UUID, errorInfo: String = "none") {
    currentDeviceID = deviceID
    lifecycleGeneration += 1
    lifecycleEventTime = CFAbsoluteTimeGetCurrent()
    connected = false
    recovering = true
    let origin = BLELifecycleOrigin(deviceID: deviceID, generation: lifecycleGeneration, eventTime: lifecycleEventTime)
    lifecycleHandler?(.autoReconnecting(origin, errorInfo: errorInfo))
  }

  public func simulateDisconnection(deviceID: UUID, error: BLEError? = nil) {
    connected = false
    recovering = false
    let origin = BLELifecycleOrigin(deviceID: deviceID, generation: lifecycleGeneration, eventTime: lifecycleEventTime)
    lifecycleHandler?(.disconnected(origin, error: error))
  }
}
