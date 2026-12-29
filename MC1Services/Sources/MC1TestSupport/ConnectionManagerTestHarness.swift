import Foundation
import MC1FFIBindings
@testable import MC1Services
import Synchronization

@MainActor
public final class ConnectionManagerTestHarness {
  public struct ContactWireEntry: Sendable, Equatable {
    public var publicKey: Data
    public var name: String
    public var typeRawValue: UInt8 = MC1Services.ContactType.chat.rawValue
    public var flags: UInt8 = 0
    public var outPathLength: UInt8 = 0xFF
    public var outPath = Data()
    public var lastAdvertTimestamp: UInt32 = 1_700_000_000
    public var lastModified: UInt32 = 1_700_000_000

    public init(
      publicKey: Data,
      name: String,
      typeRawValue: UInt8 = MC1Services.ContactType.chat.rawValue,
      flags: UInt8 = 0,
      outPathLength: UInt8 = 0xFF,
      outPath: Data = Data(),
      lastAdvertTimestamp: UInt32 = 1_700_000_000,
      lastModified: UInt32 = 1_700_000_000
    ) {
      self.publicKey = publicKey
      self.name = name
      self.typeRawValue = typeRawValue
      self.flags = flags
      self.outPathLength = outPathLength
      self.outPath = outPath
      self.lastAdvertTimestamp = lastAdvertTimestamp
      self.lastModified = lastModified
    }
  }

  public enum ImportIdentityOutcome: Sendable {
    case accept(targetPublicKey: Data)
    case rejectError
  }

  public enum PowerOffOutcome: Sendable {
    case silence
    case cliReply(String)
  }

  public final class RadioResponder: Sendable {
    private struct State: Sendable {
      var publicKey: Data
      var nodeName: String
      var manufacturerName: String
      var contacts: [ContactWireEntry]
      var queuedInboundMessages: [Data] = []
      var sentFrames: [Data] = []
      var importIdentityOutcome: ImportIdentityOutcome = .rejectError
      var powerOffOutcome: PowerOffOutcome = .silence
      var nextTag: UInt32 = 0x0200
      var commandInterceptor: (@Sendable (UInt8, Data) async -> [Data]?)?
    }

    private let baseLink: TestMeshLink
    private let state: Mutex<State>

    public init(
      publicKey: Data = Data(repeating: 0x11, count: ProtocolLimits.publicKeySize),
      nodeName: String = "TestRadio",
      manufacturerName: String = "Heltec V3",
      contacts: [ContactWireEntry] = []
    ) {
      baseLink = TestMeshLink(publicKey: publicKey, nodeName: nodeName, firmwareVersion: 14)
      state = Mutex(
        State(
          publicKey: publicKey,
          nodeName: nodeName,
          manufacturerName: manufacturerName,
          contacts: contacts
        )
      )
    }

    public var publicKey: Data {
      state.withLock { $0.publicKey }
    }

    public var sentFrames: [Data] {
      state.withLock { $0.sentFrames }
    }

    public func enqueueInboundMessages(_ frames: [Data]) {
      state.withLock { $0.queuedInboundMessages.append(contentsOf: frames) }
    }

    public func setImportIdentityOutcome(_ outcome: ImportIdentityOutcome) {
      state.withLock { $0.importIdentityOutcome = outcome }
    }

    public func setPowerOffOutcome(_ outcome: PowerOffOutcome) {
      state.withLock { $0.powerOffOutcome = outcome }
    }

    func setLoginBehavior(_ behavior: TestMeshLink.LoginBehavior) {
      baseLink.setLoginBehavior(behavior)
    }

    public func setCommandInterceptor(_ interceptor: (@Sendable (UInt8, Data) async -> [Data]?)?) {
      state.withLock { $0.commandInterceptor = interceptor }
    }

    public func clearSentFrames() {
      state.withLock { $0.sentFrames.removeAll() }
    }

    public func handleOutboundFrame(_ frame: Data) async -> [Data] {
      let interceptor = state.withLock { current -> (@Sendable (UInt8, Data) async -> [Data]?)? in
        current.sentFrames.append(frame)
        return current.commandInterceptor
      }
      guard let command = frame.first else { return [] }
      if let interceptor, let custom = await interceptor(command, frame) {
        return custom
      }
      return buildReplies(for: command, frame: frame)
    }

