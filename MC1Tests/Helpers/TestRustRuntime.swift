import Foundation
@testable import MC1
@testable import MC1Services
import ObjectiveC
import Synchronization

final class TestClockRustBridgeAdapter: RustBridgeClock, Sendable {
  let clock: TestClock

  init(clock: TestClock) {
    self.clock = clock
  }

  func monotonicMilliseconds() -> UInt64 {
    let (seconds, attoseconds) = clock.now.offset.components
    let ms = max(0, seconds) * 1000 + max(0, attoseconds) / 1_000_000_000_000_000
    return UInt64(ms) + 1000
  }

  func unixSeconds() -> UInt32 {
    1_700_000_000 + UInt32(max(0, clock.now.offset.components.seconds))
  }

  func sleep(milliseconds: UInt64) async throws {
    try await clock.sleep(
      until: clock.now.advanced(by: .milliseconds(Int64(milliseconds))),
      tolerance: nil
    )
  }
}

private final class TestTempDirectoryGuard {
  let rootDirectory: URL
  let hostID: ObjectIdentifier
  let removeOnDeinit: Bool

  init(rootDirectory: URL, hostID: ObjectIdentifier, removeOnDeinit: Bool) {
    self.rootDirectory = rootDirectory
    self.hostID = hostID
    self.removeOnDeinit = removeOnDeinit
  }

  deinit {
    TestSQLiteSentinelRegistry.close(for: hostID)
    if removeOnDeinit {
      try? FileManager.default.removeItem(at: rootDirectory)
    }
  }
}

/// Ensures `RustRuntimeHost.shutdown()` breaks `ConnectionManager`'s push monitor task
/// when the manager leaves scope so SQLite WAL file descriptors release deterministically.
private final class TestHostShutdownGuard {
  let host: RustRuntimeHost

  init(host: RustRuntimeHost) {
    self.host = host
  }

  deinit {
    host.shutdown()
    TestSQLiteSentinelRegistry.close(for: host)
  }
}

private nonisolated(unsafe) var tempDirectoryGuardKey: UInt8 = 0
private nonisolated(unsafe) var hostShutdownGuardKey: UInt8 = 0

final class TestRustContainer: Sendable {
  let rootDirectory: URL
  let host: RustRuntimeHost
  let clock: any RustBridgeClock
  let keychainStore: TestKeychainStore
  private let removeDirectoryOnShutdown: Bool
  private let shutdownOnce = Mutex(false)

  init(
    rootDirectory: URL? = nil,
    isProtectedDataAvailable: Bool = true,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainStore: TestKeychainStore = TestKeychainStore()
  ) throws {
    let ownsDirectory = rootDirectory == nil
    let resolvedRoot = rootDirectory ?? FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-test-rust-\(UUID().uuidString)", isDirectory: true)
    self.rootDirectory = resolvedRoot
    self.clock = clock
    self.keychainStore = keychainStore
    removeDirectoryOnShutdown = ownsDirectory
    let openedHost = try RustRuntimeHost.open(
      rootDirectory: resolvedRoot,
      isProtectedDataAvailable: isProtectedDataAvailable,
      clock: clock,
      keychainClient: keychainStore.makeClient()
    )
    host = openedHost
    let guardObject = TestTempDirectoryGuard(
      rootDirectory: resolvedRoot,
      hostID: ObjectIdentifier(openedHost),
      removeOnDeinit: ownsDirectory
    )
    objc_setAssociatedObject(openedHost, &tempDirectoryGuardKey, guardObject, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
  }

  fileprivate init(wrapping host: RustRuntimeHost) {
    rootDirectory = host.paths.rootDirectory
    self.host = host
    clock = host.clock
    keychainStore = TestKeychainStore()
    removeDirectoryOnShutdown = false
  }

  func shutdown(removeDirectory: Bool? = nil) {
    let shouldRun = shutdownOnce.withLock { ran -> Bool in
      guard !ran else { return false }
      ran = true
      return true
    }
    guard shouldRun else { return }
    host.shutdown()
    TestSQLiteSentinelRegistry.close(for: host)
    if removeDirectory ?? removeDirectoryOnShutdown {
      try? FileManager.default.removeItem(at: rootDirectory)
    }
  }

  func connectTestRadio(
    _ transport: any iOSMeshTransport,
    deviceID: UUID = UUID()
  ) async throws -> (bridge: AppleRustEngineBridge, radioID: UUID) {
    let bridge = AppleRustEngineBridge(host: host)
    let phaseStream = host.connectionPhaseUpdates()
    let generation = try await bridge.attachBLE(transport: transport, deviceID: deviceID)
    for await phase in phaseStream {
      if case let .ready(readyGen, _, radioID, _) = phase, readyGen == generation {
        return (bridge, radioID)
      }
    }
    throw CancellationError()
  }
}

extension RustDataStore {
  static func createContainer(
    inMemory _: Bool = true,
    rootDirectory: URL? = nil,
    clock: any RustBridgeClock = SystemRustBridgeClock(),
    keychainStore: TestKeychainStore = TestKeychainStore()
  ) throws -> TestRustContainer {
    try TestRustContainer(rootDirectory: rootDirectory, clock: clock, keychainStore: keychainStore)
  }