    private func buildReplies(for command: UInt8, frame: Data) -> [Data] {
      let custom: [Data]? = state.withLock { current in
        switch CommandCode(rawValue: command) {
        case .appStart:
          return [TestMeshLink.selfInfoFrame(publicKey: current.publicKey, name: current.nodeName)]

        case .deviceQuery:
          return [
            TestMeshLink.deviceInfoFrame(
              firmwareVersion: 14,
              maxContacts: 100,
              maxChannels: TestMeshLink.defaultMaxChannels,
              manufacturerName: current.manufacturerName,
              firmwareVersionString: "1.15.0",
              includeExtendedFields: true
            )
          ]

        case .resetPath:
          let key = Data(frame.dropFirst().prefix(TestMeshLink.publicKeyLength))
          if let index = current.contacts.firstIndex(where: { $0.publicKey == key }) {
            current.contacts[index].outPathLength = ProtocolLimits.floodPathSentinel
            current.contacts[index].outPath = Data()
          }
          return [Data([ResponseCode.ok.rawValue])]

        case .getContactByKey:
          let key = Data(frame.dropFirst().prefix(TestMeshLink.publicKeyLength))
          if let match = current.contacts.first(where: { $0.publicKey == key }) {
            return [Self.encodeContactFrame(match)]
          }
          return [Data([ResponseCode.error.rawValue, TestMeshLink.errNotFound])]

        case .getDefaultFloodScope:
          return [Data([ResponseCode.disabled.rawValue])]

        case .importPrivateKey:
          switch current.importIdentityOutcome {
          case let .accept(targetKey):
            current.publicKey = targetKey
            return [Data([ResponseCode.ok.rawValue])]
          case .rejectError:
            return [Data([ResponseCode.error.rawValue, 0x01])]
          }

        case .getContacts:
          var frames = [
            Data([ResponseCode.contactStart.rawValue]) + TestMeshLink.littleEndianBytes(UInt32(current.contacts.count))
          ]
          frames.append(contentsOf: current.contacts.map(Self.encodeContactFrame))
          frames.append(
            Data([ResponseCode.contactEnd.rawValue]) + TestMeshLink.littleEndianBytes(TestMeshLink.defaultUnixSeconds)
          )
          return frames

        case .removeContact:
          let key = Data(frame.dropFirst().prefix(TestMeshLink.publicKeyLength))
          if let index = current.contacts.firstIndex(where: { $0.publicKey == key }) {
            current.contacts.remove(at: index)
            return [Data([ResponseCode.ok.rawValue])]
          }
          return [Data([ResponseCode.error.rawValue, TestMeshLink.errNotFound])]

        case .getMessage:
          if !current.queuedInboundMessages.isEmpty {
            return [current.queuedInboundMessages.removeFirst()]
          }
          return [Data([ResponseCode.noMoreMessages.rawValue])]

        case .sendMessage:
          current.nextTag &+= 1
          let tag = TestMeshLink.littleEndianBytes(current.nextTag)
          return [TestMeshLink.sentFrame(tag: tag, suggestedTimeoutMs: 1000)]

        case .factoryReset:
          return [Data([ResponseCode.ok.rawValue])]

        case .runCliCommand:
          let text = String(decoding: frame.dropFirst(), as: UTF8.self)
          if text.hasPrefix(ProtocolLimits.powerOffCommand) {
            switch current.powerOffOutcome {
            case .silence:
              return []
            case let .cliReply(reply):
              return [Data([ResponseCode.cliReply.rawValue]) + Data(reply.utf8)]
            }
          }
          let bytes = Array(text.utf8.drop(while: { $0 == 0x20 }))
          let prefix = bytes.count > 4 && bytes[2] == 0x7C
            ? String(decoding: bytes.prefix(3), as: UTF8.self)
            : ""
          return [Data([ResponseCode.cliReply.rawValue]) + Data((prefix + "> OK").utf8)]

        default:
          return nil
        }
      }
      return custom ?? baseLink.buildDefaultReplies(for: command, frame: frame)
    }

    private static func encodeContactFrame(_ entry: ContactWireEntry) -> Data {
      TestMeshLink.contactFrame(
        publicKey: entry.publicKey,
        name: entry.name,
        typeRawValue: entry.typeRawValue,
        flags: entry.flags,
        outPathLength: entry.outPathLength,
        outPath: entry.outPath,
        lastAdvertTimestamp: entry.lastAdvertTimestamp,
        lastModified: entry.lastModified
      )
    }
  }

  public actor BLERadioTransport: iOSMeshTransport {
    public let responder: RadioResponder
    private let inboundQueue = DispatchQueue(label: "com.mc1.test.ble-radio-inbound")
    public private(set) var connectInvocations: [UUID?] = []
    public private(set) var disconnectInvocations = 0
    private var currentDeviceID: UUID?
    private var lifecycleHandler: (@Sendable (BLELifecycleEvent) -> Void)?
    private var lifecycleGeneration: UInt64 = 0
    private var lifecycleEventTime = CFAbsoluteTimeGetCurrent()
    private var recovering = false
    private var connected = false
    private var connectError: (any Error)?
    private var dropOnFirstSendError: BLEError?
    private var dropOnFirstSendArmed = false
    private var dataStream: AsyncStream<Data>
    private var dataContinuation: AsyncStream<Data>.Continuation

    public init(responder: RadioResponder) {
      self.responder = responder
      var continuation: AsyncStream<Data>.Continuation!
      dataStream = AsyncStream { continuation = $0 }
      dataContinuation = continuation
    }

    public var receivedData: AsyncStream<Data> {
      dataStream
    }

    public var isConnected: Bool {
      connected
    }

    public var lifecycleOrigin: BLELifecycleOrigin? {
      guard let currentDeviceID, connected || recovering else { return nil }
      return BLELifecycleOrigin(
        deviceID: currentDeviceID,
        generation: lifecycleGeneration,
        eventTime: lifecycleEventTime
      )
    }

    public func setDeviceID(_ id: UUID) {
      currentDeviceID = id
    }

    public func setConnectError(_ error: (any Error)?) {
      connectError = error
    }

    public func armDropOnFirstSend(error: BLEError?) {
      dropOnFirstSendError = error
      dropOnFirstSendArmed = true
    }

    public func primePhysicalLink(deviceID: UUID, generation: UInt64 = 1, recovering: Bool = false) {
      currentDeviceID = deviceID
      lifecycleGeneration = generation
      lifecycleEventTime = CFAbsoluteTimeGetCurrent()
      self.recovering = recovering
      connected = !recovering
    }

    public func connect() async throws {
      connectInvocations.append(currentDeviceID)
      if let connectError { throw connectError }
      lifecycleGeneration &+= 1
      lifecycleEventTime = CFAbsoluteTimeGetCurrent()
      recovering = false
      connected = true
    }

    public func disconnect() async {
      if connected || recovering {
        disconnectInvocations += 1
      }
      connected = false
      recovering = false
    }

    public func cancelPendingEstablishment() {}
    public func cancelUnsubmittedWrites() {}

    public func send(
      _ data: Data,
      notifyingSubmitted: (@Sendable () -> Void)?
    ) async throws {
      guard connected else { throw MeshTransportError.notConnected }
      notifyingSubmitted?()
      if dropOnFirstSendArmed {
        dropOnFirstSendArmed = false
        let dropError = dropOnFirstSendError
        dropOnFirstSendError = nil
        _ = await responder.handleOutboundFrame(data)
        if let deviceID = currentDeviceID {
          inboundQueue.async {
            Task { await self.simulateDisconnection(deviceID: deviceID, error: dropError) }
          }
        }
        return
      }
      let replies = await responder.handleOutboundFrame(data)
      guard !replies.isEmpty else { return }
      let continuation = dataContinuation
      inboundQueue.async {
        for reply in replies {
          continuation.yield(reply)
        }
      }
    }

    public func refreshDataStream() {
      dataContinuation.finish()
      (dataStream, dataContinuation) = AsyncStream.makeStream(of: Data.self)
    }

    public func setLifecycleHandler(_ handler: @escaping @Sendable (BLELifecycleEvent) -> Void) {
      lifecycleHandler = handler
    }

    public func injectInboundFrame(_ frame: Data) {
      guard connected else { return }
      let continuation = dataContinuation
      inboundQueue.async {
        continuation.yield(frame)
      }
    }

    public func simulateAutoReconnecting(deviceID: UUID, errorInfo: String = "link supervision timeout") {
      currentDeviceID = deviceID
      lifecycleGeneration &+= 1
      lifecycleEventTime = CFAbsoluteTimeGetCurrent()
      connected = false
      recovering = true
      let origin = BLELifecycleOrigin(
        deviceID: deviceID,
        generation: lifecycleGeneration,
        eventTime: lifecycleEventTime
      )
      lifecycleHandler?(.autoReconnecting(origin, errorInfo: errorInfo))
    }

    public func simulateReconnected(deviceID: UUID) {
      currentDeviceID = deviceID
      connected = true
      recovering = false
      refreshDataStream()
      let origin = BLELifecycleOrigin(
        deviceID: deviceID,
        generation: lifecycleGeneration,
        eventTime: lifecycleEventTime
      )
      lifecycleHandler?(.reconnected(origin))
    }

    public func simulateDisconnection(deviceID: UUID, error: BLEError? = nil) {
      connected = false
      recovering = false
      let origin = BLELifecycleOrigin(
        deviceID: deviceID,
        generation: max(1, lifecycleGeneration),
        eventTime: CFAbsoluteTimeGetCurrent()
      )
      lifecycleHandler?(.disconnected(origin, error: error))
    }
  }