  convenience init(modelContainer: TestRustContainer) {
    self.init(host: modelContainer.host)
  }
}

@MainActor
extension ConnectionManager {
  convenience init(
    modelContainer: TestRustContainer,
    defaults: UserDefaults = .standard,
    stateMachine: (any BLEStateMachineProtocol)? = nil,
    transport: (any iOSMeshTransport)? = nil,
    pairing: (any DevicePairingService)? = nil,
    reconnectionClock: (any Clock<Duration>)? = nil,
    makeWiFiTransport: @escaping @Sendable () -> any WiFiMeshTransport = { WiFiTransport() },
    textRulesURL: URL? = nil
  ) {
    self.init(
      host: modelContainer.host,
      defaults: defaults,
      stateMachine: stateMachine,
      transport: transport,
      pairing: pairing,
      reconnectionClock: reconnectionClock,
      makeWiFiTransport: makeWiFiTransport,
      textRulesURL: textRulesURL
    )
    let cleanup = TestHostShutdownGuard(host: modelContainer.host)
    objc_setAssociatedObject(self, &hostShutdownGuardKey, cleanup, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
  }

  var modelContainer: TestRustContainer {
    guard let rustHost else {
      preconditionFailure("ConnectionManager has no attached RustRuntimeHost")
    }
    return TestRustContainer(wrapping: rustHost)
  }
}

@MainActor
extension AppState {
  convenience init(
    modelContainer: TestRustContainer,
    isPlaceholder: Bool = false,
    defaults: UserDefaults = .standard,
    injectedConnectionManager: ConnectionManager? = nil,
    injectedConnectionUI: ConnectionUIState? = nil,
    conversationUnreadOperations: ConversationUnreadOperations = .live
  ) {
    let resolvedManager = injectedConnectionManager
      ?? ConnectionManager(modelContainer: modelContainer, defaults: defaults)
    self.init(
      host: injectedConnectionManager == nil ? nil : modelContainer.host,
      isPlaceholder: isPlaceholder,
      defaults: defaults,
      injectedConnectionManager: resolvedManager,
      injectedConnectionUI: injectedConnectionUI,
      conversationUnreadOperations: conversationUnreadOperations
    )
  }
}

@MainActor
extension ServiceContainer {
  static func forTesting(
    host: RustRuntimeHost? = nil,
    dataStore: PersistenceStore? = nil,
    radioID: UUID = UUID(),
    notificationService: NotificationService? = nil,
    assignSharedDebugLogBuffer: Bool = false
  ) throws -> ServiceContainer {
    let ownedContainer: TestRustContainer?
    let resolvedHost: RustRuntimeHost
    if let host {
      ownedContainer = nil
      resolvedHost = host
    } else if let attached = dataStore?.attachedHost {
      ownedContainer = nil
      resolvedHost = attached
    } else {
      let container = try TestRustContainer()
      ownedContainer = container
      resolvedHost = container.host
    }
    let container = ServiceContainer(
      host: resolvedHost,
      dataStore: dataStore,
      radioID: radioID,
      notificationService: notificationService,
      assignSharedDebugLogBuffer: assignSharedDebugLogBuffer
    )
    if let ownedContainer {
      let cleanup = TestHostShutdownGuard(host: ownedContainer.host)
      objc_setAssociatedObject(container, &hostShutdownGuardKey, cleanup, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
    }
    return container
  }
}

extension DeviceDTO {
  static func testFixture(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize),
    nodeName: String = "Test Radio",
    firmwareVersion: UInt8 = 14,
    maxChannels: UInt8 = 8,
    latitude: Double = 0,
    longitude: Double = 0,
    advertLocationPolicy: UInt8 = 0,
    isActive: Bool = true,
    connectionMethods: [ConnectionMethod] = []
  ) -> DeviceDTO {
    DeviceDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      nodeName: nodeName,
      firmwareVersion: firmwareVersion,
      firmwareVersionString: firmwareVersion >= 14 ? "1.18.0" : "1.15.0",
      manufacturerName: "Test",
      buildDate: "2026-01-01",
      maxContacts: 100,
      maxChannels: maxChannels,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 22,
      latitude: latitude,
      longitude: longitude,
      blePin: 123_456,
      manualAddContacts: false,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: advertLocationPolicy,
      lastConnected: Date(),
      lastContactSync: 0,
      isActive: isActive,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: connectionMethods
    )
  }
}

extension ContactDTO {
  static func testFixture(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    publicKey: Data = Data(repeating: 0x01, count: ProtocolLimits.publicKeySize),
    name: String = "",
    typeRawValue: UInt8 = ContactType.chat.rawValue,
    flags: UInt8 = 0,
    outPathLength: UInt8 = ProtocolLimits.floodPathSentinel,
    outPath: Data = Data(),
    lastAdvertTimestamp: UInt32 = 0,
    latitude: Double = 0,
    longitude: Double = 0,
    lastModified: UInt32 = 0,
    lastHeardTimestamp: UInt32? = 0,
    nickname: String? = nil,
    isBlocked: Bool = false,
    isMuted: Bool = false,
    isFavorite: Bool = false,
    isPinned: Bool = false,
    lastMessageDate: Date? = nil,
    unreadCount: Int = 0,
    unreadMentionCount: Int = 0,
    ocvPreset: String? = nil,
    customOCVArrayString: String? = nil,
    avatarImageData: Data? = nil,
    isMyNode: Bool = false,
    myNodeFirmwareVersion: String? = nil
  ) -> ContactDTO {
    let resolvedFlags = isFavorite ? (flags | 0x01) : flags
    return ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      typeRawValue: typeRawValue,
      flags: resolvedFlags,
      outPathLength: outPathLength,
      outPath: outPath,
      lastAdvertTimestamp: lastAdvertTimestamp,
      latitude: latitude,
      longitude: longitude,
      lastModified: lastModified,
      lastHeardTimestamp: lastHeardTimestamp,
      nickname: nickname,
      isBlocked: isBlocked,
      isMuted: isMuted,
      isFavorite: isFavorite,
      isPinned: isPinned,
      lastMessageDate: lastMessageDate,
      unreadCount: unreadCount,
      unreadMentionCount: unreadMentionCount,
      ocvPreset: ocvPreset,
      customOCVArrayString: customOCVArrayString,
      avatarImageData: avatarImageData,
      isMyNode: isMyNode,
      myNodeFirmwareVersion: myNodeFirmwareVersion
    )
  }

  func with(nickname: String?) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      typeRawValue: typeRawValue,
      flags: flags,
      outPathLength: outPathLength,
      outPath: outPath,
      lastAdvertTimestamp: lastAdvertTimestamp,
      latitude: latitude,
      longitude: longitude,
      lastModified: lastModified,
      lastHeardTimestamp: lastHeardTimestamp,
      nickname: nickname,
      isBlocked: isBlocked,
      isMuted: isMuted,
      isFavorite: isFavorite,
      isPinned: isPinned,
      lastMessageDate: lastMessageDate,
      unreadCount: unreadCount,
      unreadMentionCount: unreadMentionCount,
      ocvPreset: ocvPreset,
      customOCVArrayString: customOCVArrayString,
      avatarImageData: avatarImageData,
      isMyNode: isMyNode,
      myNodeFirmwareVersion: myNodeFirmwareVersion,
      hasAvatar: hasAvatar,
      avatarUpdatedAt: avatarUpdatedAt
    )
  }

  func with(unreadCount: Int) -> ContactDTO {
    ContactDTO(
      id: id,
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      typeRawValue: typeRawValue,
      flags: flags,
      outPathLength: outPathLength,
      outPath: outPath,
      lastAdvertTimestamp: lastAdvertTimestamp,
      latitude: latitude,
      longitude: longitude,
      lastModified: lastModified,
      lastHeardTimestamp: lastHeardTimestamp,
      nickname: nickname,
      isBlocked: isBlocked,
      isMuted: isMuted,
      isFavorite: isFavorite,
      isPinned: isPinned,
      lastMessageDate: lastMessageDate,
      unreadCount: unreadCount,
      unreadMentionCount: unreadMentionCount,
      ocvPreset: ocvPreset,
      customOCVArrayString: customOCVArrayString,
      avatarImageData: avatarImageData,
      isMyNode: isMyNode,
      myNodeFirmwareVersion: myNodeFirmwareVersion,
      hasAvatar: hasAvatar,
      avatarUpdatedAt: avatarUpdatedAt
    )
  }
}