  public actor WiFiRadioTransport: WiFiMeshTransport {
    public let responder: RadioResponder
    private let inboundQueue = DispatchQueue(label: "com.mc1.test.wifi-radio-inbound")
    public private(set) var connectionInfo: (host: String, port: UInt16)?
    public private(set) var disconnectCount = 0
    private var connected = false
    private var connectError: (any Error)?
    private var disconnectionHandler: (@Sendable (Error?, CFAbsoluteTime) -> Void)?
    private var dataStream: AsyncStream<Data>
    private var dataContinuation: AsyncStream<Data>.Continuation

    public init(responder: RadioResponder) {
      self.responder = responder
      var continuation: AsyncStream<Data>.Continuation!
      dataStream = AsyncStream { continuation = $0 }
      dataContinuation = continuation
    }

    public var receivedData: AsyncStream<Data> {
      dataStream
    }

    public var isConnected: Bool { connected }
    public func setConnectError(_ error: (any Error)?) { connectError = error }
    public func setConnectionInfo(host: String, port: UInt16) { connectionInfo = (host, port) }
    public func setDisconnectionHandler(_ handler: @escaping @Sendable (Error?, CFAbsoluteTime) -> Void) { disconnectionHandler = handler }

    public func connect() async throws {
      if let connectError { throw connectError }
      dataContinuation.finish()
      (dataStream, dataContinuation) = AsyncStream.makeStream(of: Data.self)
      connected = true
    }

    public func disconnect() async {
      if connected { disconnectCount += 1 }
      connected = false
      dataContinuation.finish()
    }

    public func send(
      _ data: Data,
      notifyingSubmitted: (@Sendable () -> Void)?
    ) async throws {
      guard connected else { throw WiFiTransportError.notConnected }
      notifyingSubmitted?()
      let replies = await responder.handleOutboundFrame(data)
      guard !replies.isEmpty else { return }
      let continuation = dataContinuation
      inboundQueue.async {
        for reply in replies {
          continuation.yield(reply)
        }
      }
    }

    public func simulateSocketDrop(
      error: (any Error)? = WiFiTransportError.connectionFailed("Connection reset by peer"),
      at eventTime: CFAbsoluteTime = CFAbsoluteTimeGetCurrent()
    ) {
      connected = false
      dataContinuation.finish()
      disconnectionHandler?(error, eventTime)
    }
  }

  private enum SetupError: Error {
    case failedToCreateDefaultsSuite(String)
  }

  let runtime: TestRustRuntime
  public let defaults: UserDefaults
  public let reconnectionClock: TestClock
  public let stateMachine: MockBLEStateMachine
  public let accessorySetupKit: MockAccessorySetupKitService
  public let bleResponder: RadioResponder
  public let wifiResponder: RadioResponder
  public let bleTransport: BLERadioTransport
  public let wifiTransport: WiFiRadioTransport
  public let manager: ConnectionManager
  public let peripheralID: UUID
  private let suiteName: String
  private var didShutdown = false