extension ChannelDTO {
  func with(unreadCount: Int) -> ChannelDTO {
    ChannelDTO(
      id: id,
      radioID: radioID,
      index: index,
      name: name,
      secret: secret,
      isEnabled: isEnabled,
      lastMessageDate: lastMessageDate,
      unreadCount: unreadCount,
      unreadMentionCount: unreadMentionCount,
      notificationLevel: notificationLevel,
      isPinned: isPinned,
      floodScope: floodScope
    )
  }
}

extension MessageDTO {
  static func testFixture(
    id: UUID = UUID(),
    radioID: UUID = UUID(),
    contactID: UUID? = nil,
    channelIndex: UInt8? = nil,
    text: String = "",
    timestamp: UInt32 = 0,
    createdAt: Date = Date(),
    sortDate: Date? = nil,
    direction: MessageDirection = .incoming,
    status: MessageStatus = .pending,
    textType: TextType = .plain,
    ackCode: UInt32? = nil,
    pathLength: UInt8 = 0,
    snr: Double? = nil,
    senderKeyPrefix: Data? = nil,
    senderNodeName: String? = nil,
    isRead: Bool = false,
    replyToID: UUID? = nil,
    roundTripTime: UInt32? = nil,
    heardRepeats: Int = 0,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    reactionTargetMessageID: UUID? = nil,
    reactionSenderName: String? = nil
  ) -> MessageDTO {
    MessageDTO(
      id: id,
      radioID: radioID,
      contactID: contactID,
      channelIndex: channelIndex,
      text: text,
      timestamp: timestamp,
      createdAt: createdAt,
      sortDate: sortDate,
      direction: direction,
      status: status,
      textType: textType,
      ackCode: ackCode,
      pathLength: pathLength,
      snr: snr,
      senderKeyPrefix: senderKeyPrefix,
      senderNodeName: senderNodeName,
      isRead: isRead,
      replyToID: replyToID,
      roundTripTime: roundTripTime,
      heardRepeats: heardRepeats,
      retryAttempt: retryAttempt,
      maxRetryAttempts: maxRetryAttempts,
      reactionTargetMessageID: reactionTargetMessageID,
      reactionSenderName: reactionSenderName
    )
  }
}