  private init(
    runtime: TestRustRuntime?, attachRuntimeImmediately: Bool, sameRadioOnWiFi: Bool, publicKey: Data,
    manufacturerName: String, contacts: [ContactWireEntry], pairingService: (any DevicePairingService)?,
    requiresActivePairingSession: Bool
  ) throws {
    let resolvedRuntime = try runtime ?? TestRustRuntime()
    resolvedRuntime.bridge.close()
    self.runtime = resolvedRuntime

    let suite = "test.cm.\(UUID().uuidString)"
    suiteName = suite
    guard let suiteDefaults = UserDefaults(suiteName: suite) else {
      throw SetupError.failedToCreateDefaultsSuite(suite)
    }
    defaults = suiteDefaults
    reconnectionClock = TestClock()
    stateMachine = MockBLEStateMachine()
    accessorySetupKit = MockAccessorySetupKitService(requiresActiveSession: requiresActivePairingSession)
    accessorySetupKit.isSessionActive = requiresActivePairingSession
    peripheralID = UUID()

    let primaryResponder = RadioResponder(publicKey: publicKey, manufacturerName: manufacturerName, contacts: contacts)
    bleResponder = primaryResponder
    wifiResponder = sameRadioOnWiFi
      ? primaryResponder
      : RadioResponder(
        publicKey: Data(repeating: 0x22, count: TestMeshLink.publicKeyLength),
        nodeName: "TestRadio-WiFi", manufacturerName: manufacturerName
      )

    let ble = BLERadioTransport(responder: bleResponder)
    let wifi = WiFiRadioTransport(responder: wifiResponder)
    bleTransport = ble
    wifiTransport = wifi

    let resolvedPairing = pairingService ?? accessorySetupKit
    manager = ConnectionManager(
      host: attachRuntimeImmediately ? resolvedRuntime.host : nil, defaults: defaults, stateMachine: stateMachine,
      transport: ble, pairing: resolvedPairing, reconnectionClock: reconnectionClock, makeWiFiTransport: { wifi }
    )
  }

  static func withHarness(
    runtime: TestRustRuntime? = nil, attachRuntimeImmediately: Bool = true, sameRadioOnWiFi: Bool = true,
    publicKey: Data = Data(repeating: 0x11, count: TestMeshLink.publicKeyLength), manufacturerName: String = "Heltec V3",
    contacts: [ContactWireEntry] = [], pairingService: (any DevicePairingService)? = nil,
    requiresActivePairingSession: Bool = false, _ body: @MainActor (ConnectionManagerTestHarness) async throws -> Void
  ) async throws {
    let harness = try ConnectionManagerTestHarness(
      runtime: runtime, attachRuntimeImmediately: attachRuntimeImmediately, sameRadioOnWiFi: sameRadioOnWiFi,
      publicKey: publicKey, manufacturerName: manufacturerName, contacts: contacts, pairingService: pairingService,
      requiresActivePairingSession: requiresActivePairingSession
    )
    do {
      await harness.manager.wireTransportHandlers()
      try await body(harness)
    } catch {
      await harness.shutdown()
      throw error
    }
    await harness.shutdown()
  }

  @discardableResult
  public func connectBLE(deviceID: UUID? = nil, forceReconnect: Bool = true) async throws -> ConnectionResult {
    try await manager.connect(to: deviceID ?? peripheralID, forceReconnect: forceReconnect)
  }

  @discardableResult
  public func connectWiFi(host: String = "192.168.1.50", port: UInt16 = 5000) async throws -> ConnectionResult {
    try await manager.connectViaWiFi(host: host, port: port)
  }

  public func shutdown() async {
    guard !didShutdown else { return }
    didShutdown = true
    manager.onConnectionReady = nil
    manager.onConnectionBecameUsable = nil
    manager.onConnectionLost = nil
    manager.onAutoReconnectStarted = nil
    manager.onAuthenticationFailure = nil
    manager.onDeviceSynced = nil
    manager.onLastConnectedDeviceCleared = nil
    manager.onResyncFailed = nil
    await manager.stopBLEScanning()
    manager.stopReconnectionWatchdog()
    manager.cancelWiFiReconnection()
    if manager.rustHost != nil, !runtime.host.isClosed {
      _ = await manager.disconnect(reason: .userInitiated)
      await manager.retirementTask?.value
      await manager.metadataCommitTask?.value
    }
    manager.defaultsObserverTask?.cancel()
    manager.runtimePushMonitorTask?.cancel()
    manager.inFlightSwitchoverTask?.cancel()
    await manager.engineBridge?.closeAndWait()
    runtime.shutdown()
    UserDefaults().removePersistentDomain(forName: suiteName)
  }
}
